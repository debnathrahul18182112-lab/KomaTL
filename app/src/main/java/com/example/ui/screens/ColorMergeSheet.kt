package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CompareArrows
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.R
import com.example.data.ChapterRepository
import com.example.data.MangaChapter
import com.example.data.MangaPageItem
import com.example.translation.ColorMergeState
import com.example.ui.theme.AbyssalBackground
import com.example.ui.theme.AuroraSky
import com.example.ui.theme.AuroraTeal
import com.example.ui.theme.CoralError
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.GlassBorderBright
import com.example.ui.theme.GlassBorderSoft
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.GlassSurfaceElevated
import com.example.ui.theme.GlassSurfaceHighest
import com.example.ui.theme.glassBorderBrush
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ColorMergeSheet(
    chapters: List<MangaChapter>,
    selectedEnChapterId: String?,
    selectedColoredChapterId: String?,
    mergeState: ColorMergeState,
    hasAnyCloudKey: Boolean,
    onSelectEnChapter: (String) -> Unit,
    onSelectColoredChapter: (String) -> Unit,
    onImportEnglishChapter: () -> Unit,
    onImportColoredChapter: () -> Unit,
    onStartMerge: (enChapter: MangaChapter, coloredChapter: MangaChapter, pageOffset: Int, useAiSmartMatch: Boolean) -> Unit,
    onCancelMerge: () -> Unit,
    onOpenMergedInReader: (MangaChapter) -> Unit,
    onOpenMergedInYomi: (MangaChapter) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val chapterRepo = remember(context) { ChapterRepository(context.applicationContext) }

    var pageOffset by remember { mutableIntStateOf(0) }
    var useAiSmartMatch by remember { mutableStateOf(false) }

    val selectedEnChapter = chapters.firstOrNull { it.id == selectedEnChapterId }
    val selectedColoredChapter = chapters.firstOrNull { it.id == selectedColoredChapterId }

    var enPages by remember { mutableStateOf<List<MangaPageItem>>(emptyList()) }
    var coloredPages by remember { mutableStateOf<List<MangaPageItem>>(emptyList()) }

    LaunchedEffect(selectedEnChapter?.id, selectedEnChapter?.totalPages) {
        enPages = selectedEnChapter?.let { chapterRepo.getChapterPages(it.id) }.orEmpty()
    }

    LaunchedEffect(selectedColoredChapter?.id, selectedColoredChapter?.totalPages) {
        coloredPages = selectedColoredChapter?.let { chapterRepo.getChapterPages(it.id) }.orEmpty()
    }

    val previewEnFile: File? = enPages.firstOrNull()?.originalFile
    val targetColoredIdx = 0 + pageOffset
    val previewColoredFile: File? = coloredPages.getOrNull(targetColoredIdx)?.originalFile

    val sameChapterSelected = selectedEnChapter != null &&
        selectedColoredChapter != null &&
        selectedEnChapter.id == selectedColoredChapter.id

    val completedChapter = if (mergeState.isCompleted && mergeState.coloredChapterId != null) {
        chapters.firstOrNull { it.id == mergeState.coloredChapterId } ?: selectedColoredChapter
    } else {
        null
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = GlassSurfaceHighest,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
                .testTag("color_merge_sheet"),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, AuroraTeal.copy(alpha = 0.4f)),
                        modifier = Modifier.size(44.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Palette,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = stringResource(R.string.color_merge_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.color_merge_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("color_merge_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.library_cancel),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Picker 1: English Reference Chapter
            ChapterPickerSection(
                label = stringResource(R.string.color_merge_en_picker_label),
                placeholder = stringResource(R.string.color_merge_picker_placeholder),
                chapters = chapters,
                selectedChapter = selectedEnChapter,
                enabled = !mergeState.isRunning,
                dropdownTestTag = "color_merge_en_dropdown",
                importTestTag = "color_merge_import_en_button",
                onSelectChapter = { onSelectEnChapter(it.id) },
                onImportClick = onImportEnglishChapter
            )

            // Picker 2: Raw Colored Chapter
            ChapterPickerSection(
                label = stringResource(R.string.color_merge_colored_picker_label),
                placeholder = stringResource(R.string.color_merge_picker_placeholder),
                chapters = chapters,
                selectedChapter = selectedColoredChapter,
                enabled = !mergeState.isRunning,
                dropdownTestTag = "color_merge_colored_dropdown",
                importTestTag = "color_merge_import_colored_button",
                onSelectChapter = { onSelectColoredChapter(it.id) },
                onImportClick = onImportColoredChapter
            )

            // Page Offset Stepper + Live Side-by-Side Cover Preview
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = GlassSurface,
                border = BorderStroke(1.dp, glassBorderBrush()),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.color_merge_offset_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(
                                    R.string.color_merge_offset_mapping,
                                    1,
                                    1 + pageOffset
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = GlassSurfaceElevated,
                                border = BorderStroke(1.dp, GlassBorderBright),
                                modifier = Modifier.size(40.dp)
                            ) {
                                IconButton(
                                    onClick = { if (pageOffset > -10) pageOffset-- },
                                    enabled = !mergeState.isRunning && pageOffset > -10,
                                    modifier = Modifier.testTag("color_merge_offset_minus")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Remove,
                                        contentDescription = "Decrease page offset",
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.testTag("color_merge_offset_value")
                            ) {
                                Text(
                                    text = if (pageOffset >= 0) "+$pageOffset" else pageOffset.toString(),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }

                            Surface(
                                shape = CircleShape,
                                color = GlassSurfaceElevated,
                                border = BorderStroke(1.dp, GlassBorderBright),
                                modifier = Modifier.size(40.dp)
                            ) {
                                IconButton(
                                    onClick = { if (pageOffset < 10) pageOffset++ },
                                    enabled = !mergeState.isRunning && pageOffset < 10,
                                    modifier = Modifier.testTag("color_merge_offset_plus")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Add,
                                        contentDescription = "Increase page offset",
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Side-by-side live thumbnail preview
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AlignmentThumbnailCard(
                            label = stringResource(R.string.color_merge_preview_en_page, 1),
                            imageFile = previewEnFile,
                            emptyHint = if (selectedEnChapter == null) {
                                stringResource(R.string.color_merge_preview_select_en)
                            } else {
                                stringResource(R.string.color_merge_preview_out_of_range)
                            },
                            modifier = Modifier.weight(1f)
                        )

                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.CompareArrows,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )

                        AlignmentThumbnailCard(
                            label = stringResource(
                                R.string.color_merge_preview_colored_page,
                                1 + pageOffset
                            ),
                            imageFile = previewColoredFile,
                            emptyHint = if (selectedColoredChapter == null) {
                                stringResource(R.string.color_merge_preview_select_colored)
                            } else {
                                stringResource(R.string.color_merge_preview_out_of_range)
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // Optional AI Smart-Match Assist Toggle
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = GlassSurface,
                border = BorderStroke(1.dp, glassBorderBrush()),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.AutoAwesome,
                                    contentDescription = null,
                                    tint = AuroraTeal,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.color_merge_smart_match_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.color_merge_smart_match_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = useAiSmartMatch,
                            onCheckedChange = { useAiSmartMatch = it },
                            enabled = !mergeState.isRunning,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = MaterialTheme.colorScheme.primary
                            ),
                            modifier = Modifier.testTag("color_merge_smart_match_switch")
                        )
                    }

                    if (useAiSmartMatch && !hasAnyCloudKey) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.color_merge_smart_match_no_key_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = AuroraSky
                        )
                    }
                }
            }

            // Validation warning if same chapter selected
            if (sameChapterSelected) {
                Text(
                    text = stringResource(R.string.color_merge_same_chapter_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = CoralError
                )
            }

            // Error banner if any
            if (!mergeState.isRunning && !mergeState.lastError.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = CoralError.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, CoralError.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = mergeState.lastError,
                        style = MaterialTheme.typography.bodySmall,
                        color = CoralError,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            // Live Progress Panel
            AnimatedVisibility(visible = mergeState.isRunning) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = GlassSurfaceElevated,
                    border = BorderStroke(1.dp, AuroraTeal.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("color_merge_progress_panel")
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (mergeState.totalPages > 0) {
                                    stringResource(
                                        R.string.color_merge_progress_pages,
                                        mergeState.currentPage.coerceAtLeast(1).coerceAtMost(mergeState.totalPages),
                                        mergeState.totalPages
                                    )
                                } else {
                                    stringResource(R.string.color_merge_preparing)
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (mergeState.totalPages > 0) {
                                val pct = ((mergeState.currentPage * 100) / mergeState.totalPages).coerceIn(0, 100)
                                Text(
                                    text = "$pct%",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }

                        if (mergeState.totalPages > 0) {
                            val animatedProg by animateFloatAsState(
                                targetValue = (mergeState.currentPage.toFloat() / mergeState.totalPages.toFloat()).coerceIn(0f, 1f),
                                animationSpec = spring(stiffness = Spring.StiffnessLow),
                                label = "ColorMergeProgress"
                            )
                            LinearProgressIndicator(
                                progress = { animatedProg },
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

                        Text(
                            text = mergeState.statusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )

                        OutlinedButton(
                            onClick = onCancelMerge,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, CoralError.copy(alpha = 0.7f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = CoralError),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                                .testTag("color_merge_cancel_button")
                        ) {
                            Text(
                                text = stringResource(R.string.color_merge_cancel_cta),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            // Completed Banner + Direct Reader / Yomi Actions
            AnimatedVisibility(visible = !mergeState.isRunning && completedChapter != null) {
                completedChapter?.let { mergedChapter ->
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = EmeraldContainer,
                        border = BorderStroke(1.dp, EmeraldSuccess.copy(alpha = 0.55f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("color_merge_completed_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = EmeraldSuccess,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.color_merge_complete_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = EmeraldSuccess
                                    )
                                    Text(
                                        text = mergeState.statusMessage,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }

                            HorizontalDivider(color = GlassBorderSubtle)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Button(
                                    onClick = {
                                        onDismiss()
                                        onOpenMergedInReader(mergedChapter)
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.primary,
                                        contentColor = MaterialTheme.colorScheme.onPrimary
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(46.dp)
                                        .testTag("color_merge_open_reader_button")
                                ) {
                                    Text(
                                        text = stringResource(R.string.color_merge_open_reader),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold
                                    )
                                }

                                OutlinedButton(
                                    onClick = {
                                        onDismiss()
                                        onOpenMergedInYomi(mergedChapter)
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, AuroraSky.copy(alpha = 0.7f)),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AuroraSky),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(46.dp)
                                        .testTag("color_merge_open_yomi_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.MenuBook,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.komavault_read_button),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Primary Start Button
            if (!mergeState.isRunning) {
                Button(
                    onClick = {
                        if (selectedEnChapter != null && selectedColoredChapter != null && !sameChapterSelected) {
                            onStartMerge(selectedEnChapter, selectedColoredChapter, pageOffset, useAiSmartMatch)
                        }
                    },
                    enabled = selectedEnChapter != null && selectedColoredChapter != null && !sameChapterSelected,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("color_merge_start_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Palette,
                        contentDescription = null,
                        modifier = Modifier.size(19.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.color_merge_start_cta),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChapterPickerSection(
    label: String,
    placeholder: String,
    chapters: List<MangaChapter>,
    selectedChapter: MangaChapter?,
    enabled: Boolean,
    dropdownTestTag: String,
    importTestTag: String,
    onSelectChapter: (MangaChapter) -> Unit,
    onImportClick: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            OutlinedButton(
                onClick = onImportClick,
                enabled = enabled,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)),
                modifier = Modifier
                    .height(34.dp)
                    .testTag(importTestTag)
            ) {
                Icon(
                    imageVector = Icons.Default.FolderOpen,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = stringResource(R.string.color_merge_import_inline),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        ExposedDropdownMenuBox(
            expanded = expanded && enabled,
            onExpandedChange = { if (enabled) expanded = !expanded }
        ) {
            OutlinedTextField(
                value = selectedChapter?.let { "${it.title} (${it.totalPages}p)" } ?: "",
                onValueChange = {},
                readOnly = true,
                enabled = enabled,
                placeholder = {
                    Text(
                        text = if (chapters.isEmpty()) {
                            stringResource(R.string.color_merge_no_chapters_placeholder)
                        } else {
                            placeholder
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = GlassBorderBright,
                    focusedContainerColor = GlassSurface,
                    unfocusedContainerColor = GlassSurface
                ),
                modifier = Modifier
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth()
                    .testTag(dropdownTestTag)
            )

            ExposedDropdownMenu(
                expanded = expanded && enabled,
                onDismissRequest = { expanded = false },
                containerColor = GlassSurfaceElevated
            ) {
                if (chapters.isEmpty()) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(R.string.color_merge_empty_dropdown_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        onClick = {
                            expanded = false
                            onImportClick()
                        }
                    )
                } else {
                    chapters.forEach { chapter ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        text = chapter.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${chapter.totalPages} pages • ${chapter.sourceType.badgeLabel}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            },
                            onClick = {
                                onSelectChapter(chapter)
                                expanded = false
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AlignmentThumbnailCard(
    label: String,
    imageFile: File?,
    emptyHint: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.72f)
                .clip(RoundedCornerShape(12.dp))
                .background(AbyssalBackground)
                .border(
                    1.dp,
                    if (imageFile != null) GlassBorderBright else GlassBorderSoft,
                    RoundedCornerShape(12.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            if (imageFile != null && imageFile.exists()) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(imageFile)
                        .crossfade(true)
                        .build(),
                    contentDescription = label,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Text(
                    text = emptyHint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
