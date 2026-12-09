package com.example.ui.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.data.ApiKeyEntry
import com.example.data.AppSettings
import com.example.data.ModelPreset
import com.example.data.TranslationEngineMode
import com.example.translation.DiscoveredModel
import com.example.translation.GeminiMangaTranslator
import com.example.translation.ModelDiscoveryResult
import com.example.ui.theme.AuroraTeal
import com.example.ui.theme.CoralError
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.GlassBorderBright
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.GlassSurfaceElevated
import com.example.ui.theme.GlassSurfaceHighest
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.glassBorderBrush
import com.example.update.ApkDownloadProgress
import com.example.update.ApkDownloadResult
import com.example.update.AppUpdateChecker
import com.example.update.AppUpdateInfo
import com.example.update.UpdateCheckResult
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val AI_STUDIO_API_KEY_URL = "https://aistudio.google.com/apikey"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    isSyncing: Boolean,
    onSignInGoogle: () -> Unit,
    onSyncNow: () -> Unit,
    onSignOutGoogle: () -> Unit,
    onSaveGistConfig: (token: String, gistId: String) -> Unit,
    onPushGist: (token: String, gistId: String) -> Unit,
    onPullGist: (token: String, gistId: String) -> Unit,
    onAddApiKey: (key: String, label: String) -> Unit,
    onDeleteApiKey: (id: String) -> Unit,
    onMoveApiKey: (id: String, delta: Int) -> Unit,
    onSelectModelPreset: (ModelPreset) -> Unit,
    onSelectFetchedModel: (String) -> Unit,
    onCustomModelChange: (String) -> Unit,
    onSelectEngineMode: (TranslationEngineMode) -> Unit,
    onSaveGroqApiKey: (String) -> Unit,
    onSaveOpenRouterApiKey: (String) -> Unit,
    onOfflineFallbackChange: (Boolean) -> Unit,
    onTranslateSfxChange: (Boolean) -> Unit,
    onAutoRetryChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val updateChecker = remember { AppUpdateChecker() }
    val translator = remember { GeminiMangaTranslator() }

    var showAddKeyDialog by remember { mutableStateOf(false) }
    var engineMenuExpanded by remember { mutableStateOf(false) }
    var modelMenuExpanded by remember { mutableStateOf(false) }
    var isDetectingModels by remember { mutableStateOf(false) }
    var discoveredModels by remember { mutableStateOf<List<DiscoveredModel>>(emptyList()) }
    var modelDiscoveryNote by remember { mutableStateOf<String?>(null) }
    var modelDiscoveryIsError by remember { mutableStateOf(false) }

    // Live in-app update state (zero Chrome/GitHub redirect!)
    var isCheckingUpdates by remember { mutableStateOf(false) }
    var updateStatusText by remember { mutableStateOf<String?>(null) }
    var updateStatusIsError by remember { mutableStateOf(false) }
    var availableUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var isDownloadingApk by remember { mutableStateOf(false) }
    var apkDownloadProgress by remember { mutableStateOf<ApkDownloadProgress?>(null) }
    var downloadedApkFile by remember { mutableStateOf<File?>(null) }
    var needsInstallPermission by remember { mutableStateOf(false) }
    var updateDialogError by remember { mutableStateOf<String?>(null) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }

    val revealedKeys = remember { mutableStateMapOf<String, Boolean>() }

    // Automatically launches Android Package Installer the moment user grants "Install unknown apps"
    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        val apk = downloadedApkFile
        if (apk != null && apk.exists()) {
            if (updateChecker.canRequestPackageInstalls(context)) {
                needsInstallPermission = false
                val launched = updateChecker.launchApkInstaller(context, apk)
                if (launched) {
                    availableUpdate = null
                    updateStatusText = "Installer opened for update."
                    updateStatusIsError = false
                } else {
                    updateDialogError = "Could not launch the Android installer for the downloaded APK."
                }
            } else {
                needsInstallPermission = true
                updateDialogError = "Please allow \"Install unknown apps\" for KomaTL so the update can install."
            }
        }
    }

    fun triggerApkInstall(apkFile: File) {
        if (updateChecker.canRequestPackageInstalls(context)) {
            needsInstallPermission = false
            val launched = updateChecker.launchApkInstaller(context, apkFile)
            if (launched) {
                availableUpdate = null
                updateStatusText = "Update downloaded — installer opened."
                updateStatusIsError = false
            } else {
                updateDialogError = "Unable to launch package installer. Try tapping Install Update again."
            }
        } else {
            needsInstallPermission = true
            updateDialogError = null
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxSize()
                .testTag("settings_screen_list"),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 112.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item(key = "settings_header") {
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            // 0. Account & Cross-App Sync (Shared with KomaVault)
            item(key = "google_account_sync_section") {
                GoogleAccountSyncCard(
                    settings = settings,
                    isSyncing = isSyncing,
                    onSignInGoogle = onSignInGoogle,
                    onSyncNow = onSyncNow,
                    onSignOutGoogle = onSignOutGoogle
                )
            }

            item(key = "shared_gist_sync_section") {
                SharedGistSyncCard(
                    settings = settings,
                    isSyncing = isSyncing,
                    onSaveGistConfig = onSaveGistConfig,
                    onPushGist = onPushGist,
                    onPullGist = onPullGist
                )
            }

            // 1. Gemini API Keys Manager
            item(key = "api_keys_section") {
                GlassCard(shape = RoundedCornerShape(22.dp), contentPadding = 16.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Key,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.settings_keys_section),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = CircleShape
                            ) {
                                Text(
                                    text = settings.apiKeys.size.toString(),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                        }

                        Button(
                            onClick = { showAddKeyDialog = true },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier.testTag("settings_add_key_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.settings_add_key),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = stringResource(R.string.settings_keys_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Surface(
                        onClick = {
                            try {
                                uriHandler.openUri(AI_STUDIO_API_KEY_URL)
                            } catch (_: Exception) {
                                Toast.makeText(
                                    context,
                                    "Visit aistudio.google.com/apikey",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                        border = BorderStroke(1.dp, AuroraTeal.copy(alpha = 0.35f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("settings_ai_studio_link")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.settings_ai_studio_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(R.string.settings_ai_studio_action),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    if (settings.apiKeys.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = GlassSurfaceElevated,
                            border = BorderStroke(1.dp, GlassBorderSubtle),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.settings_no_keys),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(14.dp)
                            )
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            settings.apiKeys.forEachIndexed { index, entry ->
                                ApiKeyRowItem(
                                    index = index,
                                    totalCount = settings.apiKeys.size,
                                    entry = entry,
                                    isRevealed = revealedKeys[entry.id] == true,
                                    onToggleReveal = {
                                        revealedKeys[entry.id] = !(revealedKeys[entry.id] == true)
                                    },
                                    onMoveUp = { onMoveApiKey(entry.id, -1) },
                                    onMoveDown = { onMoveApiKey(entry.id, +1) },
                                    onDelete = { onDeleteApiKey(entry.id) }
                                )
                            }
                        }
                    }
                }
            }

            // 1b. Backup AI Keys (GroqCloud, OpenRouter Vision, Offline ML Kit Fallback)
            item(key = "backup_ai_keys_section") {
                BackupAiKeysCard(
                    settings = settings,
                    onSaveGroqApiKey = onSaveGroqApiKey,
                    onSaveOpenRouterApiKey = onSaveOpenRouterApiKey,
                    onOfflineFallbackChange = onOfflineFallbackChange
                )
            }

            // 2. Translation Preferences
            item(key = "translation_prefs_section") {
                GlassCard(
                    modifier = Modifier.animateContentSize(spring(stiffness = Spring.StiffnessMediumLow)),
                    shape = RoundedCornerShape(22.dp),
                    contentPadding = 16.dp
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Translate,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.settings_translation_section),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // Translation Engine Mode Selector (5 options)
                    Text(
                        text = stringResource(R.string.settings_engine_mode_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    ExposedDropdownMenuBox(
                        expanded = engineMenuExpanded,
                        onExpandedChange = { engineMenuExpanded = !engineMenuExpanded },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedTextField(
                            value = settings.engineMode.description,
                            onValueChange = {},
                            readOnly = true,
                            singleLine = true,
                            trailingIcon = {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded = engineMenuExpanded)
                            },
                            shape = RoundedCornerShape(14.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = MaterialTheme.colorScheme.primary,
                                unfocusedBorderColor = GlassBorderBright,
                                focusedContainerColor = GlassSurfaceElevated,
                                unfocusedContainerColor = GlassSurfaceElevated
                            ),
                            modifier = Modifier
                                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                                .fillMaxWidth()
                                .testTag("settings_engine_mode_dropdown")
                        )

                        ExposedDropdownMenu(
                            expanded = engineMenuExpanded,
                            onDismissRequest = { engineMenuExpanded = false },
                            containerColor = GlassSurfaceHighest
                        ) {
                            TranslationEngineMode.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                text = mode.title,
                                                style = MaterialTheme.typography.titleSmall,
                                                color = if (mode == settings.engineMode) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                }
                                            )
                                            Text(
                                                text = mode.description,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    },
                                    onClick = {
                                        onSelectEngineMode(mode)
                                        engineMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    HorizontalDivider(color = GlassBorderSubtle)
                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.settings_model_label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        TextButton(
                            onClick = {
                                val firstKey = settings.apiKeys.firstOrNull()?.key
                                if (firstKey.isNullOrBlank()) {
                                    modelDiscoveryNote = "Add a Gemini API key above first to detect available models."
                                    modelDiscoveryIsError = true
                                    return@TextButton
                                }
                                if (isDetectingModels) return@TextButton
                                isDetectingModels = true
                                modelDiscoveryNote = null
                                modelDiscoveryIsError = false
                                scope.launch {
                                    when (val res = translator.fetchAvailableModels(firstKey)) {
                                        is ModelDiscoveryResult.Success -> {
                                            val freeTierModels = res.models.filterNot {
                                                ModelPreset.isPaidOrDeprecatedModel(it.id)
                                            }
                                            discoveredModels = freeTierModels
                                            modelDiscoveryNote = "Found ${freeTierModels.size} live models enabled on your API key. Open dropdown to choose."
                                            modelDiscoveryIsError = false
                                            modelMenuExpanded = true
                                        }

                                        is ModelDiscoveryResult.Error -> {
                                            modelDiscoveryNote = res.message
                                            modelDiscoveryIsError = true
                                        }
                                    }
                                    isDetectingModels = false
                                }
                            },
                            enabled = !isDetectingModels,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.testTag("settings_detect_models_button")
                        ) {
                            if (isDetectingModels) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.settings_detecting_models),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = stringResource(R.string.settings_detect_models),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    ExposedDropdownMenuBox(
                        expanded = modelMenuExpanded,
                        onExpandedChange = { modelMenuExpanded = !modelMenuExpanded },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        val selectedLabel = if (settings.modelPreset == ModelPreset.CUSTOM) {
                            "${settings.activeModelId} (Custom / Detected)"
                        } else {
                            "${settings.modelPreset.title} (${settings.modelPreset.description})"
                        }
                        OutlinedTextField(
                            value = selectedLabel,
                            onValueChange = {},
                            readOnly = true,
                            singleLine = true,
                            trailingIcon = {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded = modelMenuExpanded)
                            },
                            shape = RoundedCornerShape(14.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = MaterialTheme.colorScheme.primary,
                                unfocusedBorderColor = GlassBorderBright,
                                focusedContainerColor = GlassSurfaceElevated,
                                unfocusedContainerColor = GlassSurfaceElevated
                            ),
                            modifier = Modifier
                                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                                .fillMaxWidth()
                                .testTag("settings_model_dropdown")
                        )

                        ExposedDropdownMenu(
                            expanded = modelMenuExpanded,
                            onDismissRequest = { modelMenuExpanded = false },
                            containerColor = GlassSurfaceHighest
                        ) {
                            if (discoveredModels.isNotEmpty()) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = "LIVE MODELS ON YOUR API KEY",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = EmeraldSuccess
                                        )
                                    },
                                    enabled = false,
                                    onClick = {}
                                )
                                discoveredModels.forEach { liveModel ->
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(
                                                    text = liveModel.id,
                                                    style = MaterialTheme.typography.titleSmall,
                                                    fontFamily = JetBrainsMonoFontFamily,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                Text(
                                                    text = liveModel.displayName,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        },
                                        onClick = {
                                            onSelectFetchedModel(liveModel.id)
                                            modelMenuExpanded = false
                                        }
                                    )
                                }
                                HorizontalDivider(color = GlassBorderSubtle)
                            }

                            ModelPreset.entries.forEach { preset ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                text = preset.title,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontFamily = if (preset == ModelPreset.CUSTOM) {
                                                    MaterialTheme.typography.titleSmall.fontFamily
                                                } else {
                                                    JetBrainsMonoFontFamily
                                                },
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                            Text(
                                                text = preset.description,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    },
                                    onClick = {
                                        onSelectModelPreset(preset)
                                        modelMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    modelDiscoveryNote?.let { note ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = note,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (modelDiscoveryIsError) CoralError else EmeraldSuccess
                        )
                    }

                    AnimatedVisibility(visible = settings.modelPreset == ModelPreset.CUSTOM) {
                        Column {
                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedTextField(
                                value = settings.customModelId,
                                onValueChange = onCustomModelChange,
                                placeholder = {
                                    Text(
                                        text = stringResource(R.string.settings_custom_model_hint),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                                    unfocusedBorderColor = GlassBorderBright,
                                    focusedContainerColor = GlassSurfaceElevated,
                                    unfocusedContainerColor = GlassSurfaceElevated
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("settings_custom_model_input")
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    HorizontalDivider(color = GlassBorderSubtle)
                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.settings_target_language_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.settings_target_language_value),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Surface(
                            color = GlassSurfaceElevated,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, GlassBorderBright)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(13.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "LOCKED",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = GlassBorderSubtle)
                    Spacer(modifier = Modifier.height(10.dp))

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_sfx_title),
                        subtitle = stringResource(R.string.settings_sfx_subtitle),
                        checked = settings.translateSfx,
                        testTag = "settings_sfx_switch",
                        onCheckedChange = onTranslateSfxChange
                    )

                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = GlassBorderSubtle)
                    Spacer(modifier = Modifier.height(10.dp))

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_retry_title),
                        subtitle = stringResource(R.string.settings_retry_subtitle),
                        checked = settings.autoRetryRateLimit,
                        testTag = "settings_retry_switch",
                        onCheckedChange = onAutoRetryChange
                    )
                }
            }

            // 3. Direct In-App Updater (Downloads & Installs Inside KomaTL)
            item(key = "updates_section") {
                val upToDateTemplate = stringResource(R.string.settings_update_up_to_date, BuildConfig.VERSION_NAME)
                GlassCard(shape = RoundedCornerShape(22.dp), contentPadding = 16.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Default.SystemUpdate,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.padding(end = 8.dp)) {
                                Text(
                                    text = stringResource(R.string.settings_updates_section),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Installed version v${BuildConfig.VERSION_NAME} • In-app updates",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        OutlinedButton(
                            onClick = {
                                if (isCheckingUpdates) return@OutlinedButton
                                isCheckingUpdates = true
                                updateStatusText = null
                                updateStatusIsError = false
                                scope.launch {
                                    when (val result = updateChecker.checkForUpdates()) {
                                        is UpdateCheckResult.UpdateAvailable -> {
                                            downloadedApkFile = null
                                            apkDownloadProgress = null
                                            needsInstallPermission = false
                                            updateDialogError = null
                                            availableUpdate = result.info
                                            updateStatusText = "New release v${result.info.latestVersion} ready to install in-app"
                                            updateStatusIsError = false
                                        }

                                        is UpdateCheckResult.UpToDate -> {
                                            updateStatusText = upToDateTemplate
                                            updateStatusIsError = false
                                            Toast.makeText(context, upToDateTemplate, Toast.LENGTH_SHORT).show()
                                        }

                                        is UpdateCheckResult.Error -> {
                                            updateStatusText = result.message
                                            updateStatusIsError = true
                                        }
                                    }
                                    isCheckingUpdates = false
                                }
                            },
                            enabled = !isCheckingUpdates,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                            modifier = Modifier.testTag("settings_check_updates_button")
                        ) {
                            if (isCheckingUpdates) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(15.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.settings_checking_updates),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            } else {
                                Text(
                                    text = stringResource(R.string.settings_check_updates),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }

                    updateStatusText?.let { statusMsg ->
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = statusMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (updateStatusIsError) CoralError else EmeraldSuccess,
                            modifier = Modifier.testTag("settings_update_status_text")
                        )
                    }
                }
            }

            // 4. About Card + Developer Credit Card
            item(key = "about_section") {
                GlassCard(shape = RoundedCornerShape(22.dp), contentPadding = 16.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_komatl_fg_1796767642541),
                            contentDescription = stringResource(R.string.app_name),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(52.dp)
                                .clip(RoundedCornerShape(14.dp))
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = stringResource(R.string.app_name),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = "v${BuildConfig.VERSION_NAME}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = stringResource(R.string.settings_about_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = GlassSurfaceElevated,
                        border = BorderStroke(1.dp, glassBorderBrush()),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("developer_credit_card")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
                                shape = CircleShape,
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.Code,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = stringResource(R.string.settings_dev_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(R.string.settings_dev_handle),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddKeyDialog) {
        AddApiKeyDialog(
            onDismiss = { showAddKeyDialog = false },
            onSave = { key, label ->
                onAddApiKey(key, label)
                showAddKeyDialog = false
            }
        )
    }

    // In-App Update Downloader & Installer Dialog (Zero Chrome / Zero GitHub redirect!)
    availableUpdate?.let { updateInfo ->
        AlertDialog(
            onDismissRequest = {
                if (!isDownloadingApk) {
                    availableUpdate = null
                }
            },
            containerColor = GlassSurfaceHighest,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            shape = RoundedCornerShape(26.dp),
            title = {
                Column {
                    Text(
                        text = stringResource(R.string.settings_update_available_title),
                        style = MaterialTheme.typography.titleLarge
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            R.string.settings_update_version_change,
                            BuildConfig.VERSION_NAME,
                            updateInfo.latestVersion
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = updateInfo.releaseNotes.ifBlank {
                            "A newer release of KomaTL is ready to download and install right inside the app."
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )

                    if (isDownloadingApk) {
                        val prog = apkDownloadProgress
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = stringResource(R.string.settings_update_downloading),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                if (prog != null && prog.percent >= 0) {
                                    Text(
                                        text = "${prog.percent}%",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                            if (prog != null && prog.percent >= 0) {
                                val animatedPct by animateFloatAsState(
                                    targetValue = (prog.percent / 100f).coerceIn(0f, 1f),
                                    animationSpec = spring(stiffness = Spring.StiffnessLow),
                                    label = "ApkDownloadPct"
                                )
                                LinearProgressIndicator(
                                    progress = { animatedPct },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(7.dp)
                                        .clip(RoundedCornerShape(4.dp)),
                                    color = MaterialTheme.colorScheme.primary,
                                    trackColor = GlassSurface,
                                    strokeCap = StrokeCap.Round
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(7.dp)
                                        .clip(RoundedCornerShape(4.dp)),
                                    color = MaterialTheme.colorScheme.primary,
                                    trackColor = GlassSurface,
                                    strokeCap = StrokeCap.Round
                                )
                            }
                            if (prog != null && prog.downloadedBytes > 0) {
                                val dlMb = prog.downloadedBytes / (1024f * 1024f)
                                val sizeLabel = if (prog.totalBytes > 0) {
                                    val totMb = prog.totalBytes / (1024f * 1024f)
                                    String.format(Locale.US, "%.1f MB / %.1f MB", dlMb, totMb)
                                } else {
                                    String.format(Locale.US, "%.1f MB downloaded", dlMb)
                                }
                                Text(
                                    text = sizeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    if (needsInstallPermission) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                            border = BorderStroke(1.dp, AuroraTeal.copy(alpha = 0.45f))
                        ) {
                            Text(
                                text = stringResource(R.string.settings_update_permission_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    updateDialogError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = CoralError
                        )
                    }
                }
            },
            confirmButton = {
                val readyApk = downloadedApkFile
                when {
                    isDownloadingApk -> {
                        Button(
                            onClick = {},
                            enabled = false,
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Downloading…")
                        }
                    }

                    readyApk != null && readyApk.exists() && needsInstallPermission -> {
                        Button(
                            onClick = {
                                unknownSourcesLauncher.launch(
                                    updateChecker.createUnknownSourcesIntent(context)
                                )
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.testTag("dialog_allow_install_button")
                        ) {
                            Text(
                                text = stringResource(R.string.settings_update_allow_install),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    readyApk != null && readyApk.exists() -> {
                        Button(
                            onClick = { triggerApkInstall(readyApk) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.testTag("dialog_install_update_button")
                        ) {
                            Text(
                                text = stringResource(R.string.settings_update_install_now),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    else -> {
                        Button(
                            onClick = {
                                if (isDownloadingApk) return@Button
                                isDownloadingApk = true
                                updateDialogError = null
                                apkDownloadProgress = ApkDownloadProgress(0L, -1L, -1)
                                downloadJob = scope.launch {
                                    when (
                                        val res = updateChecker.downloadApk(
                                            context = context,
                                            updateInfo = updateInfo,
                                            onProgress = { p -> apkDownloadProgress = p }
                                        )
                                    ) {
                                        is ApkDownloadResult.Success -> {
                                            isDownloadingApk = false
                                            downloadedApkFile = res.apkFile
                                            triggerApkInstall(res.apkFile)
                                        }

                                        is ApkDownloadResult.Error -> {
                                            isDownloadingApk = false
                                            updateDialogError = res.message
                                        }
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.testTag("dialog_download_update_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.settings_update_download),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        downloadJob?.cancel()
                        downloadJob = null
                        isDownloadingApk = false
                        availableUpdate = null
                    }
                ) {
                    Text(
                        text = if (isDownloadingApk) {
                            stringResource(R.string.library_cancel)
                        } else {
                            stringResource(R.string.settings_update_later)
                        }
                    )
                }
            }
        )
    }
}

@Composable
private fun ApiKeyRowItem(
    index: Int,
    totalCount: Int,
    entry: ApiKeyEntry,
    isRevealed: Boolean,
    onToggleReveal: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = GlassSurfaceElevated,
        border = BorderStroke(1.dp, glassBorderBrush()),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("api_key_row_${entry.id}")
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = if (index == 0) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        GlassSurface
                    },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = if (index == 0) "#1 PRIMARY" else "#${index + 1}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (index == 0) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Text(
                    text = entry.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                IconButton(
                    onClick = onToggleReveal,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = if (isRevealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = stringResource(R.string.cd_toggle_key_visibility),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }

                IconButton(
                    onClick = onMoveUp,
                    enabled = index > 0,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.ArrowUpward,
                        contentDescription = stringResource(R.string.cd_move_up),
                        modifier = Modifier.size(18.dp)
                    )
                }

                IconButton(
                    onClick = onMoveDown,
                    enabled = index < totalCount - 1,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.ArrowDownward,
                        contentDescription = stringResource(R.string.cd_move_down),
                        modifier = Modifier.size(18.dp)
                    )
                }

                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = stringResource(R.string.cd_delete_key),
                        tint = CoralError,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = if (isRevealed) entry.key else entry.maskedKey(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                uncheckedTrackColor = GlassSurfaceElevated,
                uncheckedBorderColor = GlassBorderBright
            ),
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
private fun AddApiKeyDialog(
    onDismiss: () -> Unit,
    onSave: (key: String, label: String) -> Unit
) {
    var apiKeyText by remember { mutableStateOf("") }
    var labelText by remember { mutableStateOf("") }
    var showRaw by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GlassSurfaceHighest,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                text = stringResource(R.string.settings_key_dialog_title),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = labelText,
                    onValueChange = { labelText = it },
                    label = { Text(stringResource(R.string.settings_key_label_hint)) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dialog_api_key_label_input")
                )

                OutlinedTextField(
                    value = apiKeyText,
                    onValueChange = { apiKeyText = it },
                    label = { Text(stringResource(R.string.settings_key_value_hint)) },
                    singleLine = true,
                    visualTransformation = if (showRaw) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { showRaw = !showRaw }) {
                            Icon(
                                imageVector = if (showRaw) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = stringResource(R.string.cd_toggle_key_visibility)
                            )
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dialog_api_key_value_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(apiKeyText, labelText) },
                enabled = apiKeyText.trim().isNotEmpty(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.testTag("dialog_save_api_key_button")
            ) {
                Text(stringResource(R.string.settings_key_save), fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.library_cancel))
            }
        }
    )
}
