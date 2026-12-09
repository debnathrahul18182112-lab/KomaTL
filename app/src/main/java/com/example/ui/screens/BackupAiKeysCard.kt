package com.example.ui.screens

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.AppSettings
import com.example.translation.OfflineMlKitTranslator
import com.example.ui.theme.AuroraTeal
import com.example.ui.theme.CoralError
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.GlassBorderBright
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassSurfaceElevated
import com.example.ui.theme.JetBrainsMonoFontFamily
import kotlinx.coroutines.launch

private const val GROQ_KEYS_URL = "https://console.groq.com/keys"
private const val CLOUDFLARE_DASH_URL = "https://dash.cloudflare.com/"
private const val SARVAM_KEYS_URL = "https://dashboard.sarvam.ai/"
private const val OPENROUTER_KEYS_URL = "https://openrouter.ai/keys"

@Composable
internal fun BackupAiKeysCard(
    settings: AppSettings,
    onSaveGroqApiKey: (String) -> Unit,
    onSaveCloudflareConfig: (accountId: String, apiToken: String) -> Unit,
    onSaveSarvamApiKey: (String) -> Unit,
    onSaveOpenRouterApiKey: (String) -> Unit,
    onOfflineFallbackChange: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val offlineTranslator = remember { OfflineMlKitTranslator() }

    var groqDraft by remember { mutableStateOf(settings.groqApiKey) }
    var cloudflareAccountIdDraft by remember { mutableStateOf(settings.cloudflareAccountId) }
    var cloudflareApiTokenDraft by remember { mutableStateOf(settings.cloudflareApiToken) }
    var sarvamDraft by remember { mutableStateOf(settings.sarvamApiKey) }
    var openRouterDraft by remember { mutableStateOf(settings.openRouterApiKey) }
    var showGroqKey by remember { mutableStateOf(false) }
    var showCloudflareToken by remember { mutableStateOf(false) }
    var showSarvamKey by remember { mutableStateOf(false) }
    var showOpenRouterKey by remember { mutableStateOf(false) }

    var isOfflineModelReady by remember { mutableStateOf(false) }
    var isDownloadingOfflineModel by remember { mutableStateOf(false) }
    var offlineModelError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        isOfflineModelReady = offlineTranslator.isModelDownloaded()
    }

    LaunchedEffect(settings.groqApiKey) {
        if (groqDraft != settings.groqApiKey) groqDraft = settings.groqApiKey
    }
    LaunchedEffect(settings.cloudflareAccountId) {
        if (cloudflareAccountIdDraft != settings.cloudflareAccountId) {
            cloudflareAccountIdDraft = settings.cloudflareAccountId
        }
    }
    LaunchedEffect(settings.cloudflareApiToken) {
        if (cloudflareApiTokenDraft != settings.cloudflareApiToken) {
            cloudflareApiTokenDraft = settings.cloudflareApiToken
        }
    }
    LaunchedEffect(settings.sarvamApiKey) {
        if (sarvamDraft != settings.sarvamApiKey) sarvamDraft = settings.sarvamApiKey
    }
    LaunchedEffect(settings.openRouterApiKey) {
        if (openRouterDraft != settings.openRouterApiKey) openRouterDraft = settings.openRouterApiKey
    }

    GlassCard(
        shape = RoundedCornerShape(22.dp),
        contentPadding = 16.dp,
        modifier = Modifier.testTag("settings_backup_ai_keys_card")
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Default.Bolt,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.settings_backup_keys_section),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = stringResource(R.string.settings_backup_keys_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(14.dp))

        // Groq API Key
        BackupKeyInputSection(
            label = stringResource(R.string.settings_groq_key_label),
            placeholder = stringResource(R.string.settings_groq_key_hint),
            value = groqDraft,
            isSaved = settings.hasGroqKey && groqDraft.trim() == settings.groqApiKey,
            isVisible = showGroqKey,
            linkText = stringResource(R.string.settings_groq_link_action),
            inputTestTag = "settings_groq_key_input",
            saveButtonTestTag = "settings_groq_key_save",
            linkTestTag = "settings_groq_key_link",
            onValueChange = { groqDraft = it },
            onToggleVisible = { showGroqKey = !showGroqKey },
            onSave = { onSaveGroqApiKey(groqDraft) },
            onOpenLink = {
                try {
                    uriHandler.openUri(GROQ_KEYS_URL)
                } catch (_: Exception) {
                    Toast.makeText(context, "Visit console.groq.com/keys", Toast.LENGTH_SHORT).show()
                }
            }
        )

        Spacer(modifier = Modifier.height(14.dp))
        HorizontalDivider(color = GlassBorderSubtle)
        Spacer(modifier = Modifier.height(14.dp))

        // Cloudflare Workers AI (Account ID + Masked API Token)
        CloudflareCredentialsSection(
            accountId = cloudflareAccountIdDraft,
            apiToken = cloudflareApiTokenDraft,
            isSaved = settings.hasCloudflareConfig &&
                cloudflareAccountIdDraft.trim() == settings.cloudflareAccountId &&
                cloudflareApiTokenDraft.trim() == settings.cloudflareApiToken,
            isTokenVisible = showCloudflareToken,
            onAccountIdChange = { cloudflareAccountIdDraft = it },
            onApiTokenChange = { cloudflareApiTokenDraft = it },
            onToggleTokenVisible = { showCloudflareToken = !showCloudflareToken },
            onSave = {
                onSaveCloudflareConfig(cloudflareAccountIdDraft, cloudflareApiTokenDraft)
            },
            onOpenDashboard = {
                try {
                    uriHandler.openUri(CLOUDFLARE_DASH_URL)
                } catch (_: Exception) {
                    Toast.makeText(context, "Visit dash.cloudflare.com", Toast.LENGTH_SHORT).show()
                }
            }
        )

        Spacer(modifier = Modifier.height(14.dp))
        HorizontalDivider(color = GlassBorderSubtle)
        Spacer(modifier = Modifier.height(14.dp))

        // Sarvam.ai API Key (Token Factory — Gemma 4)
        BackupKeyInputSection(
            label = stringResource(R.string.settings_sarvam_key_label),
            placeholder = stringResource(R.string.settings_sarvam_key_hint),
            value = sarvamDraft,
            isSaved = settings.hasSarvamKey && sarvamDraft.trim() == settings.sarvamApiKey,
            isVisible = showSarvamKey,
            linkText = stringResource(R.string.settings_sarvam_link_action),
            inputTestTag = "settings_sarvam_key_input",
            saveButtonTestTag = "settings_sarvam_key_save",
            linkTestTag = "settings_sarvam_key_link",
            onValueChange = { sarvamDraft = it },
            onToggleVisible = { showSarvamKey = !showSarvamKey },
            onSave = { onSaveSarvamApiKey(sarvamDraft) },
            onOpenLink = {
                try {
                    uriHandler.openUri(SARVAM_KEYS_URL)
                } catch (_: Exception) {
                    Toast.makeText(context, "Visit dashboard.sarvam.ai", Toast.LENGTH_SHORT).show()
                }
            }
        )

        Spacer(modifier = Modifier.height(14.dp))
        HorizontalDivider(color = GlassBorderSubtle)
        Spacer(modifier = Modifier.height(14.dp))

        // OpenRouter API Key
        BackupKeyInputSection(
            label = stringResource(R.string.settings_openrouter_key_label),
            placeholder = stringResource(R.string.settings_openrouter_key_hint),
            value = openRouterDraft,
            isSaved = settings.hasOpenRouterKey && openRouterDraft.trim() == settings.openRouterApiKey,
            isVisible = showOpenRouterKey,
            linkText = stringResource(R.string.settings_openrouter_link_action),
            inputTestTag = "settings_openrouter_key_input",
            saveButtonTestTag = "settings_openrouter_key_save",
            linkTestTag = "settings_openrouter_key_link",
            onValueChange = { openRouterDraft = it },
            onToggleVisible = { showOpenRouterKey = !showOpenRouterKey },
            onSave = { onSaveOpenRouterApiKey(openRouterDraft) },
            onOpenLink = {
                try {
                    uriHandler.openUri(OPENROUTER_KEYS_URL)
                } catch (_: Exception) {
                    Toast.makeText(context, "Visit openrouter.ai/keys", Toast.LENGTH_SHORT).show()
                }
            }
        )

        Spacer(modifier = Modifier.height(14.dp))
        HorizontalDivider(color = GlassBorderSubtle)
        Spacer(modifier = Modifier.height(10.dp))

        // Offline ML Kit Emergency Fallback Toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp)
            ) {
                Text(
                    text = stringResource(R.string.settings_offline_fallback_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = stringResource(R.string.settings_offline_fallback_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.enableOfflineFallback,
                onCheckedChange = onOfflineFallbackChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = AuroraTeal
                ),
                modifier = Modifier.testTag("settings_offline_fallback_switch")
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Live Offline JA->EN Model Status & 1-Tap Download Button (4G/5G + Wi-Fi)
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = GlassSurfaceElevated,
            border = BorderStroke(
                width = 1.dp,
                color = if (isOfflineModelReady) {
                    EmeraldSuccess.copy(alpha = 0.45f)
                } else {
                    GlassBorderBright
                }
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("settings_offline_model_status_card")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.settings_offline_model_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Surface(
                        color = when {
                            isDownloadingOfflineModel -> MaterialTheme.colorScheme.primaryContainer
                            isOfflineModelReady -> EmeraldContainer
                            else -> MaterialTheme.colorScheme.surface
                        },
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(
                            width = 1.dp,
                            color = when {
                                isDownloadingOfflineModel -> MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                                isOfflineModelReady -> EmeraldSuccess.copy(alpha = 0.45f)
                                else -> GlassBorderBright
                            }
                        )
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                        ) {
                            when {
                                isDownloadingOfflineModel -> {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(11.dp),
                                        strokeWidth = 1.8.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = stringResource(R.string.settings_offline_status_downloading),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.testTag("settings_offline_model_status_text")
                                    )
                                }

                                isOfflineModelReady -> {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        tint = EmeraldSuccess,
                                        modifier = Modifier.size(12.dp)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = stringResource(R.string.settings_offline_status_ready),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = EmeraldSuccess,
                                        modifier = Modifier.testTag("settings_offline_model_status_text")
                                    )
                                }

                                else -> {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.onSurfaceVariant)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = stringResource(R.string.settings_offline_status_not_downloaded),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.testTag("settings_offline_model_status_text")
                                    )
                                }
                            }
                        }
                    }
                }

                if (isOfflineModelReady) {
                    OutlinedButton(
                        onClick = {
                            if (isDownloadingOfflineModel) return@OutlinedButton
                            isDownloadingOfflineModel = true
                            offlineModelError = null
                            scope.launch {
                                val res = offlineTranslator.downloadModelNow()
                                isDownloadingOfflineModel = false
                                res.fold(
                                    onSuccess = {
                                        isOfflineModelReady = offlineTranslator.isModelDownloaded()
                                        Toast.makeText(
                                            context,
                                            "Offline JA→EN model verified and ready",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    },
                                    onFailure = { err ->
                                        offlineModelError = err.localizedMessage ?: "Offline model download failed"
                                    }
                                )
                            }
                        },
                        enabled = !isDownloadingOfflineModel,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, EmeraldSuccess.copy(alpha = 0.55f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = EmeraldSuccess),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("settings_download_offline_model_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.settings_offline_download_cta),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                } else {
                    Button(
                        onClick = {
                            if (isDownloadingOfflineModel) return@Button
                            isDownloadingOfflineModel = true
                            offlineModelError = null
                            scope.launch {
                                val res = offlineTranslator.downloadModelNow()
                                isDownloadingOfflineModel = false
                                res.fold(
                                    onSuccess = {
                                        isOfflineModelReady = offlineTranslator.isModelDownloaded()
                                        Toast.makeText(
                                            context,
                                            "Offline JA→EN model downloaded and ready",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    },
                                    onFailure = { err ->
                                        offlineModelError = err.localizedMessage ?: "Offline model download failed"
                                    }
                                )
                            }
                        },
                        enabled = !isDownloadingOfflineModel,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("settings_download_offline_model_button")
                    ) {
                        if (isDownloadingOfflineModel) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.settings_offline_status_downloading),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.settings_offline_download_cta),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                offlineModelError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = CoralError,
                        modifier = Modifier.testTag("settings_offline_model_error_text")
                    )
                }
            }
        }
    }
}

@Composable
private fun BackupKeyInputSection(
    label: String,
    placeholder: String,
    value: String,
    isSaved: Boolean,
    isVisible: Boolean,
    linkText: String,
    inputTestTag: String,
    saveButtonTestTag: String,
    linkTestTag: String,
    onValueChange: (String) -> Unit,
    onToggleVisible: () -> Unit,
    onSave: () -> Unit,
    onOpenLink: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (isSaved) {
                Surface(
                    color = EmeraldContainer,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, EmeraldSuccess.copy(alpha = 0.45f))
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = EmeraldSuccess,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.settings_key_saved_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = EmeraldSuccess
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                placeholder = {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = JetBrainsMonoFontFamily
                    )
                },
                singleLine = true,
                visualTransformation = if (isVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = onToggleVisible) {
                        Icon(
                            imageVector = if (isVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = stringResource(R.string.cd_toggle_key_visibility),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                },
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = GlassBorderBright,
                    focusedContainerColor = GlassSurfaceElevated,
                    unfocusedContainerColor = GlassSurfaceElevated
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag(inputTestTag)
            )

            Button(
                onClick = onSave,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier.testTag(saveButtonTestTag)
            ) {
                Text(
                    text = stringResource(R.string.settings_save_key_short),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Surface(
            onClick = onOpenLink,
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
            border = BorderStroke(1.dp, AuroraTeal.copy(alpha = 0.28f)),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(linkTestTag)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = linkText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun CloudflareCredentialsSection(
    accountId: String,
    apiToken: String,
    isSaved: Boolean,
    isTokenVisible: Boolean,
    onAccountIdChange: (String) -> Unit,
    onApiTokenChange: (String) -> Unit,
    onToggleTokenVisible: () -> Unit,
    onSave: () -> Unit,
    onOpenDashboard: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.settings_cloudflare_section_label),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            if (isSaved) {
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    color = EmeraldContainer,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, EmeraldSuccess.copy(alpha = 0.45f))
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = EmeraldSuccess,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.settings_key_saved_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = EmeraldSuccess
                        )
                    }
                }
            }
        }

        // Plain-text Cloudflare Account ID
        OutlinedTextField(
            value = accountId,
            onValueChange = onAccountIdChange,
            label = {
                Text(
                    text = stringResource(R.string.settings_cloudflare_account_id_label),
                    style = MaterialTheme.typography.labelMedium
                )
            },
            placeholder = {
                Text(
                    text = stringResource(R.string.settings_cloudflare_account_id_hint),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = JetBrainsMonoFontFamily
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
                .testTag("settings_cloudflare_account_id_input")
        )

        // Masked Cloudflare API Token
        OutlinedTextField(
            value = apiToken,
            onValueChange = onApiTokenChange,
            label = {
                Text(
                    text = stringResource(R.string.settings_cloudflare_token_label),
                    style = MaterialTheme.typography.labelMedium
                )
            },
            placeholder = {
                Text(
                    text = stringResource(R.string.settings_cloudflare_token_hint),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = JetBrainsMonoFontFamily
                )
            },
            supportingText = {
                Text(
                    text = stringResource(R.string.settings_cloudflare_token_helper),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            singleLine = true,
            visualTransformation = if (isTokenVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                IconButton(onClick = onToggleTokenVisible) {
                    Icon(
                        imageVector = if (isTokenVisible) {
                            Icons.Default.VisibilityOff
                        } else {
                            Icons.Default.Visibility
                        },
                        contentDescription = stringResource(R.string.cd_toggle_key_visibility),
                        modifier = Modifier.size(18.dp)
                    )
                }
            },
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = GlassBorderBright,
                focusedContainerColor = GlassSurfaceElevated,
                unfocusedContainerColor = GlassSurfaceElevated
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("settings_cloudflare_api_token_input")
        )

        Button(
            onClick = onSave,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("settings_cloudflare_save_button")
        ) {
            Text(
                text = stringResource(R.string.settings_cloudflare_save_cta),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold
            )
        }

        Surface(
            onClick = onOpenDashboard,
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
            border = BorderStroke(1.dp, AuroraTeal.copy(alpha = 0.28f)),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("settings_cloudflare_link")
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.settings_cloudflare_link_action),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

