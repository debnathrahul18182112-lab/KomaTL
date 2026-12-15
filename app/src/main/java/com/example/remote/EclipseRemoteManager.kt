package com.example.remote

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Offline-first Eclipse Core Remote Control manager for Kana.
 *
 * Loads cached configuration immediately from SharedPreferences, then refreshes live JSON
 * from GitHub Contents API (instant 0-second updates) with automatic fallback to raw GitHub.
 */
object EclipseRemoteManager {

    private const val APP_ID = "kana"
    private const val GITHUB_API_URL =
        "https://api.github.com/repos/debnathrahul18182112-lab/Hikari-Deck/contents/remote-control/apps-config.json"
    private const val RAW_FALLBACK_URL =
        "https://raw.githubusercontent.com/debnathrahul18182112-lab/Hikari-Deck/main/remote-control/apps-config.json"

    private const val NETWORK_TIMEOUT_MS = 6_000
    private const val REFRESH_THROTTLE_MS = 15_000L
    private const val MAX_RESPONSE_BYTES = 512 * 1024

    private const val PREFS_NAME = "eclipse_core_remote_prefs"
    private const val KEY_CACHED_JSON = "cached_apps_config_json"
    private const val KEY_LAST_SYNC_MS = "cached_last_sync_ms"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialized = AtomicBoolean(false)
    private val fetchInFlight = AtomicBoolean(false)

    @Volatile
    private var lastFetchAttemptMs: Long = 0L

    private val _config = MutableStateFlow(EclipseRemoteConfig())
    val config: StateFlow<EclipseRemoteConfig> = _config.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _lastSyncMs = MutableStateFlow(0L)
    val lastSyncMs: StateFlow<Long> = _lastSyncMs.asStateFlow()

    fun init(context: Context) {
        val appContext = context.applicationContext
        if (initialized.compareAndSet(false, true)) {
            loadCachedConfig(appContext)
            refresh(appContext, force = true)
        }
    }

    fun refresh(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        if (!initialized.get()) {
            loadCachedConfig(appContext)
            initialized.set(true)
        }

        val now = System.currentTimeMillis()
        if (!force && (now - lastFetchAttemptMs) < REFRESH_THROTTLE_MS) {
            return
        }
        if (!fetchInFlight.compareAndSet(false, true)) {
            return
        }
        lastFetchAttemptMs = now
        _isRefreshing.value = true

        scope.launch {
            try {
                val rawJson = fetchLiveConfigJson()
                if (!rawJson.isNullOrBlank()) {
                    val parsed = EclipseRemoteConfigParser.parseAppConfig(rawJson, APP_ID)
                    if (parsed != null) {
                        _config.value = parsed
                        val syncedAt = System.currentTimeMillis()
                        _lastSyncMs.value = syncedAt
                        saveCachedConfig(appContext, rawJson, syncedAt)
                    }
                }
            } finally {
                _isRefreshing.value = false
                fetchInFlight.set(false)
            }
        }
    }

    fun isFeatureEnabled(key: String, defaultValue: Boolean = false): Boolean {
        return _config.value.isFeatureEnabled(key, defaultValue)
    }

    fun getRemoteVar(key: String, defaultValue: String = ""): String {
        return _config.value.getRemoteVar(key, defaultValue)
    }

    fun getVar(key: String, defaultValue: String = ""): String {
        return getRemoteVar(key, defaultValue)
    }

    private fun loadCachedConfig(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val cachedJson = prefs.getString(KEY_CACHED_JSON, null)
            val cachedTime = prefs.getLong(KEY_LAST_SYNC_MS, 0L)
            if (!cachedJson.isNullOrBlank()) {
                EclipseRemoteConfigParser.parseAppConfig(cachedJson, APP_ID)?.let { parsed ->
                    _config.value = parsed
                    _lastSyncMs.value = cachedTime
                }
            }
        } catch (_: Exception) {
            // Keep safe default config if local cache cannot be read
        }
    }

    private fun saveCachedConfig(context: Context, rawJson: String, syncedAtMs: Long) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_CACHED_JSON, rawJson)
                .putLong(KEY_LAST_SYNC_MS, syncedAtMs)
                .apply()
        } catch (_: Exception) {
            // Ignore disk write issues cleanly
        }
    }

    private suspend fun fetchLiveConfigJson(): String? = withContext(Dispatchers.IO) {
        // Primary: GitHub Contents API with raw media type for instant 0-second updates
        val primary = executeGet(
            urlString = GITHUB_API_URL,
            extraHeaders = mapOf(
                "Accept" to "application/vnd.github.raw+json",
                "Cache-Control" to "no-cache",
                "User-Agent" to "EclipseCore-Android"
            )
        )
        if (!primary.isNullOrBlank()) {
            return@withContext primary
        }

        // Fallback: raw.githubusercontent.com with cache-busting timestamp
        val fallbackUrl = "$RAW_FALLBACK_URL?t=${System.currentTimeMillis()}"
        executeGet(
            urlString = fallbackUrl,
            extraHeaders = mapOf(
                "Cache-Control" to "no-cache",
                "User-Agent" to "EclipseCore-Android"
            )
        )
    }

    private fun executeGet(
        urlString: String,
        extraHeaders: Map<String, String>
    ): String? {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(urlString)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = NETWORK_TIMEOUT_MS
                readTimeout = NETWORK_TIMEOUT_MS
                useCaches = false
                instanceFollowRedirects = true
                for ((header, value) in extraHeaders) {
                    setRequestProperty(header, value)
                }
            }

            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                return null
            }

            BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { reader ->
                val sb = StringBuilder()
                val buffer = CharArray(4096)
                var totalChars = 0
                while (true) {
                    val read = reader.read(buffer)
                    if (read == -1) break
                    totalChars += read
                    if (totalChars > MAX_RESPONSE_BYTES) {
                        return null
                    }
                    sb.append(buffer, 0, read)
                }
                sb.toString().trim().takeIf { it.isNotEmpty() }
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}
