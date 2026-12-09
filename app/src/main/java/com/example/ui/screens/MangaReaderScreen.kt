package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.example.R
import com.example.data.MangaChapter
import com.example.data.MangaPageItem
import com.example.ui.theme.AbyssalBackground
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.AuroraSky
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.GlassBorderBright
import com.example.ui.theme.GlassNavSurface
import com.example.ui.theme.GlassSurfaceElevated
import com.example.ui.theme.GlassSurfaceHighest
import com.example.ui.theme.glassBorderBrush
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun MangaReaderScreen(
    chapter: MangaChapter,
    pages: List<MangaPageItem>,
    revision: Long,
    retranslatingPageIndex: Int?,
    isExporting: Boolean,
    onBack: () -> Unit,
    onRetranslatePage: (pageIndex: Int) -> Unit,
    onOpenExportOptions: () -> Unit,
    onOpenInKomaVault: () -> Unit,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    var showOverlayBars by remember { mutableStateOf(true) }
    var globalShowOriginal by remember { mutableStateOf(false) }
    var holdingOriginalPage by remember { mutableStateOf<Int?>(null) }

    val currentPageIndex by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        }
    }

    val currentPageItem = pages.getOrNull(currentPageIndex)
    val isRetranslatingCurrent = retranslatingPageIndex == currentPageIndex
    val isAnyPageRetranslating = retranslatingPageIndex != null

    BackHandler(onBack = onBack)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AbyssalBackground)
            .testTag("manga_reader_screen")
    ) {
        if (pages.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.reader_no_pages),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("reader_pages_list"),
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                items(
                    items = pages,
                    key = { it.pageIndex }
                ) { page ->
                    val showingOriginal = globalShowOriginal ||
                        holdingOriginalPage == page.pageIndex ||
                        !page.isTranslated

                    ReaderPageRow(
                        page = page,
                        showingOriginal = showingOriginal,
                        revision = revision,
                        isRetranslating = retranslatingPageIndex == page.pageIndex,
                        onTap = { showOverlayBars = !showOverlayBars },
                        onHoldStart = { holdingOriginalPage = page.pageIndex },
                        onHoldEnd = {
                            if (holdingOriginalPage == page.pageIndex) {
                                holdingOriginalPage = null
                            }
                        }
                    )
                }
            }
        }

        val isComparingOriginal = holdingOriginalPage != null || globalShowOriginal
        AnimatedVisibility(
            visible = isComparingOriginal,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(top = if (showOverlayBars) 80.dp else 14.dp)
        ) {
            Surface(
                color = GlassSurfaceHighest,
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(1.dp, AmberWarning.copy(alpha = 0.72f))
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(AmberWarning, CircleShape)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (holdingOriginalPage != null) {
                            stringResource(R.string.reader_comparing_original)
                        } else {
                            stringResource(R.string.reader_viewing_original)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = AmberWarning
                    )
                }
            }
        }

        // Translucent Floating Top Glass Bar
        AnimatedVisibility(
            visible = showOverlayBars,
            enter = slideInVertically { -it } + fadeIn(),
            exit = slideOutVertically { -it } + fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Surface(
                color = GlassNavSurface,
                shape = RoundedCornerShape(22.dp),
                border = BorderStroke(1.dp, glassBorderBrush()),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("reader_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_reader_back),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp)
                    ) {
                        Text(
                            text = chapter.title,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(R.string.reader_hold_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Surface(
                        onClick = { globalShowOriginal = !globalShowOriginal },
                        shape = RoundedCornerShape(12.dp),
                        color = if (globalShowOriginal) {
                            AmberWarning.copy(alpha = 0.22f)
                        } else {
                            GlassSurfaceElevated
                        },
                        border = BorderStroke(
                            1.dp,
                            if (globalShowOriginal) AmberWarning else GlassBorderBright
                        ),
                        modifier = Modifier.testTag("reader_toggle_original_button")
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = if (globalShowOriginal) {
                                    Icons.Default.VisibilityOff
                                } else {
                                    Icons.Default.Visibility
                                },
                                contentDescription = stringResource(R.string.cd_reader_toggle_original),
                                tint = if (globalShowOriginal) AmberWarning else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = if (globalShowOriginal) {
                                    stringResource(R.string.reader_mode_original)
                                } else {
                                    stringResource(R.string.reader_mode_english)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (globalShowOriginal) AmberWarning else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(2.dp))

                    IconButton(
                        onClick = onOpenInKomaVault,
                        enabled = pages.isNotEmpty(),
                        modifier = Modifier.testTag("reader_open_komavault_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.MenuBook,
                            contentDescription = stringResource(R.string.cd_open_in_komavault),
                            tint = AuroraSky
                        )
                    }

                    IconButton(
                        onClick = onOpenExportOptions,
                        enabled = !isExporting && pages.isNotEmpty(),
                        modifier = Modifier.testTag("reader_export_cbz_button")
                    ) {
                        if (isExporting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.FileDownload,
                                contentDescription = stringResource(R.string.reader_export_cbz),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }

        // Translucent Floating Bottom Glass Dock
        AnimatedVisibility(
            visible = showOverlayBars && pages.isNotEmpty(),
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Surface(
                color = GlassNavSurface,
                shape = RoundedCornerShape(24.dp),
                border = BorderStroke(1.dp, glassBorderBrush()),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    if (pages.size > 1) {
                        Slider(
                            value = currentPageIndex.toFloat(),
                            onValueChange = { target ->
                                scope.launch {
                                    listState.scrollToItem(target.roundToInt().coerceIn(0, pages.lastIndex))
                                }
                            },
                            valueRange = 0f..(pages.lastIndex.toFloat()),
                            colors = SliderDefaults.colors(
                                thumbColor = MaterialTheme.colorScheme.primary,
                                activeTrackColor = MaterialTheme.colorScheme.primary,
                                inactiveTrackColor = GlassSurfaceElevated
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(28.dp)
                                .testTag("reader_page_slider")
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(
                                    R.string.reader_page_counter,
                                    currentPageIndex + 1,
                                    pages.size
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            val pageTranslated = currentPageItem?.isTranslated == true
                            Surface(
                                color = if (pageTranslated) {
                                    EmeraldSuccess.copy(alpha = 0.20f)
                                } else {
                                    GlassSurfaceElevated
                                },
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = if (pageTranslated) {
                                        stringResource(R.string.reader_badge_translated)
                                    } else {
                                        stringResource(R.string.reader_badge_original)
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (pageTranslated) EmeraldSuccess else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                )
                            }
                        }

                        Button(
                            onClick = { onRetranslatePage(currentPageIndex) },
                            enabled = !isAnyPageRetranslating,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier.testTag("reader_retranslate_page_button")
                        ) {
                            if (isRetranslatingCurrent) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (isRetranslatingCurrent) {
                                    stringResource(R.string.reader_retranslating)
                                } else {
                                    stringResource(R.string.reader_retranslate_page)
                                },
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderPageRow(
    page: MangaPageItem,
    showingOriginal: Boolean,
    revision: Long,
    isRetranslating: Boolean,
    onTap: () -> Unit,
    onHoldStart: () -> Unit,
    onHoldEnd: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val targetFile = if (showingOriginal) page.originalFile else page.translatedFile
    val cacheKey = "${targetFile.absolutePath}_${targetFile.lastModified()}_$revision"

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(page.pageIndex) {
                detectTapGestures(
                    onTap = { onTap() },
                    onPress = {
                        val holdTimer = scope.launch {
                            delay(160L)
                            onHoldStart()
                        }
                        try {
                            tryAwaitRelease()
                        } finally {
                            holdTimer.cancel()
                            onHoldEnd()
                        }
                    }
                )
            }
            .testTag("reader_page_${page.pageIndex}")
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context)
                .data(targetFile)
                .memoryCacheKey(cacheKey)
                .diskCachePolicy(CachePolicy.DISABLED)
                .crossfade(false)
                .build(),
            contentDescription = stringResource(R.string.reader_page_cd, page.pageIndex + 1),
            contentScale = ContentScale.FillWidth,
            modifier = Modifier.fillMaxWidth()
        )

        if (isRetranslating) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    color = GlassSurfaceHighest,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, glassBorderBrush())
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = stringResource(R.string.reader_retranslating_page_n, page.pageIndex + 1),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}
