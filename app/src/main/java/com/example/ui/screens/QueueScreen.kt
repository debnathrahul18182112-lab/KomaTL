package com.example.ui.screens

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QueuePlayNext
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.R
import com.example.data.AppSettings
import com.example.data.MangaChapter
import com.example.data.TranslationEngineMode
import com.example.translation.QueueEngineState
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.AuroraTeal
import com.example.ui.theme.CoralError
import com.example.ui.theme.CoralErrorContainer
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.GlassBorderBright
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.GlassSurfaceElevated
import com.example.ui.theme.glassBorderBrush
import java.io.File

@Composable
fun QueueScreen(
    allChapters: List<MangaChapter>,
    queuedChapters: List<MangaChapter>,
    queueEngine: QueueEngineState,
    settings: AppSettings,
    onToggleQueueChapter: (MangaChapter) -> Unit,
    onMoveQueuedChapter: (String, Int) -> Unit,
    onStartOrResumeQueue: () -> Unit,
    onPauseQueue: () -> Unit,
    onCancelTranslation: () -> Unit,
    onClearQueue: () -> Unit,
    onNavigateToSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val queuedIds = queuedChapters.map { it.id }.toSet()

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxSize()
                .testTag("queue_screen_list"),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 112.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "queue_header") {
                Column {
                    Text(
                        text = stringResource(R.string.queue_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "${settings.activeEngineHeaderSummary} • English",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            item(key = "api_key_banner") {
                EngineStatusBanner(
                    settings = settings,
                    onConfigureClick = onNavigateToSettings
                )
            }

            val engineError = queueEngine.lastError
            if (!engineError.isNullOrBlank() && !queueEngine.isMissingApiKey) {
                item(key = "engine_error_banner") {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = CoralErrorContainer,
                        border = BorderStroke(1.dp, CoralError.copy(alpha = 0.55f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("queue_error_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.ErrorOutline,
                                contentDescription = null,
                                tint = CoralError,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = engineError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }

            if (queueEngine.isRunning || queueEngine.isPaused || queuedChapters.isNotEmpty()) {
                item(key = "live_engine_card") {
                    LiveTranslationControlCard(
                        queueEngine = queueEngine,
                        hasQueuedChapters = queuedChapters.isNotEmpty(),
                        canTranslateNow = settings.canTranslateNow,
                        onStartOrResume = onStartOrResumeQueue,
                        onPause = onPauseQueue,
                        onCancel = onCancelTranslation
                    )
                }
            }

            item(key = "active_queue_header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.queue_active_section),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = CircleShape
                        ) {
                            Text(
                                text = queuedChapters.size.toString(),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }

                    if (queuedChapters.isNotEmpty()) {
                        TextButton(
                            onClick = onClearQueue,
                            modifier = Modifier.testTag("clear_queue_button")
                        ) {
                            Text(
                                text = stringResource(R.string.queue_clear_all),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            if (queuedChapters.isEmpty()) {
                item(key = "queue_empty_card") {
                    GlassCard(
                        shape = RoundedCornerShape(20.dp),
                        contentPadding = 24.dp
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = Icons.Default.QueuePlayNext,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(34.dp)
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = stringResource(R.string.queue_empty_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.queue_empty_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                itemsIndexed(
                    items = queuedChapters,
                    key = { _, item -> "queued_${item.id}" }
                ) { index, chapter ->
                    val isCurrentlyTranslating =
                        queueEngine.isRunning && queueEngine.activeChapterId == chapter.id
                    QueuedChapterItemCard(
                        position = index + 1,
                        chapter = chapter,
                        isActivelyTranslating = isCurrentlyTranslating,
                        canMoveUp = index > 0 && !isCurrentlyTranslating,
                        canMoveDown = index < queuedChapters.lastIndex && !isCurrentlyTranslating,
                        onMoveUp = { onMoveQueuedChapter(chapter.id, -1) },
                        onMoveDown = { onMoveQueuedChapter(chapter.id, +1) },
                        onRemove = { onToggleQueueChapter(chapter) }
                    )
                }
            }

            item(key = "library_picker_header") {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.queue_library_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            if (allChapters.isEmpty()) {
                item(key = "no_library_chapters") {
                    GlassCard(shape = RoundedCornerShape(18.dp), contentPadding = 16.dp) {
                        Text(
                            text = stringResource(R.string.queue_no_library_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                items(
                    items = allChapters,
                    key = { "pick_${it.id}" }
                ) { chapter ->
                    LibraryQueuePickerRow(
                        chapter = chapter,
                        isQueued = chapter.id in queuedIds,
                        onToggle = { onToggleQueueChapter(chapter) }
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveTranslationControlCard(
    queueEngine: QueueEngineState,
    hasQueuedChapters: Boolean,
    canTranslateNow: Boolean,
    onStartOrResume: () -> Unit,
    onPause: () -> Unit,
    onCancel: () -> Unit
) {
    val rawProgress = if (queueEngine.totalPages > 0) {
        (queueEngine.currentPage.toFloat() / queueEngine.totalPages.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val progress by animateFloatAsState(
        targetValue = rawProgress,
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = "QueueEngineProgress"
    )

    GlassCard(
        modifier = Modifier
            .animateContentSize(spring(stiffness = Spring.StiffnessMediumLow))
            .testTag("queue_live_engine_card"),
        shape = RoundedCornerShape(22.dp),
        accentBorderColor = if (queueEngine.isRunning) AuroraTeal else null,
        borderWidth = if (queueEngine.isRunning) 1.5.dp else 1.dp,
        contentPadding = 18.dp
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    if (queueEngine.isRunning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.5.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                    }
                    Text(
                        text = queueEngine.activeChapterTitle
                            ?: if (queueEngine.isPaused) "Translation Paused" else "Ready to Translate",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (queueEngine.totalKeys > 0 && queueEngine.activeKeyIndex > 0) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = stringResource(
                                R.string.queue_active_key_badge,
                                queueEngine.activeKeyIndex,
                                queueEngine.totalKeys
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (queueEngine.totalPages > 0) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(
                                R.string.queue_progress_pages,
                                queueEngine.currentPage,
                                queueEngine.totalPages
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "${(rawProgress * 100).toInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = GlassSurfaceElevated,
                        strokeCap = StrokeCap.Round
                    )
                }
            }

            if (queueEngine.statusMessage.isNotBlank()) {
                Text(
                    text = queueEngine.statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (queueEngine.isRunning) {
                    Button(
                        onClick = onPause,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = GlassSurfaceElevated,
                            contentColor = MaterialTheme.colorScheme.onSurface
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("queue_pause_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Pause,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.queue_pause))
                    }

                    OutlinedButton(
                        onClick = onCancel,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, CoralError.copy(alpha = 0.65f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = CoralError),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("queue_cancel_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.queue_cancel))
                    }
                } else {
                    Button(
                        onClick = onStartOrResume,
                        enabled = hasQueuedChapters && canTranslateNow,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("queue_resume_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (queueEngine.isPaused) {
                                stringResource(R.string.queue_resume)
                            } else {
                                stringResource(R.string.queue_start)
                            },
                            fontWeight = FontWeight.Bold
                        )
                    }

                    if (queueEngine.isPaused) {
                        OutlinedButton(
                            onClick = onCancel,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, GlassBorderBright),
                            modifier = Modifier.testTag("queue_cancel_paused_button")
                        ) {
                            Text(stringResource(R.string.queue_cancel))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EngineStatusBanner(
    settings: AppSettings,
    onConfigureClick: () -> Unit
) {
    val isReady = settings.canTranslateNow
    val containerColor = if (isReady) EmeraldContainer else AmberContainer
    val accentColor = if (isReady) EmeraldSuccess else AmberWarning

    val titleText = when {
        !isReady -> stringResource(R.string.queue_engine_not_ready)
        settings.engineMode == TranslationEngineMode.OFFLINE_MLKIT ->
            "100% Offline ML Kit Ready • Unlimited"
        settings.engineMode == TranslationEngineMode.GROQ_OCR ->
            "GroqCloud Fast OCR + LLM Ready"
        settings.engineMode == TranslationEngineMode.CLOUDFLARE_OCR ->
            "Cloudflare Workers AI Ready (10K Neurons/day)"
        settings.engineMode == TranslationEngineMode.SARVAM_OCR ->
            "Sarvam.ai (Gemma 4 OCR + LLM) Ready"
        settings.engineMode == TranslationEngineMode.OPENROUTER_VISION ->
            "OpenRouter Free Vision Ready"
        settings.engineMode == TranslationEngineMode.GEMINI_ONLY -> {
            when (settings.apiKeys.size) {
                1 -> stringResource(R.string.queue_banner_ready_single)
                else -> stringResource(R.string.queue_banner_ready_plural, settings.apiKeys.size)
            }
        }
        else -> {
            val activeTiers = buildList {
                if (settings.hasGeminiKey) add("${settings.apiKeys.size} Gemini")
                if (settings.hasGroqKey) add("Groq")
                if (settings.hasCloudflareConfig) add("Cloudflare")
                if (settings.hasSarvamKey) add("Sarvam")
                if (settings.hasOpenRouterKey) add("OpenRouter")
                if (settings.enableOfflineFallback) add("Offline ML Kit")
            }
            "Auto Chain Ready • ${activeTiers.joinToString(" → ")}"
        }
    }

    val subtitleText = when {
        !isReady -> settings.missingEngineRequirementMessage
        settings.engineMode == TranslationEngineMode.AUTO_CHAIN && !settings.hasGeminiKey &&
            !settings.hasGroqKey && !settings.hasCloudflareConfig && !settings.hasSarvamKey &&
            !settings.hasOpenRouterKey && settings.enableOfflineFallback ->
            "No cloud keys set — translating offline via ML Kit (add Gemini/Groq/Cloudflare/Sarvam/OpenRouter keys in Settings for cloud AI)."
        else -> null
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = containerColor,
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.42f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("queue_api_key_banner")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = accentColor.copy(alpha = 0.20f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isReady) Icons.Default.Key else Icons.Default.WarningAmber,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (!subtitleText.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Button(
                onClick = onConfigureClick,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = accentColor,
                    contentColor = Color(0xFF041A15)
                ),
                modifier = Modifier.testTag("queue_configure_keys_button")
            ) {
                Text(
                    text = stringResource(R.string.queue_configure_cta),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun QueuedChapterItemCard(
    position: Int,
    chapter: MangaChapter,
    isActivelyTranslating: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit
) {
    val context = LocalContext.current
    GlassCard(
        modifier = Modifier.testTag("queued_item_${chapter.id}"),
        shape = RoundedCornerShape(20.dp),
        accentBorderColor = if (isActivelyTranslating) AuroraTeal else null,
        borderWidth = if (isActivelyTranslating) 1.5.dp else 1.dp,
        contentPadding = 12.dp
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.size(32.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = "#$position",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }

            Spacer(modifier = Modifier.width(10.dp))

            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(File(chapter.coverPath))
                    .crossfade(true)
                    .build(),
                contentDescription = stringResource(R.string.cd_chapter_cover),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(width = 44.dp, height = 60.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(GlassSurfaceElevated)
            )

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = chapter.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${chapter.translatedPages}/${chapter.totalPages} translated • ${chapter.sourceType.badgeLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    color = if (isActivelyTranslating) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        GlassSurfaceElevated
                    },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = if (isActivelyTranslating) {
                            stringResource(R.string.queue_status_active)
                        } else {
                            stringResource(R.string.queue_status_idle)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isActivelyTranslating) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row {
                    IconButton(
                        onClick = onMoveUp,
                        enabled = canMoveUp,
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
                        enabled = canMoveDown,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ArrowDownward,
                            contentDescription = stringResource(R.string.cd_move_down),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                IconButton(
                    onClick = onRemove,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.cd_remove_from_queue),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun LibraryQueuePickerRow(
    chapter: MangaChapter,
    isQueued: Boolean,
    onToggle: () -> Unit
) {
    val context = LocalContext.current
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (isQueued) GlassSurfaceElevated else GlassSurface,
        border = BorderStroke(
            width = 1.dp,
            brush = glassBorderBrush(if (isQueued) AuroraTeal else null)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onToggle)
            .testTag("queue_picker_row_${chapter.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(File(chapter.coverPath))
                    .crossfade(true)
                    .build(),
                contentDescription = stringResource(R.string.cd_chapter_cover),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(width = 40.dp, height = 54.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(GlassSurfaceElevated)
            )

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = chapter.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "${chapter.sourceType.badgeLabel} • ${chapter.translatedPages}/${chapter.totalPages} translated",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Icon(
                imageVector = if (isQueued) Icons.Default.CheckCircle else Icons.Default.AddCircleOutline,
                contentDescription = null,
                tint = if (isQueued) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}
