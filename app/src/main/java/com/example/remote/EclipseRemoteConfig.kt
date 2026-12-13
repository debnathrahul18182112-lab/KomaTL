package com.example.remote

import org.json.JSONArray
import org.json.JSONObject

data class EclipseRemoteBanner(
    val id: String = "",
    val enabled: Boolean = false,
    val title: String = "",
    val message: String = "",
    val type: String = "info",
    val actionLabel: String = "",
    val actionUrl: String = "",
    val dismissible: Boolean = true
) {
    val hasContent: Boolean
        get() = title.isNotBlank() || message.isNotBlank()

    val dismissKey: String
        get() = id.ifBlank { "${type}_${title}_${message}".hashCode().toString() }
}

data class EclipseRemoteModule(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val enabled: Boolean = true,
    val type: String = TYPE_URL,
    val url: String = "",
    val inlineHtml: String = "",
    val badge: String = ""
) {
    val normalizedType: String
        get() = type.trim().lowercase()

    val isInlineHtml: Boolean
        get() = normalizedType == TYPE_INLINE_HTML ||
            (normalizedType != TYPE_URL && inlineHtml.isNotBlank() && url.isBlank())

    val isLaunchable: Boolean
        get() = enabled && if (isInlineHtml) inlineHtml.isNotBlank() else url.isNotBlank()

    companion object {
        const val TYPE_URL = "url"
        const val TYPE_INLINE_HTML = "inline_html"
    }
}

data class EclipseRemoteConfig(
    val maintenanceMode: Boolean = false,
    val maintenanceMessage: String = "",
    val banner: EclipseRemoteBanner? = null,
    val featureFlags: Map<String, Boolean> = emptyMap(),
    val remoteVars: Map<String, String> = emptyMap(),
    val dynamicModules: List<EclipseRemoteModule> = emptyList(),
    val updatedAt: String = ""
) {
    val activeBanner: EclipseRemoteBanner?
        get() = banner?.takeIf { it.enabled && it.hasContent }

    val enabledModules: List<EclipseRemoteModule>
        get() = dynamicModules.filter { it.isLaunchable }

    fun isFeatureEnabled(key: String, defaultValue: Boolean = false): Boolean {
        return featureFlags[key] ?: defaultValue
    }

    fun getRemoteVar(key: String, defaultValue: String = ""): String {
        return remoteVars[key] ?: defaultValue
    }
}

object EclipseRemoteConfigParser {

    fun parseAppConfig(rawJson: String, appId: String): EclipseRemoteConfig? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return null

        return try {
            val root = JSONObject(trimmed)
            val appsObject = root.optJSONObject("apps")
            val appObj = when {
                appsObject != null -> findAppObject(appsObject, appId)
                else -> null
            } ?: return null

            val maintenanceMode = appObj.optBooleanCompat("maintenanceMode", "maintenance_mode", false)
            val maintenanceMessage = appObj.optStringCompat("maintenanceMessage", "maintenance_message")
            val banner = parseBanner(appObj.optJSONObject("banner"))
            val featureFlags = parseBooleanMap(
                appObj.optJSONObject("featureFlags") ?: appObj.optJSONObject("feature_flags")
            )
            val remoteVars = parseStringMap(
                appObj.optJSONObject("remoteVars") ?: appObj.optJSONObject("remote_vars")
            )
            val dynamicModules = parseModules(
                appObj.optJSONArray("dynamicModules") ?: appObj.optJSONArray("dynamic_modules")
            )
            val updatedAt = appObj.optStringCompat("updatedAt", "updated_at")
                .ifBlank { root.optStringCompat("updatedAt", "updated_at") }

            EclipseRemoteConfig(
                maintenanceMode = maintenanceMode,
                maintenanceMessage = maintenanceMessage,
                banner = banner,
                featureFlags = featureFlags,
                remoteVars = remoteVars,
                dynamicModules = dynamicModules,
                updatedAt = updatedAt
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun findAppObject(appsObject: JSONObject, appId: String): JSONObject? {
        appsObject.optJSONObject(appId)?.let { return it }
        val keys = appsObject.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.equals(appId, ignoreCase = true)) {
                return appsObject.optJSONObject(key)
            }
        }
        return null
    }

    private fun parseBanner(obj: JSONObject?): EclipseRemoteBanner? {
        if (obj == null) return null
        val enabled = obj.optBooleanCompat("enabled", "active", false)
        val title = obj.optStringCompat("title", "heading")
        val message = obj.optStringCompat("message", "body")
        val type = obj.optStringCompat("type", "style").ifBlank { "info" }
        val id = obj.optStringCompat("id", "bannerId")
        val actionLabel = obj.optStringCompat("actionLabel", "action_label")
        val actionUrl = obj.optStringCompat("actionUrl", "action_url")
        val dismissible = if (obj.has("dismissible")) obj.optBoolean("dismissible", true) else true

        return EclipseRemoteBanner(
            id = id,
            enabled = enabled,
            title = title,
            message = message,
            type = type,
            actionLabel = actionLabel,
            actionUrl = actionUrl,
            dismissible = dismissible
        )
    }

    private fun parseBooleanMap(obj: JSONObject?): Map<String, Boolean> {
        if (obj == null) return emptyMap()
        val result = LinkedHashMap<String, Boolean>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = obj.opt(key)
            val boolVal = when (value) {
                is Boolean -> value
                is Number -> value.toInt() != 0
                is String -> value.equals("true", ignoreCase = true) || value == "1"
                else -> null
            }
            if (boolVal != null) {
                result[key] = boolVal
            }
        }
        return result
    }

    private fun parseStringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val result = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!obj.isNull(key)) {
                val value = obj.opt(key)
                if (value != null && value !== JSONObject.NULL) {
                    result[key] = value.toString()
                }
            }
        }
        return result
    }

    private fun parseModules(arr: JSONArray?): List<EclipseRemoteModule> {
        if (arr == null || arr.length() == 0) return emptyList()
        val list = ArrayList<EclipseRemoteModule>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val title = item.optStringCompat("title", "name")
            if (title.isBlank()) continue

            val id = item.optStringCompat("id", "moduleId").ifBlank { "module_$i" }
            val subtitle = item.optStringCompat("subtitle", "description")
            val enabled = if (item.has("enabled")) item.optBoolean("enabled", true) else true
            val url = item.optStringCompat("url", "targetUrl")
            val inlineHtml = item.optStringCompat("inlineHtml", "inline_html")
                .ifBlank { item.optString("html", "").trim() }
            val rawType = item.optStringCompat("type", "mode")
            val resolvedType = when {
                rawType.isNotBlank() -> rawType
                inlineHtml.isNotBlank() && url.isBlank() -> EclipseRemoteModule.TYPE_INLINE_HTML
                else -> EclipseRemoteModule.TYPE_URL
            }
            val badge = item.optStringCompat("badge", "tag")

            list.add(
                EclipseRemoteModule(
                    id = id,
                    title = title,
                    subtitle = subtitle,
                    enabled = enabled,
                    type = resolvedType,
                    url = url,
                    inlineHtml = inlineHtml,
                    badge = badge
                )
            )
        }
        return list
    }

    private fun JSONObject.optStringCompat(primary: String, fallback: String): String {
        if (has(primary) && !isNull(primary)) {
            val value = optString(primary, "").trim()
            if (value.isNotEmpty()) return value
        }
        if (has(fallback) && !isNull(fallback)) {
            val value = optString(fallback, "").trim()
            if (value.isNotEmpty()) return value
        }
        return ""
    }

    private fun JSONObject.optBooleanCompat(primary: String, fallback: String, defaultValue: Boolean): Boolean {
        if (has(primary) && !isNull(primary)) return optBoolean(primary, defaultValue)
        if (has(fallback) && !isNull(fallback)) return optBoolean(fallback, defaultValue)
        return defaultValue
    }
}
