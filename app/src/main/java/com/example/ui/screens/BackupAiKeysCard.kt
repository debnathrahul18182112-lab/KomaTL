package com.example.ui.screens

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.example.ui.theme.AuroraTeal
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.GlassBorderBright
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassSurfaceElevated
import com.example.ui.theme.JetBrainsMonoFontFamily

private const val GROQ_KEYS_URL = "https://console.groq.com/keys"
private const val OPENROUTER_KEYS_URL = "https://openrouter.ai/keys"

@Composable
internal fun BackupAiKeysCard(
    settings: AppSettings,
    onSaveGroqApiKey: (String) -> Unit,
    onSaveOpenRouterApiKey: (String) -> Unit,
    onOfflineFallbackChange: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    var groqDraft by remember { mutableStateOf(settings.groqApiKey) }
    var openRouterDraft by remember { mutableStateOf(settings.openRouterApiKey) }
    var showGroqKey by remember { mutableStateOf(false) }
    var showOpenRouterKey by remember { mutableStateOf(false) }

    LaunchedEffect(settings.groqApiKey) {
        if (groqDraft != settings.groqApiKey) groqDraft = settings.groqApiKey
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
