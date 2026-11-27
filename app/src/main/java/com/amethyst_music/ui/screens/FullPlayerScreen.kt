package com.amethyst_music.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import coil.compose.AsyncImage
import com.amethyst_music.AppViewModel
import com.amethyst_music.R
import com.amethyst_music.data.Track
import com.amethyst_music.ui.components.ArtistNameText
import com.amethyst_music.ui.components.TrackRow
import com.amethyst_music.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FullPlayerScreen(
    track: Track,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    loopMode: Int,
    shuffle: Boolean,
    playbackSpeed: Float,
    coverUrl: String?,
    lyrics: String?,
    parsedLyrics: List<AppViewModel.LyricLine>,
    isLoadingLyrics: Boolean,
    showLyrics: Boolean,
    queue: List<Track>,
    downloadedIds: Set<Int>,
    downloadingIds: Set<Int>,
    onClose: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeek: (Long) -> Unit,
    onToggleLoop: () -> Unit,
    onToggleShuffle: () -> Unit,
    onSpeedChange: (Float) -> Unit,
    onToggleLyrics: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onPlayTrackAt: (Int) -> Unit,
    onDownload: (Track) -> Unit,
    onAddToPlaylistForTrack: (Track) -> Unit,
    onAddToQueueForTrack: (Track) -> Unit = {},
    onPlayNextForTrack: (Track) -> Unit = {},
    coverUrlProvider: (Track) -> String?,
    onArtistClick: (String) -> Unit = {},
    artistClickEnabled: Boolean = true,
    onAlbumClick: (String) -> Unit = {},
    useDynamicBackground: Boolean = false,
    albumArtColor: Color? = null,
    albumArtAccentColor: Color? = null,
) {
    var sliderPosition by remember { mutableStateOf<Float?>(null) }
    var showQueue by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    var showSpeedMenu by remember { mutableStateOf(false) }

    // Smooth position interpolation
    var smoothedPositionMs by remember(positionMs) { mutableLongStateOf(positionMs) }

    LaunchedEffect(isPlaying, positionMs) {
        if (isPlaying) {
            val startTime = System.currentTimeMillis()
            val startPos = positionMs
            while (true) {
                withFrameMillis {
                    smoothedPositionMs = startPos + (System.currentTimeMillis() - startTime)
                }
            }
        }
    }

    val displayPosition = smoothedPositionMs.coerceIn(0L, durationMs)

    // Derived accent color from song cover art palette (or fallback bright White)
    val accentColor = albumArtAccentColor
        ?: albumArtColor?.let { deriveCoverAccent(it) }
        ?: Color.White
    val onAccentColor = ThemeUtils.readableOn(accentColor)

    // Whether this screen's background should follow the current album art, independent of
    // which base theme is selected — the "full-screen player only" setting works on any theme.
    val showAlbumArtBackground = useDynamicBackground && albumArtColor != null
    val targetPlayerBackground = if (showAlbumArtBackground) albumArtColor!! else MaterialTheme.colorScheme.background
    val isSolidMode = targetPlayerBackground == Color.Black || targetPlayerBackground == Color.White
    val onSurface = MaterialTheme.colorScheme.onSurface

    // Animate the color itself so switching tracks (or the album palette finishing extraction)
    // cross-fades instead of snapping abruptly.
    val animatedPlayerBackground by animateColorAsState(
        targetValue = targetPlayerBackground,
        animationSpec = tween(durationMillis = 700),
        label = "playerBackground",
    )
    val targetGradientTop = if (showAlbumArtBackground) ThemeUtils.deriveGradientTop(albumArtColor!!) else AmethystGradientStart
    val animatedGradientTop by animateColorAsState(
        targetValue = targetGradientTop,
        animationSpec = tween(durationMillis = 700),
        label = "playerGradientTop",
    )

    val backgroundModifier = if (isSolidMode) {
        Modifier.background(animatedPlayerBackground)
    } else {
        Modifier.background(
            Brush.verticalGradient(
                colors = listOf(animatedGradientTop, animatedPlayerBackground),
            )
        )
    }

    // Interaction source to disable ripple on the background click consumer
    val interactionSource = remember { MutableInteractionSource() }

    BackHandler(onBack = { if (showLyrics) onToggleLyrics() else onClose() })

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(backgroundModifier)
            .statusBarsPadding()
            .navigationBarsPadding()
            // Important: This consumes all click events to prevent background interactions
            .clickable(
                interactionSource = interactionSource,
                indication = null
            ) { /* Consume */ }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.Default.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.close_player),
                        tint = onSurface,
                        modifier = Modifier.size(32.dp)
                    )
                }
                Text(
                    text = stringResource(R.string.now_playing),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AndroidView(
                        factory = { context ->
                            MediaRouteButton(context).apply {
                                CastButtonFactory.setUpMediaRouteButton(context, this)
                                // Force the icon to render solid white regardless of connection
                                // state or the app's light/dark theme (the Cast library otherwise
                                // picks a dark icon in light mode).
                                setLayerType(
                                    android.view.View.LAYER_TYPE_SOFTWARE,
                                    android.graphics.Paint().apply {
                                        colorFilter = android.graphics.ColorMatrixColorFilter(
                                            floatArrayOf(
                                                0f, 0f, 0f, 0f, 255f,
                                                0f, 0f, 0f, 0f, 255f,
                                                0f, 0f, 0f, 0f, 255f,
                                                0f, 0f, 0f, 1f, 0f
                                            )
                                        )
                                    }
                                )
                            }
                        },
                        modifier = Modifier.padding(end = 8.dp).size(32.dp)
                    )
                    IconButton(onClick = onToggleLyrics) {
                        Icon(
                            Icons.Default.Lyrics,
                            contentDescription = stringResource(R.string.lyrics),
                            tint = if (showLyrics) accentColor else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Box {
                        IconButton(onClick = { showMoreMenu = true }) {
                            Icon(
                                Icons.Default.MoreVert,
                                contentDescription = stringResource(R.string.more_options),
                                tint = onSurface
                            )
                        }
                        DropdownMenu(
                            expanded = showMoreMenu,
                            onDismissRequest = { showMoreMenu = false },
                            modifier = Modifier.background(MaterialTheme.colorScheme.surface)
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.playback_speed)) },
                                trailingIcon = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = formatSpeed(playbackSpeed),
                                            color = if (playbackSpeed != 1f) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                                            fontSize = 14.sp,
                                        )
                                        Icon(
                                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                            contentDescription = null,
                                            tint = onSurface
                                        )
                                    }
                                },
                                onClick = {
                                    showMoreMenu = false
                                    showSpeedMenu = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.add_to_playlist)) },
                                leadingIcon = {
                                    Icon(
                                        Icons.AutoMirrored.Filled.PlaylistAdd,
                                        contentDescription = null,
                                        tint = onSurface
                                    )
                                },
                                onClick = {
                                    showMoreMenu = false
                                    onAddToPlaylist()
                                }
                            )
                        }
                        DropdownMenu(
                            expanded = showSpeedMenu,
                            onDismissRequest = { showSpeedMenu = false },
                            modifier = Modifier.background(MaterialTheme.colorScheme.surface)
                        ) {
                            Text(
                                text = stringResource(R.string.playback_speed),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                            )
                            PLAYBACK_SPEEDS.forEach { speedOption ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = formatSpeed(speedOption),
                                            color = if (speedOption == playbackSpeed) accentColor else onSurface
                                        )
                                    },
                                    onClick = {
                                        onSpeedChange(speedOption)
                                        showSpeedMenu = false
                                    }
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // Album Art
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(24.dp)),
                elevation = CardDefaults.cardElevation(defaultElevation = 12.dp)
            ) {
                AsyncImage(
                    model = coverUrl,
                    contentDescription = track.title,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }

            Spacer(modifier = Modifier.weight(0.2f))

            // Track Info
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.Start
            ) {
                Text(
                    text = track.title,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Black,
                    color = onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                ArtistNameText(
                    artist = track.artist,
                    onArtistClick = onArtistClick,
                    fontSize = 16.sp,
                    color = accentColor,
                    fontWeight = FontWeight.Medium,
                    suffix = track.album?.let { " • $it" },
                    onSuffixClick = track.album?.let { album -> { onAlbumClick(album) } },
                    enabled = artistClickEnabled,
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Progress Slider
            val progress = if (durationMs > 0) {
                sliderPosition ?: (displayPosition.toFloat() / durationMs)
            } else 0f

            Slider(
                value = progress.coerceIn(0f, 1f),
                onValueChange = { v ->
                    sliderPosition = v
                    if (durationMs > 0) onSeek((v * durationMs).toLong())
                },
                onValueChangeFinished = {
                    sliderPosition = null
                },
                modifier = Modifier.fillMaxWidth(),
                colors = SliderDefaults.colors(
                    thumbColor = onSurface,
                    activeTrackColor = onSurface,
                    inactiveTrackColor = onSurface.copy(alpha = 0.2f),
                )
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val currentTime = if (sliderPosition != null && durationMs > 0) {
                    (sliderPosition!! * durationMs).toLong()
                } else {
                    displayPosition
                }
                Text(
                    text = formatTime(currentTime),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp
                )
                Text(
                    text = formatTime(durationMs),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Main Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onToggleShuffle) {
                    Icon(
                        Icons.Default.Shuffle,
                        contentDescription = stringResource(R.string.shuffle),
                        tint = if (shuffle) accentColor else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                        modifier = Modifier.size(24.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    IconButton(onClick = onPrevious) {
                        Icon(
                            Icons.Default.SkipPrevious,
                            contentDescription = stringResource(R.string.previous),
                            tint = onSurface,
                            modifier = Modifier.size(40.dp)
                        )
                    }

                    Surface(
                        modifier = Modifier
                            .size(72.dp)
                            .clickable { onPlayPause() },
                        shape = CircleShape,
                        color = onSurface,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            AnimatedContent(
                                targetState = isPlaying,
                                transitionSpec = {
                                    (scaleIn(animationSpec = tween(150)) + fadeIn(animationSpec = tween(150)))
                                        .togetherWith(scaleOut(animationSpec = tween(150)) + fadeOut(animationSpec = tween(150)))
                                },
                                label = "playPauseIcon",
                            ) { playing ->
                                Icon(
                                    imageVector = if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = if (playing) stringResource(R.string.pause) else stringResource(R.string.play),
                                    tint = MaterialTheme.colorScheme.background,
                                    modifier = Modifier.size(36.dp)
                                )
                            }
                        }
                    }

                    IconButton(onClick = onNext) {
                        Icon(
                            imageVector = Icons.Default.SkipNext,
                            contentDescription = stringResource(R.string.next),
                            tint = onSurface,
                            modifier = Modifier.size(40.dp)
                        )
                    }
                }

                IconButton(onClick = onToggleLoop) {
                    Icon(
                        imageVector = if (loopMode == 2) Icons.Default.RepeatOne else Icons.Default.Repeat,
                        contentDescription = stringResource(R.string.loop),
                        tint = if (loopMode > 0) accentColor else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // Bottom Handle for Queue
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp)
                    .clickable { showQueue = true },
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Default.KeyboardArrowUp,
                        contentDescription = null,
                        tint = onSurface.copy(alpha = 0.5f)
                    )
                    Text(
                        text = stringResource(R.string.up_next),
                        color = onSurface.copy(alpha = 0.5f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // Lazy-loaded LrcGuiOverlay: rendered in composition only when showLyrics is true
        if (showLyrics) {
            LrcGuiOverlay(
                track = track,
                isPlaying = isPlaying,
                displayPosition = displayPosition,
                durationMs = durationMs,
                loopMode = loopMode,
                shuffle = shuffle,
                coverUrl = coverUrl,
                lyrics = lyrics,
                parsedLyrics = parsedLyrics,
                isLoadingLyrics = isLoadingLyrics,
                accentColor = accentColor,
                onAccentColor = onAccentColor,
                onClose = onToggleLyrics,
                onPlayPause = onPlayPause,
                onNext = onNext,
                onPrevious = onPrevious,
                onSeek = onSeek,
                onToggleLoop = onToggleLoop,
                onToggleShuffle = onToggleShuffle,
            )
        }
    }

    if (showQueue) {
        val currentIdx = queue.indexOfFirst { it.id == track.id }

        ModalBottomSheet(
            onDismissRequest = { showQueue = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.background,
        ) {
            Column(modifier = Modifier.fillMaxHeight(0.9f)) {
                Text(
                    text = stringResource(R.string.queue),
                    modifier = Modifier.padding(16.dp),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = onSurface
                )
                val queueListState = rememberLazyListState()
                LaunchedEffect(currentIdx) {
                    if (currentIdx >= 0) queueListState.animateScrollToItem(currentIdx)
                }
                // Swallow scroll deltas the list can't consume at its bounds so a fast fling
                // that hits the top/end doesn't bleed into the ModalBottomSheet's own drag
                // handling, which otherwise nudges the sheet and causes a tiny visual jitter.
                val queueNestedScrollConnection = remember {
                    object : NestedScrollConnection {
                        override fun onPostScroll(
                            consumed: Offset,
                            available: Offset,
                            source: NestedScrollSource
                        ): Offset = available
                    }
                }
                LazyColumn(
                    state = queueListState,
                    modifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(queueNestedScrollConnection),
                    contentPadding = PaddingValues(bottom = 32.dp, start = 16.dp, end = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (queue.isEmpty()) {
                        item {
                            Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.no_tracks_found), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }

                    itemsIndexed(queue, key = { _, qTrack -> qTrack.id }) { index, qTrack ->
                        val isCurrent = qTrack.id == track.id
                        TrackRow(
                            track = qTrack,
                            isCurrent = isCurrent,
                            isPlaying = isCurrent && isPlaying,
                            cover = coverUrlProvider(qTrack),
                            isDownloaded = downloadedIds.contains(qTrack.id),
                            isDownloading = downloadingIds.contains(qTrack.id),
                            downloadProgress = null,
                            showDownloadActions = true,
                            onClick = {
                                onPlayTrackAt(index)
                                showQueue = false
                            },
                            onDownload = { onDownload(qTrack) },
                            onRemoveDownload = { },
                            onAddToPlaylist = { onAddToPlaylistForTrack(qTrack) },
                            onAddToQueue = { onAddToQueueForTrack(qTrack) },
                            onPlayNext = { onPlayNextForTrack(qTrack) },
                            onArtistClick = onArtistClick,
                            artistClickEnabled = artistClickEnabled,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LrcGuiOverlay(
    track: Track,
    isPlaying: Boolean,
    displayPosition: Long,
    durationMs: Long,
    loopMode: Int,
    shuffle: Boolean,
    coverUrl: String?,
    lyrics: String?,
    parsedLyrics: List<AppViewModel.LyricLine>,
    isLoadingLyrics: Boolean,
    accentColor: Color,
    onAccentColor: Color,
    onClose: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeek: (Long) -> Unit,
    onToggleLoop: () -> Unit,
    onToggleShuffle: () -> Unit,
) {
    var showControls by remember { mutableStateOf(true) }
    var sliderPosition by remember { mutableStateOf<Float?>(null) }
    val onSurface = Color.White

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { showControls = !showControls }
    ) {
        // Blurred Album Cover Background
        if (coverUrl != null) {
            AsyncImage(
                model = coverUrl,
                contentDescription = null,
                modifier = Modifier
                    .fillMaxSize()
                    .blur(50.dp),
                contentScale = ContentScale.Crop
            )
        }

        // Dark Overlay for Contrast & Legibility
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Black.copy(alpha = 0.65f),
                            Color.Black.copy(alpha = 0.45f),
                            Color.Black.copy(alpha = 0.85f)
                        )
                    )
                )
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // Top Bar
            AnimatedVisibility(
                visible = showControls,
                enter = fadeIn() + slideInVertically(),
                exit = fadeOut() + slideOutVertically()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onClose) {
                        Icon(
                            Icons.Default.FullscreenExit,
                            contentDescription = stringResource(R.string.exit_fullscreen),
                            tint = onSurface,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                    ) {
                        Text(
                            text = track.title,
                            color = onSurface,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = track.artist,
                            color = onSurface.copy(alpha = 0.7f),
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = accentColor.copy(alpha = 0.85f),
                        modifier = Modifier.padding(end = 4.dp)
                    ) {
                        Text(
                            text = "LRC",
                            color = onAccentColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            // Synced Lyrics Content
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                if (isLoadingLyrics) {
                    CircularProgressIndicator(color = accentColor)
                } else if (parsedLyrics.isNotEmpty()) {
                    val listState = rememberLazyListState()
                    val currentIndex = parsedLyrics.indexOfLast { it.timeMs <= displayPosition }.coerceAtLeast(0)

                    LaunchedEffect(currentIndex) {
                        listState.animateScrollToItem(
                            index = currentIndex,
                            scrollOffset = -150
                        )
                    }

                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(vertical = 140.dp, horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        itemsIndexed(parsedLyrics) { index, line ->
                            val isCurrent = index == currentIndex
                            val textColor = if (isCurrent) accentColor else onSurface
                            val alpha = if (isCurrent) 1f else 0.45f
                            val fontSize = if (isCurrent) 24.sp else 18.sp
                            val fontWeight = if (isCurrent) FontWeight.ExtraBold else FontWeight.Normal

                            Text(
                                text = line.text,
                                color = textColor,
                                fontSize = fontSize,
                                fontWeight = fontWeight,
                                textAlign = TextAlign.Center,
                                lineHeight = (fontSize.value * 1.4).sp,
                                modifier = Modifier
                                    .padding(vertical = 10.dp)
                                    .alpha(alpha)
                                    .clickable { onSeek(line.timeMs) }
                            )
                        }
                    }
                } else {
                    val scrollState = rememberScrollState()
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp)
                            .verticalScroll(scrollState),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = lyrics ?: stringResource(R.string.no_lyrics),
                            color = onSurface,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center,
                            lineHeight = 30.sp
                        )
                    }
                }
            }

            // Bottom Controls Bar
            AnimatedVisibility(
                visible = showControls,
                enter = fadeIn() + slideInVertically(initialOffsetY = { it }),
                exit = fadeOut() + slideOutVertically(targetOffsetY = { it })
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    Color.Black.copy(alpha = 0.75f)
                                )
                            )
                        )
                        .padding(horizontal = 24.dp, vertical = 16.dp)
                ) {
                    val progress = if (durationMs > 0) {
                        sliderPosition ?: (displayPosition.toFloat() / durationMs)
                    } else 0f

                    Slider(
                        value = progress.coerceIn(0f, 1f),
                        onValueChange = { v ->
                            sliderPosition = v
                            if (durationMs > 0) onSeek((v * durationMs).toLong())
                        },
                        onValueChangeFinished = { sliderPosition = null },
                        modifier = Modifier.fillMaxWidth(),
                        colors = SliderDefaults.colors(
                            thumbColor = onSurface,
                            activeTrackColor = accentColor,
                            inactiveTrackColor = onSurface.copy(alpha = 0.3f)
                        )
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        val currentTime = if (sliderPosition != null && durationMs > 0) {
                            (sliderPosition!! * durationMs).toLong()
                        } else displayPosition
                        Text(formatTime(currentTime), color = onSurface.copy(alpha = 0.7f), fontSize = 12.sp)
                        Text(formatTime(durationMs), color = onSurface.copy(alpha = 0.7f), fontSize = 12.sp)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onToggleShuffle) {
                            Icon(
                                Icons.Default.Shuffle,
                                contentDescription = stringResource(R.string.shuffle),
                                tint = if (shuffle) accentColor else onSurface.copy(alpha = 0.5f),
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        IconButton(onClick = onPrevious) {
                            Icon(Icons.Default.SkipPrevious, contentDescription = stringResource(R.string.previous), tint = onSurface, modifier = Modifier.size(36.dp))
                        }
                        Surface(
                            modifier = Modifier
                                .size(64.dp)
                                .clickable { onPlayPause() },
                            shape = CircleShape,
                            color = accentColor
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = if (isPlaying) stringResource(R.string.pause) else stringResource(R.string.play),
                                    tint = onAccentColor,
                                    modifier = Modifier.size(32.dp)
                                )
                            }
                        }
                        IconButton(onClick = onNext) {
                            Icon(Icons.Default.SkipNext, contentDescription = stringResource(R.string.next), tint = onSurface, modifier = Modifier.size(36.dp))
                        }
                        IconButton(onClick = onToggleLoop) {
                            Icon(
                                imageVector = if (loopMode == 2) Icons.Default.RepeatOne else Icons.Default.Repeat,
                                contentDescription = stringResource(R.string.loop),
                                tint = if (loopMode > 0) accentColor else onSurface.copy(alpha = 0.5f),
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSec = ms / 1000
    val min = totalSec / 60
    val sec = totalSec % 60
    return "$min:${sec.toString().padStart(2, '0')}"
}

val PLAYBACK_SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

fun formatSpeed(speed: Float): String {
    val trimmed = if (speed == speed.toLong().toFloat()) speed.toLong().toString() else speed.toString()
    return "${trimmed}x"
}

private fun deriveCoverAccent(base: Color): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(base.toArgb(), hsl)
    if (hsl[1] < 0.06f) return Color.White
    hsl[1] = (hsl[1] + 0.35f).coerceIn(0.65f, 1.0f)
    hsl[2] = 0.78f
    return Color(ColorUtils.HSLToColor(hsl))
}
