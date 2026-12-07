package com.streambd.iptv.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import coil.compose.AsyncImage
import dagger.hilt.android.EntryPointAccessors
import com.streambd.iptv.data.epg.NowNext
import com.streambd.iptv.data.settings.formatSeekStep
import com.streambd.iptv.player.PlayerManagerEntryPoint
import com.streambd.iptv.player.PlayerUiState
import com.streambd.iptv.ui.theme.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onStart
import kotlin.math.abs

@Composable
fun FullscreenPlayer(
    player: ExoPlayer,
    state: PlayerUiState,
    isFavorite: Boolean,
    isLocked: Boolean,
    kindLabel: String,
    groupName: String,
    nowNext: NowNext? = null,
    showNumber: Boolean = true,
    showFavoriteLock: Boolean = true,
    onExit: () -> Unit,
    onTogglePlay: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleLock: () -> Unit,
    onOpenTracks: () -> Unit,
    onOpenSettings: () -> Unit,
    onStep: ((Int) -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    /** সিরিজে পরের এপিসোড থাকলে non-null; শেষ ২৫ সেকেন্ডে 'Next episode' বাটন দেখায়। */
    onPlayNext: (() -> Unit)? = null,
    nextLabel: String? = null,
    listOpen: Boolean = false,
    onListOpenChange: (Boolean) -> Unit = {},
    listAutoHideMs: Long = 6_000L,
    listContent: (@Composable BoxScope.() -> Unit)? = null,
) {
    val hasList = listContent != null
    val remainingMs = state.duration - state.position
    // স্ক্রিন নিজে পরের এপিসোড না দিলে, সিজন-প্যাক টরেন্টের পরের ফাইল
    val effectiveNext: (() -> Unit)? = onPlayNext
        ?: if (state.torrentHasNext) ({ sourceSwitcher.torrentPlayNext() }) else null
    val nextVisible = effectiveNext != null && state.error == null &&
        state.duration >= 120_000L && remainingMs in 1L..25_000L
    val view = LocalView.current
    val focusManager = LocalFocusManager.current
    val appContext = LocalContext.current.applicationContext
    val sourceSwitcher = remember(appContext) {
        EntryPointAccessors.fromApplication(appContext, PlayerManagerEntryPoint::class.java).playerManager()
    }

    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    val rootFocus = remember { FocusRequester() }
    val controlsFocus = remember { FocusRequester() }
    var controlsVisible by remember { mutableStateOf(false) }
    var interactive by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }

    val listActivity = remember {
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    }

    fun showControls(interactiveMode: Boolean = false) {
        controlsVisible = true
        if (interactiveMode) interactive = true
        tick++
    }

    fun hideControls() {
        controlsVisible = false
        interactive = false
    }

    val listOpenNow by rememberUpdatedState(listOpen)
    val hasListNow by rememberUpdatedState(hasList)
    val listChangeNow by rememberUpdatedState(onListOpenChange)

    LaunchedEffect(controlsVisible, tick, state.isPlaying) {
        if (controlsVisible && state.isPlaying) {
            delay(4_000L)
            controlsVisible = false
            interactive = false
        }
    }

    LaunchedEffect(state.current?.id) {
        if (state.current != null) showControls()
    }
    LaunchedEffect(state.error) {
        if (state.error != null) showControls()
    }

    LaunchedEffect(listOpen) {
        hideControls()
    }

    LaunchedEffect(listOpen, state.current?.id, state.error) {
        if (listOpen && hasList && state.current != null && state.error == null) {
            listActivity.onStart { emit(Unit) }.collectLatest {
                delay(listAutoHideMs)
                onListOpenChange(false)
            }
        }
    }

    LaunchedEffect(controlsVisible, interactive, listOpen) {
        if (listOpen) return@LaunchedEffect
        val target = if (controlsVisible && interactive) controlsFocus else rootFocus
        runCatching { target.requestFocus() }
    }

    BackHandler(enabled = true) {
        if (listOpen && hasList && state.current != null) onListOpenChange(false) else onExit()
    }

    fun stepOrSeek(delta: Int) {
        val step = onStep
        if (step != null) {
            step(delta)
        } else {
            val duration = player.duration
            val target = player.currentPosition + delta * 10_000L
            player.seekTo(if (duration > 0) target.coerceIn(0L, duration) else target.coerceAtLeast(0L))
            showControls()
        }
    }

    val playerNow by rememberUpdatedState(player)
    val stepNow by rememberUpdatedState(state.seekStepMs)

    var subtitleCount by remember { mutableIntStateOf(0) }
    var subtitleOn by remember { mutableStateOf(false) }
    DisposableEffect(player) {
        fun refresh() {
            val groups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }
            subtitleCount = groups.size
            subtitleOn = groups.any { it.isSelected }
        }
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) = refresh()
            override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) = refresh()
        }
        player.addListener(listener)
        refresh()
        onDispose { player.removeListener(listener) }
    }

    var showInfo by remember { mutableStateOf(false) }

    fun cycleSubtitle() {
        val p = playerNow
        val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }
        if (groups.isEmpty()) return
        val selected = groups.indexOfFirst { it.isSelected }
        val b = p.trackSelectionParameters.buildUpon()
        if (selected == groups.lastIndex) {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).clearOverridesOfType(C.TRACK_TYPE_TEXT)
        } else {
            val next = groups[selected + 1]
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(next.mediaTrackGroup, 0))
        }
        p.trackSelectionParameters = b.build()
        showControls()
    }

    fun seekBy(deltaMs: Long) {
        val p = playerNow
        val duration = p.duration
        if (duration <= 0L || !p.isCurrentMediaItemSeekable) return
        p.seekTo((p.currentPosition + deltaMs).coerceIn(0L, duration))
        showControls()
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = if (onStep == null) { offset ->
                        if (!listOpenNow) seekBy(if (offset.x > size.width / 2f) stepNow else -stepNow)
                    } else null,
                    onTap = {
                        when {
                            hasListNow -> listChangeNow(!listOpenNow)
                            controlsVisible -> hideControls()
                            else -> showControls()
                        }
                    },
                )
            }
            .pointerInput(Unit) {
                val threshold = 48.dp.toPx()
                var total = 0f
                detectVerticalDragGestures(
                    onDragStart = { total = 0f },
                    onDragCancel = { total = 0f },
                    onDragEnd = {
                        if (!listOpenNow) {
                            if (total < -threshold) showControls()
                            else if (total > threshold) hideControls()
                        }
                    },
                    onVerticalDrag = { _, dy -> total += dy },
                )
            }
            .focusRequester(rootFocus)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                if (controlsVisible) tick++

                if (listOpen) listActivity.tryEmit(Unit)

                if (event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_INFO) {
                    showInfo = !showInfo
                    return@onPreviewKeyEvent true
                }

                when (event.key) {
                    Key.MediaPlayPause -> { onTogglePlay(); return@onPreviewKeyEvent true }
                    Key.MediaPlay -> { if (!state.isPlaying) onTogglePlay(); return@onPreviewKeyEvent true }
                    Key.MediaPause -> { if (state.isPlaying) onTogglePlay(); return@onPreviewKeyEvent true }
                    Key.ChannelUp -> { stepOrSeek(1); return@onPreviewKeyEvent true }
                    Key.ChannelDown -> { stepOrSeek(-1); return@onPreviewKeyEvent true }
                    Key.MediaFastForward, Key.MediaSkipForward ->
                        if (onStep == null) { seekBy(state.seekStepMs); return@onPreviewKeyEvent true }
                    Key.MediaRewind, Key.MediaSkipBackward ->
                        if (onStep == null) { seekBy(-state.seekStepMs); return@onPreviewKeyEvent true }
                    else -> Unit
                }

                if (listOpen) return@onPreviewKeyEvent false

                val repeat = event.nativeKeyEvent.repeatCount > 0
                val inControls = controlsVisible && interactive
                when (event.key) {
                    Key.DirectionUp -> {
                        if (inControls) focusManager.moveFocus(FocusDirection.Up) else showControls(true)
                        true
                    }
                    Key.DirectionDown -> {
                        if (inControls && !focusManager.moveFocus(FocusDirection.Down)) hideControls()
                        true
                    }
                    Key.DirectionLeft, Key.DirectionRight -> {
                        if (inControls) {
                            false
                        } else {
                            if (onStep == null) {
                                val count = event.nativeKeyEvent.repeatCount
                                val base = state.seekStepMs
                                val stepMs = when {
                                    count > 20 -> base * 6
                                    count > 8 -> base * 3
                                    else -> base
                                }.coerceAtMost(600_000L)
                                seekBy(if (event.key == Key.DirectionRight) stepMs else -stepMs)
                            } else if (!repeat) {
                                stepOrSeek(if (event.key == Key.DirectionRight) 1 else -1)
                            }
                            true
                        }
                    }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (inControls) {
                            false
                        } else {
                            if (!repeat) {
                                when {
                                    nextVisible && !listOpen -> effectiveNext?.invoke()
                                    state.error != null -> (onRetry ?: onTogglePlay)()
                                    hasList -> onListOpenChange(true)
                                    else -> onTogglePlay()
                                }
                            }
                            true
                        }
                    }
                    else -> false
                }
            },
    ) {
        PlayerSurface(
            player = player,
            aspectMode = state.aspectMode,
            modifier = Modifier.fillMaxSize(),
        )

        if (state.isBuffering && state.error == null) {
            CircularProgressIndicator(color = Accent, modifier = Modifier.align(Alignment.Center))
        }

        state.error?.let { message ->
            ErrorOverlay(
                message = message,
                onRetry = onRetry,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        if (showInfo || state.error != null) {
            StreamInfoOverlay(
                player = player,
                state = state,
                modifier = Modifier.align(Alignment.TopStart),
            )
        }

        state.sourceNotice?.let { message ->
            Text(
                message,
                color = Color.White,
                fontSize = 13.sp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .displayCutoutPadding()
                    .padding(top = 24.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.7f))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }

        if (nextVisible && !listOpen) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .displayCutoutPadding()
                    .padding(end = 24.dp, bottom = 96.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Accent.copy(alpha = 0.92f))
                    .clickable { effectiveNext?.invoke() }
                    .widthIn(min = 180.dp)
                    .padding(horizontal = 14.dp, vertical = 9.dp),
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    "Next Episode • ${remainingMs / 1000 + 1}s",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
        }

        state.torrentChoices?.let { choices ->
            TorrentFileDialog(
                choices = choices,
                onPick = { sourceSwitcher.chooseTorrentFile(it) },
                onCancel = { sourceSwitcher.chooseTorrentFile(null); onExit() },
            )
        }

        val ch = state.current
        AnimatedVisibility(
            visible = controlsVisible && !listOpen && ch != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            if (ch != null) {
                ControlsPanel(
                    state = state,
                    channelName = if (showNumber) "%02d  ${ch.name}".format(ch.number) else ch.name,
                    logoUrl = ch.logoUrl,
                    groupName = groupName,
                    kindLabel = kindLabel,
                    nowNext = nowNext,
                    isFavorite = isFavorite,
                    isLocked = isLocked,
                    showFavoriteLock = showFavoriteLock,
                    playFocus = controlsFocus,
                    onSeek = { ms -> player.seekTo(ms); tick++ },
                    onSeekBy = { seekBy(it * state.seekStepMs) },
                    onTogglePlay = { tick++; onTogglePlay() },
                    onToggleFavorite = { tick++; onToggleFavorite() },
                    onToggleLock = { tick++; onToggleLock() },
                    onOpenTracks = { tick++; onOpenTracks() },
                    onOpenAspect = { tick++; onOpenSettings() },
                    subtitleCount = subtitleCount,
                    subtitleOn = subtitleOn,
                    onCycleSubtitle = { tick++; cycleSubtitle() },
                    infoOn = showInfo,
                    onToggleInfo = { tick++; showInfo = !showInfo },
                    onCycleSource = { tick++; sourceSwitcher.cycleSource() },
                )
            }
        }

        AnimatedVisibility(
            visible = listOpen && listContent != null,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent(PointerEventPass.Initial)
                                listActivity.tryEmit(Unit)
                            }
                        }
                    },
            ) {
                listContent?.invoke(this)
            }
        }
    }
}

/* ------------------------------ controls ------------------------------ */

@Composable
private fun ControlsPanel(
    state: PlayerUiState,
    channelName: String,
    logoUrl: String?,
    groupName: String,
    kindLabel: String,
    nowNext: NowNext?,
    isFavorite: Boolean,
    isLocked: Boolean,
    showFavoriteLock: Boolean = true,
    playFocus: FocusRequester,
    onSeek: (Long) -> Unit,
    onSeekBy: (Long) -> Unit,
    onTogglePlay: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleLock: () -> Unit,
    onOpenTracks: () -> Unit,
    onOpenAspect: () -> Unit,
    subtitleCount: Int = 0,
    subtitleOn: Boolean = false,
    onCycleSubtitle: () -> Unit = {},
    infoOn: Boolean = false,
    onToggleInfo: () -> Unit = {},
    onCycleSource: () -> Unit = {},
) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.88f))))
            .navigationBarsPadding()
            .displayCutoutPadding()
            .padding(start = 24.dp, end = 24.dp, top = 40.dp, bottom = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            AsyncImage(
                model = logoUrl,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(56.dp).clip(RoundedCornerShape(6.dp)),
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text(channelName, color = TextPrimary, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(groupName, color = TextMuted, fontSize = 12.sp, maxLines = 1)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (kindLabel != "LIVE") InfoChip(kindLabel)
                    aspectLabel(state.videoAspect)?.let { InfoChip(it) }
                    if (state.videoWidth > 0 && state.videoHeight > 0) {
                        InfoChip("${state.videoWidth}x${state.videoHeight}")
                    }
                }
                if (nowNext != null) {
                    Spacer(Modifier.height(6.dp))
                    NowNextStrip(nowNext)
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            ControlButton(
                icon = if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                description = if (state.isPlaying) "Pause" else "Play",
                modifier = Modifier.focusRequester(playFocus),
                onClick = onTogglePlay,
            )

            if (state.duration > 0L) {
                Spacer(Modifier.width(4.dp))
                ControlButton(Icons.Filled.FastRewind, "Rewind") { onSeekBy(-1L) }
                Text(
                    formatSeekStep(state.seekStepMs.toInt()),
                    color = TextMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                ControlButton(Icons.Filled.FastForward, "Fast forward") { onSeekBy(1L) }
                Spacer(Modifier.width(8.dp))

                ThinSeekBar(
                    position = state.position,
                    duration = state.duration,
                    onSeek = onSeek,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    "${formatClock(state.position)} / ${formatClock(state.duration)}",
                    color = TextPrimary,
                    fontSize = 12.sp,
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            if (showFavoriteLock) {
                ControlButton(
                    icon = if (isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    description = "Favorite",
                    tint = if (isFavorite) Accent else TextPrimary,
                    onClick = onToggleFavorite,
                )
                Spacer(Modifier.width(4.dp))
                ControlButton(
                    icon = if (isLocked) Icons.Filled.Lock else Icons.Filled.LockOpen,
                    description = "Lock",
                    tint = if (isLocked) Accent else TextPrimary,
                    onClick = onToggleLock,
                )
                Spacer(Modifier.width(4.dp))
            }
            ControlButton(icon = Icons.Filled.Settings, description = "Tracks", onClick = onOpenTracks)
            if (subtitleCount > 0) {
                Spacer(Modifier.width(4.dp))
                ControlButton(
                    icon = if (subtitleOn) Icons.Filled.ClosedCaption else Icons.Filled.ClosedCaptionOff,
                    description = "Subtitles",
                    tint = if (subtitleOn) Accent else TextPrimary,
                    onClick = onCycleSubtitle,
                )
            }
            Spacer(Modifier.width(4.dp))
            ControlButton(
                icon = Icons.Filled.Info,
                description = "Stream info",
                tint = if (infoOn) Accent else TextPrimary,
                onClick = onToggleInfo,
            )
            if (state.sourceCount > 1) {
                Spacer(Modifier.width(4.dp))
                ControlButton(
                    icon = Icons.Filled.SwapHoriz,
                    description = "Switch source",
                    onClick = onCycleSource,
                )
                Text(
                    "${state.sourceIndex + 1}/${state.sourceCount}",
                    color = TextMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            ControlButton(icon = Icons.Filled.AspectRatio, description = "Aspect ratio", onClick = onOpenAspect)
        }
    }
}

@Composable
private fun ControlButton(
    icon: ImageVector,
    description: String,
    modifier: Modifier = Modifier,
    tint: Color = TextPrimary,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    Icon(
        imageVector = icon,
        contentDescription = description,
        tint = tint,
        modifier = modifier
            .size(40.dp)
            .clip(shape)
            .background(if (focused) Color.White.copy(alpha = 0.18f) else Color.Transparent)
            .border(if (focused) 2.dp else 0.dp, if (focused) Accent else Color.Transparent, shape)
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick)
            .padding(8.dp),
    )
}

@Composable
private fun ThinSeekBar(
    position: Long,
    duration: Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val seek by rememberUpdatedState(onSeek)
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val fraction = dragFraction ?: (position.toFloat() / duration.coerceAtLeast(1L)).coerceIn(0f, 1f)

    Box(
        modifier
            .height(28.dp)
            .pointerInput(duration) {
                detectTapGestures { offset ->
                    seek(((offset.x / size.width).coerceIn(0f, 1f) * duration).toLong())
                }
            }
            .pointerInput(duration) {
                detectHorizontalDragGestures(
                    onDragStart = { offset -> dragFraction = (offset.x / size.width).coerceIn(0f, 1f) },
                    onDragCancel = { dragFraction = null },
                    onDragEnd = {
                        dragFraction?.let { seek((it * duration).toLong()) }
                        dragFraction = null
                    },
                    onHorizontalDrag = { change, _ ->
                        dragFraction = (change.position.x / size.width).coerceIn(0f, 1f)
                    },
                )
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cy = size.height / 2f
            val inset = 6.dp.toPx()
            val width = size.width - inset * 2
            val stroke = 2.dp.toPx()
            val x = inset + width * fraction
            drawLine(Color.White.copy(alpha = 0.35f), Offset(inset, cy), Offset(inset + width, cy), stroke)
            drawLine(Accent, Offset(inset, cy), Offset(x, cy), stroke)
            drawCircle(Color.White, radius = 5.dp.toPx(), center = Offset(x, cy))
        }
    }
}

@Composable
private fun InfoChip(text: String) {
    Text(
        text = text,
        color = TextPrimary,
        fontSize = 10.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Color.White.copy(alpha = 0.18f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun ErrorOverlay(message: String, onRetry: (() -> Unit)?, modifier: Modifier = Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black.copy(alpha = 0.75f))
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, color = TextPrimary, fontSize = 15.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        if (onRetry != null) {
            Text(
                "RETRY",
                color = Color.Black,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Accent)
                    .clickable(onClick = onRetry)
                    .padding(horizontal = 18.dp, vertical = 8.dp),
            )
            Spacer(Modifier.height(6.dp))
            Text("or press OK", color = TextMuted, fontSize = 11.sp)
        } else {
            Text("Press play to try again", color = TextMuted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun NowNextStrip(nowNext: NowNext) {
    val timeFormat = remember {
        java.text.SimpleDateFormat("h:mm", java.util.Locale.getDefault())
    }

    Column(Modifier.widthIn(max = 380.dp)) {
        nowNext.current?.let { program ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("NOW", color = Accent, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(8.dp))
                Text(
                    program.title,
                    color = TextPrimary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                Text(timeFormat.format(java.util.Date(program.start)), color = TextMuted, fontSize = 10.sp)
            }
        }
        if (nowNext.current != null && nowNext.next != null) Spacer(Modifier.height(4.dp))
        nowNext.next?.let { program ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("NEXT", color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(8.dp))
                Text(
                    program.title,
                    color = TextMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                Text(timeFormat.format(java.util.Date(program.start)), color = TextMuted, fontSize = 10.sp)
            }
        }
    }
}

private fun aspectLabel(aspect: Float): String? {
    if (aspect <= 0f) return null
    val known = listOf(
        16f / 9f to "16:9",
        4f / 3f to "4:3",
        21f / 9f to "21:9",
        16f / 10f to "16:10",
        3f / 2f to "3:2",
        1f to "1:1",
    )
    val nearest = known.minByOrNull { abs(it.first - aspect) }
    return if (nearest != null && abs(nearest.first - aspect) < 0.06f) nearest.second
    else "%.2f:1".format(aspect)
}

/* ---------------------------- stream info ----------------------------- */

@Composable
private fun StreamInfoOverlay(player: ExoPlayer, state: PlayerUiState, modifier: Modifier = Modifier) {
    var tickInfo by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000L)
            tickInfo++
        }
    }
    val rows = remember(tickInfo, state.videoDecoder, state.audioDecoder, state.droppedFrames, state.drmInfo, state.sourceIndex, player) {
        buildInfoRows(player, state)
    }
    Column(
        modifier
            .displayCutoutPadding()
            .padding(24.dp)
            .widthIn(max = 620.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black.copy(alpha = 0.78f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text("STREAM INFO", color = Accent, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        for ((label, value) in rows) {
            Row {
                Text(label, color = TextMuted, fontSize = 11.sp, modifier = Modifier.width(96.dp))
                Text(value, color = TextPrimary, fontSize = 11.sp, modifier = Modifier.weight(1f, fill = false))
            }
        }
        // LOG block removed — see approach 1+2. diag() in PlayerManager is
        // now a no-op; if you want to re-enable, uncomment below and restore
        // diag()/diagReset() in PlayerManager.kt:
        //
        // if (state.diagLog.isNotEmpty()) {
        //     Spacer(Modifier.height(6.dp))
        //     Text("LOG", color = Accent, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        //     for (line in state.diagLog) {
        //         Text(line, color = TextMuted, fontSize = 9.sp, lineHeight = 11.sp)
        //     }
        // }
    }
}

private fun f1(x: Float): String = String.format(java.util.Locale.US, "%.1f", x)

private fun buildInfoRows(player: ExoPlayer, state: PlayerUiState): List<Pair<String, String>> {
    val out = ArrayList<Pair<String, String>>()

    val v = player.videoFormat
    out += "Video" to if (v == null) "—" else buildString {
        append(videoName(v.sampleMimeType))
        if (v.width > 0 && v.height > 0) append("  ${v.width}x${v.height}")
        if (v.frameRate > 0f) append("  @ ${f1(v.frameRate)} fps")
        if (v.bitrate > 0) append("  ${f1(v.bitrate / 1_000_000f)} Mbps")
        v.codecs?.let { append("  ($it)") }
    }
    out += "Video decoder" to (state.videoDecoder ?: "—")

    val a = player.audioFormat
    out += "Audio" to if (a == null) "—" else buildString {
        append(audioName(a.sampleMimeType))
        if (a.channelCount > 0) append("  ${channelLabel(a.channelCount)}")
        if (a.sampleRate > 0) append("  ${f1(a.sampleRate / 1000f)} kHz")
        if (a.bitrate > 0) append("  ${a.bitrate / 1000} kbps")
        a.language?.takeIf { it != "und" }?.let { append("  [$it]") }
    }
    out += "Audio decoder" to (
        state.audioDecoder?.let { if (it.contains("ffmpeg", ignoreCase = true)) "$it  (FFmpeg)" else it } ?: "—"
        )

    out += "Dropped frames" to state.droppedFrames.toString()

    val bufferedMs = player.totalBufferedDuration
    out += "Buffered" to when {
        bufferedMs < 0L -> "—"
        bufferedMs > 3_600_000L -> "—"
        else -> "${f1(bufferedMs / 1000f)} s"
    }

    state.drmInfo?.let { out += "DRM" to it }
    if (state.sourceCount > 1) out += "Source" to "${state.sourceIndex + 1} / ${state.sourceCount}"
    return out
}

private fun videoName(mime: String?): String = when (mime) {
    "video/avc" -> "H.264"
    "video/hevc" -> "H.265 (HEVC)"
    "video/av01" -> "AV1"
    "video/x-vnd.on2.vp9" -> "VP9"
    "video/x-vnd.on2.vp8" -> "VP8"
    "video/mpeg2" -> "MPEG-2"
    "video/mp4v-es" -> "MPEG-4"
    null -> "?"
    else -> mime.removePrefix("video/")
}

private fun audioName(mime: String?): String = when (mime) {
    "audio/mp4a-latm" -> "AAC"
    "audio/ac3" -> "AC-3"
    "audio/eac3" -> "E-AC-3"
    "audio/eac3-joc" -> "E-AC-3 (Atmos)"
    "audio/vnd.dts" -> "DTS"
    "audio/vnd.dts.hd" -> "DTS-HD"
    "audio/vnd.dts.hd;profile=lbr" -> "DTS Express"
    "audio/true-hd" -> "TrueHD"
    "audio/mpeg" -> "MP3"
    "audio/mpeg-L2" -> "MP2"
    "audio/opus" -> "Opus"
    "audio/vorbis" -> "Vorbis"
    "audio/flac" -> "FLAC"
    null -> "?"
    else -> mime.removePrefix("audio/")
}

private fun channelLabel(n: Int): String = when (n) {
    1 -> "mono"
    2 -> "stereo"
    6 -> "5.1"
    8 -> "7.1"
    else -> "${n}ch"
}
// PLAYNEXT_PATCH
// TORRENT_SEASON_PATCH
