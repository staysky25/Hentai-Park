package com.hentaipark.hentai_park

import android.content.pm.ActivityInfo
import android.database.ContentObserver
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uniffi.park_ffi.OfflineChapter
import uniffi.park_ffi.VideoLine

internal data class PlayerSnapshot(
    val isPlaying: Boolean = false,
    val playWhenReady: Boolean = false,
    val playbackState: Int = Player.STATE_IDLE,
    val positionMs: Long = 0L,
    val bufferedMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1f,
    val isSeekable: Boolean = false,
    val isLive: Boolean = false,
    val mediaUri: String? = null,
    val videoAspectRatio: Float = 16f / 9f,
)

@Composable
internal fun rememberPlayerSnapshot(player: Player): PlayerSnapshot {
    fun read(): PlayerSnapshot {
        val size = player.videoSize
        val aspect = if (size.width > 0 && size.height > 0) {
            ((size.width * size.pixelWidthHeightRatio) / size.height).coerceIn(0.4f, 3f)
        } else {
            16f / 9f
        }
        return PlayerSnapshot(
            isPlaying = player.isPlaying,
            playWhenReady = player.playWhenReady,
            playbackState = player.playbackState,
            positionMs = player.currentPosition.coerceAtLeast(0L),
            bufferedMs = player.bufferedPosition.coerceAtLeast(0L),
            durationMs = player.duration.coerceAtLeast(0L),
            speed = player.playbackParameters.speed,
            isSeekable = player.isCurrentMediaItemSeekable,
            isLive = player.isCurrentMediaItemLive,
            mediaUri = player.currentMediaItem?.localConfiguration?.uri?.toString(),
            videoAspectRatio = aspect,
        )
    }

    var snapshot by remember(player) { mutableStateOf(read()) }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { snapshot = read() }
            override fun onPlaybackStateChanged(playbackState: Int) { snapshot = read() }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { snapshot = read() }
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) { snapshot = read() }
            override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
                snapshot = read()
            }
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                snapshot = read()
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                snapshot = read()
            }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                snapshot = read()
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    LaunchedEffect(player, snapshot.isPlaying, snapshot.playbackState) {
        while (true) {
            snapshot = read()
            delay(if (snapshot.isPlaying) 250L else 600L)
        }
    }

    return snapshot
}

internal fun formatVideoClock(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) "%d:%02d:%02d".format(hours, minutes, seconds)
    else "%d:%02d".format(minutes, seconds)
}

internal fun formatSignedOffset(deltaMs: Long): String {
    val prefix = if (deltaMs >= 0L) "+" else "-"
    return prefix + formatVideoClock(abs(deltaMs))
}

internal fun formatPlaybackSpeed(speed: Float): String {
    val rounded = (speed * 100f).roundToInt() / 100f
    return when {
        abs(rounded - rounded.toInt()) < 0.01f -> rounded.toInt().toString()
        abs(rounded * 10f - (rounded * 10f).roundToInt()) < 0.05f -> "%.1f".format(rounded)
        else -> "%.2f".format(rounded)
    }
}

@Composable
internal fun DoubleTapSeekOverlay(
    ripple: SeekRippleState?,
    prefs: ReaderPreferences,
    modifier: Modifier = Modifier,
) {
    if (ripple == null) return
    val isForward = ripple.direction == SeekDirection.FORWARD
    var pulseStep by remember(ripple.nonce) { mutableIntStateOf(0) }
    LaunchedEffect(ripple.nonce) {
        for (i in 0..5) {
            pulseStep = i % 3
            delay(140L)
        }
    }
    Box(modifier = modifier.fillMaxSize()) {
        val alignment = if (isForward) Alignment.CenterEnd else Alignment.CenterStart
        Box(
            modifier = Modifier
                .align(alignment)
                .fillMaxWidth(0.46f)
                .fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val centerX = if (isForward) size.width * 1.15f else -size.width * 0.15f
                val centerY = size.height * ripple.tapYFraction.coerceIn(0.25f, 0.75f)
                val radius = maxOf(size.width * 1.25f, size.height * 0.65f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            ParkScrims.strong,
                            ParkScrims.soft,
                            Color.Transparent,
                        ),
                        center = Offset(centerX, centerY),
                        radius = radius,
                    ),
                    radius = radius,
                    center = Offset(centerX, centerY),
                )
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(ParkGap.xs),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy((-4).dp)) {
                    val iconRes = if (isForward) R.drawable.fast_forward_arrow else R.drawable.fast_rewind_arrow
                    for (i in 0..2) {
                        val activeIndex = if (isForward) i else 2 - i
                        val alpha = if (pulseStep == activeIndex) 1f else 0.35f
                        Icon(
                            painter = painterResource(iconRes),
                            contentDescription = null,
                            tint = ParkScrims.onScrim,
                            modifier = Modifier.size(24.dp).alpha(alpha),
                        )
                    }
                }
                val signedSeconds = (if (isForward) "+" else "-") + ripple.accumulatedSeconds
                Text(
                    text = prefs.tr("{seconds} 秒", mapOf("seconds" to signedSeconds)),
                    color = ParkScrims.onScrim,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
internal fun SpeedRampPill(
    ramp: SpeedRampState?,
    prefs: ReaderPreferences,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = ramp != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        val current = ramp ?: return@AnimatedVisibility
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = ParkScrims.strong,
            contentColor = ParkScrims.onScrim,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "${formatPlaybackSpeed(current.speed)}×",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = ParkScrims.onScrim,
                    )
                    Icon(
                        painter = painterResource(R.drawable.fast_forward_arrow),
                        contentDescription = null,
                        tint = ParkScrims.onScrim,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Text(
                    text = prefs.tr("向右滑动加速"),
                    style = MaterialTheme.typography.labelSmall,
                    color = ParkScrims.onScrim.copy(alpha = 0.8f),
                )
                Box(
                    modifier = Modifier
                        .width(84.dp)
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(ParkScrims.onScrim.copy(alpha = 0.25f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(current.progress.coerceIn(0.05f, 1f))
                            .background(ParkScrims.onScrim, RoundedCornerShape(2.dp)),
                    )
                }
            }
        }
    }
}

@Composable
internal fun PlayerStatusHud(
    hud: PlayerHudState?,
    prefs: ReaderPreferences,
    modifier: Modifier = Modifier,
    previewBitmap: Bitmap? = null,
    videoAspectRatio: Float = 16f / 9f,
    chapters: List<VideoTimestampChapter> = emptyList(),
    fullscreen: Boolean = false,
) {
    if (hud == null) return
    Box(modifier = modifier.fillMaxSize()) {
        when (hud) {
            is PlayerHudState.Brightness -> {
                HudMetricBarPill(
                    iconRes = R.drawable.brightness_icon,
                    label = prefs.tr("亮度 {percent}%", mapOf("percent" to hud.percent.toString())),
                    progress = hud.percent / 100f,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .displayCutoutPadding()
                        .padding(top = 56.dp),
                )
            }
            is PlayerHudState.Volume -> {
                HudMetricBarPill(
                    iconRes = if (hud.percent <= 0) R.drawable.volume_off else R.drawable.volume_up,
                    label = prefs.tr("音量 {percent}%", mapOf("percent" to hud.percent.toString())),
                    progress = hud.percent / 100f,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .displayCutoutPadding()
                        .padding(top = 56.dp),
                )
            }
            is PlayerHudState.Scrub -> {
                val activeChapter = findActiveChapter(chapters, hud.targetMs)
                if (hud.fromSeekBar) {
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxSize()
                            .displayCutoutPadding(),
                    ) {
                        val density = LocalDensity.current
                        val targetWidth = minOf(
                            maxWidth - 24.dp,
                            if (fullscreen) 184.dp else 156.dp,
                        ).coerceAtLeast(120.dp)
                        val padPx = with(density) { 12.dp.toPx() }
                        val maxWidthPx = with(density) { maxWidth.toPx() }
                        val cardWidthPx = with(density) { targetWidth.toPx() }
                        val anchorPx = padPx + (maxWidthPx - 2f * padPx).coerceAtLeast(0f) * hud.anchorXFraction.coerceIn(0f, 1f)
                        val maxLeftPx = (maxWidthPx - cardWidthPx - padPx).coerceAtLeast(padPx)
                        val leftPx = (anchorPx - cardWidthPx / 2f).coerceIn(padPx, maxLeftPx)
                        ScrubPreviewCard(
                            hud = hud,
                            previewBitmap = previewBitmap,
                            videoAspectRatio = videoAspectRatio,
                            activeChapter = activeChapter,
                            prefs = prefs,
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(bottom = 86.dp)
                                .offset { IntOffset(leftPx.roundToInt(), 0) }
                                .width(targetWidth),
                        )
                    }
                } else {
                    ScrubPreviewCard(
                        hud = hud,
                        previewBitmap = previewBitmap,
                        videoAspectRatio = videoAspectRatio,
                        activeChapter = activeChapter,
                        prefs = prefs,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .widthIn(min = 148.dp, max = 210.dp),
                    )
                }
            }
            is PlayerHudState.AspectMode -> {
                val (iconRes, labelKey) = when (hud.mode) {
                    VideoAspectMode.FIT -> R.drawable.aspect_fit to "适应画面"
                    VideoAspectMode.FILL -> R.drawable.aspect_fill to "铺满屏幕"
                    VideoAspectMode.STRETCH -> R.drawable.aspect_stretch to "拉伸填满"
                }
                HudStatusPill(
                    iconRes = iconRes,
                    label = prefs.tr(labelKey),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .displayCutoutPadding()
                        .padding(top = 56.dp),
                )
            }
            is PlayerHudState.ZoomLevel -> {
                HudStatusPill(
                    iconRes = R.drawable.aspect_fill,
                    label = "${formatPlaybackSpeed(hud.scale)}×",
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .displayCutoutPadding()
                        .padding(top = 56.dp),
                )
            }
            is PlayerHudState.Mirror -> {
                HudStatusPill(
                    iconRes = R.drawable.mirror_flip,
                    label = prefs.tr(if (hud.mirrored) "水平镜像" else "已取消镜像"),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .displayCutoutPadding()
                        .padding(top = 56.dp),
                )
            }
            is PlayerHudState.PlayToggle -> {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(ParkScrims.strong),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(if (hud.playing) R.drawable.play_action else R.drawable.pause_action),
                        contentDescription = null,
                        tint = ParkScrims.onScrim,
                        modifier = Modifier.size(34.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ScrubPreviewCard(
    hud: PlayerHudState.Scrub,
    previewBitmap: Bitmap?,
    videoAspectRatio: Float,
    activeChapter: VideoTimestampChapter?,
    prefs: ReaderPreferences,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = ParkScrims.strong,
        contentColor = ParkScrims.onScrim,
        tonalElevation = 4.dp,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (previewBitmap != null) {
                Image(
                    bitmap = previewBitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(videoAspectRatio.coerceIn(4f / 3f, 21f / 9f))
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black),
                )
            }
            Text(
                text = if (hud.durationMs > 0L) {
                    "${formatVideoClock(hud.targetMs)} / ${formatVideoClock(hud.durationMs)}"
                } else {
                    formatVideoClock(hud.targetMs)
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = ParkScrims.onScrim,
                maxLines = 1,
            )
            Text(
                text = formatSignedOffset(hud.deltaMs),
                style = MaterialTheme.typography.bodySmall,
                color = ParkScrims.onScrim.copy(alpha = 0.85f),
                maxLines = 1,
            )
            activeChapter?.let { ch ->
                Text(
                    text = ch.title,
                    style = MaterialTheme.typography.labelSmall,
                    color = ParkScrims.onScrim.copy(alpha = 0.9f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            hud.speedLabel?.let { rate ->
                Text(
                    text = prefs.tr("精细拖动 {rate}", mapOf("rate" to rate)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun HudStatusPill(
    iconRes: Int,
    label: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = ParkScrims.strong,
        contentColor = ParkScrims.onScrim,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = ParkScrims.onScrim,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = ParkScrims.onScrim,
            )
        }
    }
}

@Composable
private fun HudMetricBarPill(
    iconRes: Int,
    label: String,
    progress: Float,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = ParkScrims.strong,
        contentColor = ParkScrims.onScrim,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = ParkScrims.onScrim,
                modifier = Modifier.size(20.dp),
            )
            Box(
                modifier = Modifier
                    .width(96.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(ParkScrims.onScrim.copy(alpha = 0.25f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .background(ParkScrims.onScrim, RoundedCornerShape(2.dp)),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = ParkScrims.onScrim,
            )
        }
    }
}

@Composable
internal fun TelegramSeekBar(
    positionMs: Long,
    bufferedMs: Long,
    durationMs: Long,
    enabled: Boolean,
    chapters: List<VideoTimestampChapter> = emptyList(),
    onInteraction: () -> Unit,
    onScrubChange: (PlayerHudState.Scrub?) -> Unit,
    onSeekCommit: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current.density
    val primaryColor = MaterialTheme.colorScheme.primary
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    val baseFraction = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val bufferedFraction = if (durationMs > 0L) (bufferedMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val activeFraction = if (dragging) dragFraction else baseFraction
    val currentDuration by rememberUpdatedState(durationMs)
    val currentPosition by rememberUpdatedState(positionMs)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(36.dp)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val widthPx = size.width.coerceAtLeast(1).toFloat()
                    val centerY = size.height / 2f
                    val initialFrac = (down.position.x / widthPx).coerceIn(0f, 1f)
                    down.consume()
                    dragging = true
                    dragFraction = initialFrac
                    onInteraction()
                    val dur = currentDuration
                    val startPos = currentPosition
                    if (dur > 0L) {
                        val target = (dragFraction * dur).roundToLong().coerceIn(0L, dur)
                        onScrubChange(
                            PlayerHudState.Scrub(
                                targetMs = target,
                                deltaMs = target - startPos,
                                durationMs = dur,
                                speedLabel = null,
                                fromSeekBar = true,
                                anchorXFraction = dragFraction,
                            ),
                        )
                    }
                    var lastX = down.position.x
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                        if (change == null || !change.pressed) {
                            val committed = (dragFraction * currentDuration).roundToLong().coerceIn(0L, currentDuration.coerceAtLeast(0L))
                            dragging = false
                            onScrubChange(null)
                            if (currentDuration > 0L) onSeekCommit(committed)
                            break
                        }
                        change.consume()
                        onInteraction()
                        val dx = change.position.x - lastX
                        lastX = change.position.x
                        val upDp = ((centerY - change.position.y) / density).coerceAtLeast(0f)
                        val (sensitivity, label) = when {
                            upDp > 96f -> 0.25f to "1/4×"
                            upDp > 48f -> 0.5f to "1/2×"
                            else -> 1f to null
                        }
                        dragFraction = (dragFraction + (dx / widthPx) * sensitivity).coerceIn(0f, 1f)
                        val d = currentDuration
                        if (d > 0L) {
                            val target = (dragFraction * d).roundToLong().coerceIn(0L, d)
                            onScrubChange(
                                PlayerHudState.Scrub(
                                    targetMs = target,
                                    deltaMs = target - startPos,
                                    durationMs = d,
                                    speedLabel = label,
                                    fromSeekBar = true,
                                    anchorXFraction = dragFraction,
                                ),
                            )
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(36.dp)) {
            val trackHeight = (if (dragging) 6f else 3f) * density
            val top = (size.height - trackHeight) / 2f
            val corner = trackHeight / 2f
            drawRoundRect(
                color = ParkScrims.onScrim.copy(alpha = 0.22f),
                topLeft = Offset(0f, top),
                size = Size(size.width, trackHeight),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(corner, corner),
            )
            if (bufferedFraction > 0f) {
                drawRoundRect(
                    color = ParkScrims.onScrim.copy(alpha = 0.4f),
                    topLeft = Offset(0f, top),
                    size = Size(size.width * bufferedFraction, trackHeight),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(corner, corner),
                )
            }
            if (activeFraction > 0f) {
                drawRoundRect(
                    color = primaryColor,
                    topLeft = Offset(0f, top),
                    size = Size(size.width * activeFraction, trackHeight),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(corner, corner),
                )
            }
            if (durationMs > 0L && chapters.isNotEmpty()) {
                for (ch in chapters) {
                    if (ch.timeMs in 1L until durationMs) {
                        val tickX = size.width * (ch.timeMs.toFloat() / durationMs).coerceIn(0f, 1f)
                        drawLine(
                            color = ParkScrims.onScrim.copy(alpha = 0.85f),
                            start = Offset(tickX, top - 2f * density),
                            end = Offset(tickX, top + trackHeight + 2f * density),
                            strokeWidth = 2f * density,
                        )
                    }
                }
            }
            val thumbRadius = (if (dragging) 8f else 5.5f) * density
            val thumbX = (size.width * activeFraction).coerceIn(thumbRadius, (size.width - thumbRadius).coerceAtLeast(thumbRadius))
            drawCircle(
                color = ParkScrims.onScrim,
                radius = thumbRadius,
                center = Offset(thumbX, size.height / 2f),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun TelegramPlayerOverlay(
    player: Player,
    prefs: ReaderPreferences,
    title: String,
    fullscreen: Boolean,
    portraitFullscreen: Boolean,
    controlsVisible: Boolean,
    locked: Boolean,
    playbackSpeed: Float,
    transform: VideoTransformState,
    muted: Boolean,
    activeSheet: String?,
    canPip: Boolean,
    options: List<VideoLine>,
    selectedLine: Int,
    chapters: List<OfflineChapter>,
    currentChapterId: String?,
    queuePrevious: (() -> Unit)?,
    queueNext: (() -> Unit)?,
    queueLabel: String?,
    onOpenQueue: (() -> Unit)?,
    onBack: () -> Unit,
    onControlsVisibilityChange: (Boolean) -> Unit,
    onLockedChange: (Boolean) -> Unit,
    onPlaybackSpeedChange: (Float) -> Unit,
    onCycleAspectMode: () -> Unit,
    onToggleMirror: () -> Unit,
    onResetZoom: () -> Unit,
    onToggleMute: () -> Unit,
    onTogglePortraitLandscape: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onEnterPip: () -> Unit,
    onSelectLine: (Int) -> Unit,
    onSelectChapter: (String) -> Unit,
    onActiveSheetChange: (String?) -> Unit,
    onScrubHud: (PlayerHudState.Scrub?) -> Unit,
    onSeekCommitted: () -> Unit,
    seekRipple: SeekRippleState?,
    speedRamp: SpeedRampState?,
    hudState: PlayerHudState?,
    forceLive: Boolean = false,
    description: String = "",
    videoChapters: List<VideoTimestampChapter> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val snapshot = rememberPlayerSnapshot(player)
    val isLive = forceLive || snapshot.isLive
    var interactionNonce by remember { mutableIntStateOf(0) }
    var scrubbing by remember { mutableStateOf(false) }
    var showRemainingTime by rememberSaveable { mutableStateOf(false) }

    val parsedChapters = remember(description, snapshot.durationMs) {
        parseVideoTimestamps(description, snapshot.durationMs)
    }
    val effectiveChapters = remember(videoChapters, parsedChapters) {
        if (videoChapters.isNotEmpty()) videoChapters else parsedChapters
    }

    val mediaUri = snapshot.mediaUri
    val extractor = remember(mediaUri, isLive) {
        if (!isLive && !mediaUri.isNullOrBlank()) SeekThumbnailExtractor(mediaUri) else null
    }
    DisposableEffect(extractor) {
        onDispose { extractor?.close() }
    }
    var previewBitmap by remember(extractor) { mutableStateOf<Bitmap?>(null) }
    val activeScrub = hudState as? PlayerHudState.Scrub
    val currentScrub by rememberUpdatedState(activeScrub)
    val scrubBucket = if (activeScrub != null) {
        val step = if (activeScrub.durationMs > 0L) {
            (activeScrub.durationMs / 120L).coerceIn(1000L, 5000L)
        } else {
            2000L
        }
        activeScrub.targetMs.coerceAtLeast(0L) / step.coerceAtLeast(1L)
    } else {
        -1L
    }
    LaunchedEffect(extractor, scrubBucket) {
        val scrub = currentScrub
        if (extractor == null || scrub == null) {
            previewBitmap = null
            return@LaunchedEffect
        }
        previewBitmap = extractor.cachedOrNearest(scrub.targetMs, scrub.durationMs)
        delay(95L)
        extractor.frameAt(scrub.targetMs, scrub.durationMs)?.let { decoded ->
            previewBitmap = decoded
        }
    }

    fun bump() {
        interactionNonce++
    }

    LaunchedEffect(controlsVisible, snapshot.isPlaying, activeSheet, scrubbing, locked, interactionNonce) {
        if (!controlsVisible) return@LaunchedEffect
        if (locked) {
            delay(2500L)
            onControlsVisibilityChange(false)
        } else if (snapshot.isPlaying && activeSheet == null && !scrubbing) {
            delay(3000L)
            onControlsVisibilityChange(false)
        }
    }

    val chapterIndex = remember(chapters, currentChapterId) {
        if (currentChapterId == null) -1 else chapters.indexOfFirst { it.id == currentChapterId }
    }
    val previousEpisode = chapters.getOrNull(chapterIndex - 1)
    val nextEpisode = chapters.getOrNull(chapterIndex + 1)

    Box(modifier = modifier.fillMaxSize()) {
        // 1. 常驻反馈层（双击波纹、长按倍速药丸、缩放复位胶囊、亮度/音量/缩略图拖动 HUD）
        DoubleTapSeekOverlay(ripple = seekRipple, prefs = prefs)
        SpeedRampPill(
            ramp = speedRamp,
            prefs = prefs,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .displayCutoutPadding()
                .padding(top = 20.dp),
        )
        AnimatedVisibility(
            visible = !locked && transform.isZoomed && speedRamp == null && hudState !is PlayerHudState.ZoomLevel,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .displayCutoutPadding()
                .padding(top = 56.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = ParkScrims.strong,
                contentColor = ParkScrims.onScrim,
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .clickable(role = Role.Button) {
                        bump()
                        onResetZoom()
                    },
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "${formatPlaybackSpeed(transform.zoomScale)}× · ${prefs.tr("重置缩放")}",
                        style = MaterialTheme.typography.labelLarge,
                        color = ParkScrims.onScrim,
                    )
                }
            }
        }
        PlayerStatusHud(
            hud = hudState,
            prefs = prefs,
            previewBitmap = previewBitmap,
            videoAspectRatio = snapshot.videoAspectRatio,
            chapters = effectiveChapters,
            fullscreen = fullscreen,
        )

        // 2. 锁屏状态仅显示轻量解锁入口
        if (locked) {
            AnimatedVisibility(
                visible = controlsVisible,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .displayCutoutPadding()
                    .padding(start = 16.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = ParkScrims.strong,
                    contentColor = ParkScrims.onScrim,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .clickable {
                            onLockedChange(false)
                            onControlsVisibilityChange(true)
                            bump()
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.unlock_action),
                            contentDescription = prefs.tr("点击解锁"),
                            tint = ParkScrims.onScrim,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = prefs.tr("点击解锁"),
                            style = MaterialTheme.typography.labelLarge,
                            color = ParkScrims.onScrim,
                        )
                    }
                }
            }
            return@Box
        }

        // 3. Telegram 控制浮层
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // 顶部渐变与快捷操作栏
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(ParkScrims.strong, ParkScrims.soft, Color.Transparent),
                            ),
                        )
                        .displayCutoutPadding()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (fullscreen) {
                        IconButton(onClick = { bump(); onBack() }) {
                            Icon(
                                painter = painterResource(R.drawable.back_action),
                                contentDescription = prefs.tr("返回"),
                                tint = ParkScrims.onScrim,
                            )
                        }
                        Text(
                            text = title,
                            color = ParkScrims.onScrim,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }

                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (queueLabel != null && onOpenQueue != null) {
                            ControlPillButton(
                                label = queueLabel,
                                onClick = { bump(); onOpenQueue() },
                            )
                        }
                        if (!isLive) {
                            ControlPillButton(
                                label = "${formatPlaybackSpeed(playbackSpeed)}×",
                                contentDescription = prefs.tr("播放速度"),
                                onClick = { bump(); onActiveSheetChange("speed") },
                            )
                        }
                        if (!isLive && effectiveChapters.isNotEmpty()) {
                            ControlPillButton(
                                label = prefs.tr("章节"),
                                contentDescription = prefs.tr("章节"),
                                onClick = { bump(); onActiveSheetChange("chapters") },
                            )
                        }
                        if (options.size > 1) {
                            ControlPillButton(
                                label = options.getOrNull(selectedLine)?.label ?: prefs.tr("清晰度"),
                                contentDescription = prefs.tr("清晰度"),
                                onClick = { bump(); onActiveSheetChange("quality") },
                            )
                        }
                        if (chapters.size > 1) {
                            ControlPillButton(
                                label = prefs.tr("选集"),
                                onClick = { bump(); onActiveSheetChange("episodes") },
                            )
                        }
                        IconButton(onClick = { bump(); onToggleMirror() }) {
                            Icon(
                                painter = painterResource(R.drawable.mirror_flip),
                                contentDescription = prefs.tr("水平镜像"),
                                tint = if (transform.mirrored) MaterialTheme.colorScheme.primary else ParkScrims.onScrim,
                            )
                        }
                        if (canPip) {
                            IconButton(onClick = { bump(); onEnterPip() }) {
                                Icon(
                                    painter = painterResource(R.drawable.pip_action),
                                    contentDescription = prefs.tr("画中画"),
                                    tint = ParkScrims.onScrim,
                                )
                            }
                        }
                        if (fullscreen) {
                            IconButton(onClick = {
                                onLockedChange(true)
                                onControlsVisibilityChange(true)
                            }) {
                                Icon(
                                    painter = painterResource(R.drawable.lock_action),
                                    contentDescription = prefs.tr("锁定屏幕"),
                                    tint = ParkScrims.onScrim,
                                )
                            }
                        }
                    }
                }

                // 中央圆形主播控区
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                ) {
                    val hasPrev = fullscreen && !isLive && (previousEpisode != null || queuePrevious != null)
                    val hasNext = fullscreen && !isLive && (nextEpisode != null || queueNext != null)
                    if (hasPrev) {
                        CircleScrimButton(
                            iconRes = R.drawable.previous_chapter,
                            contentDescription = prefs.tr("上一集"),
                            size = 48.dp,
                            iconSize = 24.dp,
                            onClick = {
                                bump()
                                if (previousEpisode != null) onSelectChapter(previousEpisode.id)
                                else queuePrevious?.invoke()
                            },
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(ParkScrims.strong)
                            .clickable(
                                enabled = snapshot.playbackState != Player.STATE_BUFFERING,
                                role = Role.Button,
                                onClick = {
                                    bump()
                                    if (snapshot.playbackState == Player.STATE_ENDED) {
                                        player.seekTo(0L)
                                        player.play()
                                    } else if (player.playWhenReady) {
                                        player.pause()
                                    } else {
                                        player.play()
                                    }
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        when {
                            snapshot.playbackState == Player.STATE_BUFFERING -> {
                                CircularProgressIndicator(
                                    color = ParkScrims.onScrim,
                                    strokeWidth = 3.dp,
                                    modifier = Modifier.size(30.dp),
                                )
                            }
                            snapshot.playbackState == Player.STATE_ENDED -> {
                                Icon(
                                    painter = painterResource(R.drawable.replay_action),
                                    contentDescription = prefs.tr("重播"),
                                    tint = ParkScrims.onScrim,
                                    modifier = Modifier.size(34.dp),
                                )
                            }
                            snapshot.playWhenReady -> {
                                Icon(
                                    painter = painterResource(R.drawable.pause_action),
                                    contentDescription = prefs.tr("暂停"),
                                    tint = ParkScrims.onScrim,
                                    modifier = Modifier.size(34.dp),
                                )
                            }
                            else -> {
                                Icon(
                                    painter = painterResource(R.drawable.play_action),
                                    contentDescription = prefs.tr("播放"),
                                    tint = ParkScrims.onScrim,
                                    modifier = Modifier.size(34.dp),
                                )
                            }
                        }
                    }

                    if (hasNext) {
                        CircleScrimButton(
                            iconRes = R.drawable.next_chapter,
                            contentDescription = prefs.tr("下一集"),
                            size = 48.dp,
                            iconSize = 24.dp,
                            onClick = {
                                bump()
                                if (nextEpisode != null) onSelectChapter(nextEpisode.id)
                                else queueNext?.invoke()
                            },
                        )
                    }
                }

                // 底部渐变、精调时间轴与辅助操作栏
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, ParkScrims.soft, ParkScrims.strong),
                            ),
                        )
                        .displayCutoutPadding()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    if (!isLive && snapshot.isSeekable) {
                        TelegramSeekBar(
                            positionMs = snapshot.positionMs,
                            bufferedMs = snapshot.bufferedMs,
                            durationMs = snapshot.durationMs,
                            enabled = snapshot.durationMs > 0L,
                            chapters = effectiveChapters,
                            onInteraction = ::bump,
                            onScrubChange = { scrub ->
                                scrubbing = scrub != null
                                onScrubHud(scrub)
                            },
                            onSeekCommit = { targetMs ->
                                player.seekTo(targetMs)
                                onSeekCommitted()
                                bump()
                            },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (isLive) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.error),
                                )
                                Text(
                                    text = prefs.tr("直播"),
                                    color = ParkScrims.onScrim,
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        } else {
                            val clockText = when {
                                snapshot.durationMs <= 0L -> formatVideoClock(snapshot.positionMs)
                                showRemainingTime -> {
                                    val remaining = (snapshot.durationMs - snapshot.positionMs).coerceAtLeast(0L)
                                    "${formatVideoClock(snapshot.positionMs)} / -${formatVideoClock(remaining)}"
                                }
                                else -> "${formatVideoClock(snapshot.positionMs)} / ${formatVideoClock(snapshot.durationMs)}"
                            }
                            val toggleDesc = prefs.tr("切换剩余时间")
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .combinedClickable(
                                        onClick = {
                                            if (snapshot.durationMs > 0L) {
                                                showRemainingTime = !showRemainingTime
                                                bump()
                                            }
                                        },
                                        onLongClick = {
                                            if (snapshot.isSeekable && snapshot.durationMs > 0L) {
                                                bump()
                                                onActiveSheetChange("jump")
                                            }
                                        },
                                    )
                                    .semantics { contentDescription = toggleDesc }
                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = clockText,
                                    color = ParkScrims.onScrim,
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }

                        Spacer(Modifier.weight(1f))

                        IconButton(onClick = { bump(); onToggleMute() }) {
                            Icon(
                                painter = painterResource(if (muted) R.drawable.volume_off else R.drawable.volume_up),
                                contentDescription = prefs.tr(if (muted) "取消静音" else "静音"),
                                tint = ParkScrims.onScrim,
                            )
                        }

                        val (aspectIcon, aspectDescKey) = when (transform.aspectMode) {
                            VideoAspectMode.FIT -> R.drawable.aspect_fit to "适应画面"
                            VideoAspectMode.FILL -> R.drawable.aspect_fill to "铺满屏幕"
                            VideoAspectMode.STRETCH -> R.drawable.aspect_stretch to "拉伸填满"
                        }
                        IconButton(onClick = { bump(); onCycleAspectMode() }) {
                            Icon(
                                painter = painterResource(aspectIcon),
                                contentDescription = prefs.tr(aspectDescKey),
                                tint = ParkScrims.onScrim,
                            )
                        }

                        if (fullscreen) {
                            ControlPillButton(
                                label = prefs.tr(if (portraitFullscreen) "横屏播放" else "竖屏展开"),
                                onClick = { bump(); onTogglePortraitLandscape() },
                            )
                        }

                        IconButton(onClick = { bump(); onToggleFullscreen() }) {
                            Icon(
                                painter = painterResource(if (fullscreen) R.drawable.fullscreen_exit else R.drawable.fullscreen_enter),
                                contentDescription = prefs.tr(if (fullscreen) "退出全屏" else "进入全屏"),
                                tint = ParkScrims.onScrim,
                            )
                        }
                    }
                }
            }
        }
    }

    // 4. 底部选择弹层（倍速 / 清晰度 / 选集），打开时不暂停播放
    when (activeSheet) {
        "speed" -> SpeedPickerSheet(
            prefs = prefs,
            currentSpeed = playbackSpeed,
            onSelect = {
                onPlaybackSpeedChange(it)
                bump()
            },
            onDismiss = { onActiveSheetChange(null) },
        )
        "quality" -> QualityPickerSheet(
            prefs = prefs,
            options = options,
            selectedIndex = selectedLine,
            onSelect = { index ->
                onActiveSheetChange(null)
                onSelectLine(index)
                bump()
            },
            onDismiss = { onActiveSheetChange(null) },
        )
        "episodes" -> EpisodePickerSheet(
            prefs = prefs,
            chapters = chapters,
            currentChapterId = currentChapterId,
            onSelect = { id ->
                onActiveSheetChange(null)
                onSelectChapter(id)
                bump()
            },
            onDismiss = { onActiveSheetChange(null) },
        )
        "chapters" -> TimestampChaptersSheet(
            prefs = prefs,
            chapters = effectiveChapters,
            positionMs = snapshot.positionMs,
            canJump = snapshot.isSeekable && snapshot.durationMs > 0L,
            onSelect = { targetMs ->
                player.seekTo(targetMs)
                onSeekCommitted()
                onActiveSheetChange(null)
                bump()
            },
            onOpenJump = { onActiveSheetChange("jump") },
            onDismiss = { onActiveSheetChange(null) },
        )
        "jump" -> JumpToTimestampSheet(
            prefs = prefs,
            durationMs = snapshot.durationMs,
            currentPositionMs = snapshot.positionMs,
            onJump = { targetMs ->
                player.seekTo(targetMs)
                onSeekCommitted()
                onActiveSheetChange(null)
                bump()
            },
            onDismiss = { onActiveSheetChange(null) },
        )
    }
}

@Composable
private fun ControlPillButton(
    label: String,
    onClick: () -> Unit,
    contentDescription: String? = null,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = ParkScrims.medium,
        contentColor = ParkScrims.onScrim,
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(20.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                if (contentDescription != null) this.contentDescription = contentDescription
            },
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = ParkScrims.onScrim,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun CircleScrimButton(
    iconRes: Int,
    contentDescription: String,
    size: androidx.compose.ui.unit.Dp,
    iconSize: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(ParkScrims.medium)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = ParkScrims.onScrim,
            modifier = Modifier.size(iconSize),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpeedPickerSheet(
    prefs: ReaderPreferences,
    currentSpeed: Float,
    onSelect: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val presets = remember { listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 2.5f) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ParkGap.page)
                .padding(bottom = ParkGap.xl),
            verticalArrangement = Arrangement.spacedBy(ParkGap.m),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(prefs.tr("播放速度"), style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "${formatPlaybackSpeed(currentSpeed)}×",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Slider(
                value = currentSpeed.coerceIn(0.25f, 2.5f),
                onValueChange = { raw ->
                    val stepped = (raw * 20f).roundToInt() / 20f
                    onSelect(stepped.coerceIn(0.25f, 2.5f))
                },
                valueRange = 0.25f..2.5f,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
            ) {
                presets.forEach { preset ->
                    val isSelected = abs(currentSpeed - preset) < 0.02f
                    val colors = MaterialTheme.colorScheme
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = if (isSelected) colors.secondaryContainer else colors.surfaceContainerHighest,
                        contentColor = if (isSelected) colors.onSecondaryContainer else colors.onSurface,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .clickable(role = Role.RadioButton) {
                                onSelect(preset)
                                onDismiss()
                            }
                            .semantics { selected = isSelected },
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "${formatPlaybackSpeed(preset)}×",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QualityPickerSheet(
    prefs: ReaderPreferences,
    options: List<VideoLine>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ParkGap.page)
                .padding(bottom = ParkGap.xl),
            verticalArrangement = Arrangement.spacedBy(ParkGap.s),
        ) {
            Text(prefs.tr("清晰度"), style = MaterialTheme.typography.titleMedium)
            LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                items(options.indices.toList()) { index ->
                    val option = options[index]
                    SheetChoiceRow(
                        label = option.label,
                        selected = index == selectedIndex,
                        onClick = { onSelect(index) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EpisodePickerSheet(
    prefs: ReaderPreferences,
    chapters: List<OfflineChapter>,
    currentChapterId: String?,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ParkGap.page)
                .padding(bottom = ParkGap.xl),
            verticalArrangement = Arrangement.spacedBy(ParkGap.s),
        ) {
            Text(prefs.tr("选集"), style = MaterialTheme.typography.titleMedium)
            LazyColumn(modifier = Modifier.heightIn(max = 380.dp)) {
                items(chapters, key = { it.id }) { chapter ->
                    SheetChoiceRow(
                        label = chapter.title,
                        selected = chapter.id == currentChapterId,
                        onClick = { onSelect(chapter.id) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimestampChaptersSheet(
    prefs: ReaderPreferences,
    chapters: List<VideoTimestampChapter>,
    positionMs: Long,
    canJump: Boolean,
    onSelect: (Long) -> Unit,
    onOpenJump: () -> Unit,
    onDismiss: () -> Unit,
) {
    val active = findActiveChapter(chapters, positionMs)
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ParkGap.page)
                .padding(bottom = ParkGap.xl),
            verticalArrangement = Arrangement.spacedBy(ParkGap.s),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(prefs.tr("章节"), style = MaterialTheme.typography.titleMedium)
                if (canJump) {
                    TextButton(onClick = onOpenJump) {
                        Text(prefs.tr("跳转到指定时间"))
                    }
                }
            }
            LazyColumn(modifier = Modifier.heightIn(max = 380.dp)) {
                items(chapters, key = { it.timeMs }) { chapter ->
                    SheetChoiceRow(
                        label = "${formatVideoClock(chapter.timeMs)}  ${chapter.title}",
                        selected = active?.timeMs == chapter.timeMs,
                        onClick = { onSelect(chapter.timeMs) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun JumpToTimestampSheet(
    prefs: ReaderPreferences,
    durationMs: Long,
    currentPositionMs: Long,
    onJump: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by remember { mutableStateOf(formatVideoClock(currentPositionMs)) }
    var invalid by remember { mutableStateOf(false) }

    fun submit() {
        val parsed = parseClockInput(input)
        if (parsed == null || (durationMs > 0L && parsed > durationMs)) {
            invalid = true
        } else {
            onJump(parsed.coerceIn(0L, durationMs.coerceAtLeast(0L)))
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ParkGap.page)
                .padding(bottom = ParkGap.xl),
            verticalArrangement = Arrangement.spacedBy(ParkGap.m),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(prefs.tr("跳转到指定时间"), style = MaterialTheme.typography.titleMedium)
                if (durationMs > 0L) {
                    Text(
                        text = formatVideoClock(durationMs),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            OutlinedTextField(
                value = input,
                onValueChange = {
                    input = it
                    invalid = false
                },
                singleLine = true,
                isError = invalid,
                placeholder = { Text("MM:SS / HH:MM:SS") },
                supportingText = if (invalid) {
                    { Text(prefs.tr("无效时间格式")) }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(onGo = { submit() }),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { submit() },
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(prefs.tr("跳转"))
            }
        }
    }
}

@Composable
private fun SheetChoiceRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(ParkRadii.small),
        color = if (selected) colors.secondaryContainer else Color.Transparent,
        contentColor = if (selected) colors.onSecondaryContainer else colors.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(ParkRadii.small))
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = selected },
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

internal fun Modifier.telegramShortVideoGestures(
    playerProvider: () -> Player?,
    onSingleTap: () -> Unit,
    onSeekRipple: (SeekRippleState?) -> Unit,
    onSpeedRamp: (SpeedRampState?) -> Unit,
    onHud: (PlayerHudState?) -> Unit,
    onSeekCommit: () -> Unit,
): Modifier = composed {
    val view = LocalView.current
    val density = LocalDensity.current.density
    val scope = rememberCoroutineScope()
    val playerGetter by rememberUpdatedState(playerProvider)
    val singleTapCallback by rememberUpdatedState(onSingleTap)
    val seekRippleCallback by rememberUpdatedState(onSeekRipple)
    val speedRampCallback by rememberUpdatedState(onSpeedRamp)
    val hudCallback by rememberUpdatedState(onHud)
    val seekCommitCallback by rememberUpdatedState(onSeekCommit)

    var widthPx by remember { mutableIntStateOf(1) }
    var heightPx by remember { mutableIntStateOf(1) }

    val state = remember {
        object {
            var lastTapAt = 0L
            var tapX = 0f
            var tapY = 0f
            var singleTapJob: Job? = null
            var clearRippleJob: Job? = null
            var clearHudJob: Job? = null
            var accumulateDir: SeekDirection? = null
            var accumulatedSeconds = 0
            var accumulateAnchorMs = 0L
            var accumulateExpiresAt = 0L
            var rippleNonce = 0L
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            state.singleTapJob?.cancel()
            state.clearRippleJob?.cancel()
            state.clearHudJob?.cancel()
        }
    }

    this
        .onSizeChanged {
            widthPx = it.width.coerceAtLeast(1)
            heightPx = it.height.coerceAtLeast(1)
        }
        .pointerInput(Unit) {
            val touchSlop = 12f * density
            val doubleTapSlop = 48f * density
            coroutineScope {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val x0 = down.position.x
                    val y0 = down.position.y
                    var boostActive = false
                    var baseSpeed = 1f
                    var boostAnchorX = x0
                    var lastStep = 15
                    var movedTooMuch = false

                    val boostJob = launch {
                        delay(320L)
                        val p = playerGetter()
                        if (!movedTooMuch && p != null && p.currentMediaItem != null && !p.isCurrentMediaItemLive) {
                            boostActive = true
                            baseSpeed = p.playbackParameters.speed
                            boostAnchorX = x0
                            lastStep = 15
                            p.setPlaybackSpeed(1.5f)
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            speedRampCallback(SpeedRampState(1.5f, baseSpeed, 0f))
                        }
                    }

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                        if (change == null || !change.pressed) {
                            boostJob.cancel()
                            if (boostActive) {
                                playerGetter()?.setPlaybackSpeed(baseSpeed)
                                speedRampCallback(null)
                                boostActive = false
                                break
                            }
                            if (!movedTooMuch && change != null) {
                                val p = playerGetter()
                                val xFrac = (x0 / widthPx).coerceIn(0f, 1f)
                                val yFrac = (y0 / heightPx).coerceIn(0f, 1f)
                                val zoneDir = when {
                                    xFrac <= 0.35f -> SeekDirection.REWIND
                                    xFrac >= 0.65f -> SeekDirection.FORWARD
                                    else -> null
                                }

                                fun applySeek(dir: SeekDirection, reset: Boolean) {
                                    if (p == null || !p.isCurrentMediaItemSeekable) return
                                    val duration = p.duration.coerceAtLeast(0L)
                                    val anchor = if (reset || state.accumulateDir != dir) {
                                        state.accumulatedSeconds = 0
                                        p.currentPosition.coerceAtLeast(0L)
                                    } else {
                                        state.accumulateAnchorMs
                                    }
                                    val nextSeconds = state.accumulatedSeconds + 10
                                    val signedDeltaMs = (if (dir == SeekDirection.FORWARD) 1L else -1L) * nextSeconds * 1000L
                                    val target = (anchor + signedDeltaMs).coerceIn(0L, duration)
                                    state.accumulateDir = dir
                                    state.accumulatedSeconds = nextSeconds
                                    state.accumulateAnchorMs = anchor
                                    state.accumulateExpiresAt = SystemClock.uptimeMillis() + 700L
                                    p.seekTo(target)
                                    seekCommitCallback()
                                    state.rippleNonce++
                                    seekRippleCallback(
                                        SeekRippleState(dir, nextSeconds, xFrac, yFrac, state.rippleNonce),
                                    )
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    state.clearRippleJob?.cancel()
                                    state.clearRippleJob = scope.launch {
                                        delay(700L)
                                        state.accumulateDir = null
                                        state.accumulatedSeconds = 0
                                        seekRippleCallback(null)
                                    }
                                }

                                val now = SystemClock.uptimeMillis()
                                if (now <= state.accumulateExpiresAt &&
                                    zoneDir != null && zoneDir == state.accumulateDir &&
                                    p?.isCurrentMediaItemSeekable == true
                                ) {
                                    state.singleTapJob?.cancel()
                                    state.lastTapAt = 0L
                                    applySeek(zoneDir, reset = false)
                                    break
                                }

                                val elapsed = now - state.lastTapAt
                                if (elapsed in 1..220L && hypot(x0 - state.tapX, y0 - state.tapY) < doubleTapSlop) {
                                    state.singleTapJob?.cancel()
                                    state.lastTapAt = 0L
                                    if (zoneDir != null && p?.isCurrentMediaItemSeekable == true) {
                                        applySeek(zoneDir, reset = true)
                                    } else if (p != null) {
                                        val willPlay = !p.playWhenReady
                                        if (willPlay) p.play() else p.pause()
                                        state.clearHudJob?.cancel()
                                        hudCallback(PlayerHudState.PlayToggle(willPlay))
                                        state.clearHudJob = scope.launch {
                                            delay(650L)
                                            hudCallback(null)
                                        }
                                    }
                                    break
                                }

                                state.lastTapAt = now
                                state.tapX = x0
                                state.tapY = y0
                                state.singleTapJob?.cancel()
                                state.singleTapJob = scope.launch {
                                    delay(220L)
                                    singleTapCallback()
                                }
                            }
                            break
                        }

                        if (boostActive) {
                            change.consume()
                            val dx = change.position.x - boostAnchorX
                            val progress = (dx / (120f * density)).coerceIn(0f, 1f)
                            val step = 15 + (progress * 10f).roundToInt()
                            val nextSpeed = step / 10f
                            if (step != lastStep) {
                                lastStep = step
                                playerGetter()?.setPlaybackSpeed(nextSpeed)
                                if (step == 15 || step == 20 || step == 25) {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                }
                            }
                            speedRampCallback(SpeedRampState(nextSpeed, baseSpeed, progress))
                        } else {
                            val dx = change.position.x - x0
                            val dy = change.position.y - y0
                            if (hypot(dx, dy) >= touchSlop) {
                                movedTooMuch = true
                                boostJob.cancel()
                                // 纵向滑动不消费事件，完整让给 VerticalPager 上下切集
                                if (abs(dy) >= abs(dx)) {
                                    break
                                }
                            }
                        }
                    }
                }
            }
        }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun TelegramEmbeddedPlayer(
    player: Player,
    prefs: ReaderPreferences,
    title: String,
    modifier: Modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
    useTextureView: Boolean = true,
    allowInlineHorizontalSeek: Boolean = true,
    forceLive: Boolean = false,
    options: List<VideoLine> = emptyList(),
    selectedLine: Int = -1,
    onSelectLine: (Int) -> Unit = {},
    onSeekCommitted: () -> Unit = {},
    description: String = "",
    underlayContent: @Composable BoxScope.() -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audio = remember(context) { context.getSystemService(AudioManager::class.java) }
    val stream = AudioManager.STREAM_MUSIC
    fun streamVolume() = audio.getStreamVolume(stream).toFloat() / audio.getStreamMaxVolume(stream).coerceAtLeast(1)
    var volume by remember { mutableFloatStateOf(streamVolume()) }
    var unmutedVolume by rememberSaveable { mutableFloatStateOf(1f) }
    fun changeVolume(level: Float) {
        val max = audio.getStreamMaxVolume(stream)
        audio.setStreamVolume(stream, Math.round(level.coerceIn(0f, 1f) * max), 0)
        volume = streamVolume()
    }
    fun mute() {
        val actual = streamVolume()
        if (actual > 0f) { unmutedVolume = actual; changeVolume(0f) } else changeVolume(unmutedVolume)
    }
    DisposableEffect(audio, context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { volume = streamVolume() }
        }
        context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
        onDispose { context.contentResolver.unregisterContentObserver(observer) }
    }

    var fullscreen by remember { mutableStateOf(false) }
    var portraitFullscreen by remember { mutableStateOf(false) }
    var controlsVisible by remember { mutableStateOf(true) }
    var controlsLocked by remember { mutableStateOf(false) }
    var playbackSpeed by rememberSaveable { mutableFloatStateOf(1f) }
    var transform by remember { mutableStateOf(VideoTransformState()) }
    var activeSheet by remember { mutableStateOf<String?>(null) }
    var seekRipple by remember { mutableStateOf<SeekRippleState?>(null) }
    var speedRamp by remember { mutableStateOf<SpeedRampState?>(null) }
    var hudState by remember { mutableStateOf<PlayerHudState?>(null) }
    var transientHudJob by remember { mutableStateOf<Job?>(null) }
    var dismissProgress by remember { mutableFloatStateOf(0f) }

    fun showTransientOverlayHud(state: PlayerHudState, durationMs: Long = 900L) {
        transientHudJob?.cancel()
        hudState = state
        transientHudJob = scope.launch {
            delay(durationMs)
            if (hudState == state) hudState = null
        }
    }

    val activity = context.activity()
    val configuration = LocalConfiguration.current
    val multiWindow = remember(activity, configuration) { activity?.isInMultiWindowMode == true }
    DisposableEffect(activity, fullscreen, portraitFullscreen, multiWindow) {
        if (!fullscreen || activity == null) return@DisposableEffect onDispose {}
        val window = activity.window
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val barTypes = if (portraitFullscreen) WindowInsetsCompat.Type.statusBars()
        else WindowInsetsCompat.Type.systemBars()
        val insets = ViewCompat.getRootWindowInsets(window.decorView)
        val status = WindowInsetsCompat.Type.statusBars()
        val nav = WindowInsetsCompat.Type.navigationBars()
        val behavior = bars.systemBarsBehavior
        val orientation = activity.requestedOrientation
        if (!multiWindow) {
            activity.requestedOrientation = if (portraitFullscreen) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(barTypes)
        onDispose {
            if (!multiWindow) activity.requestedOrientation = orientation
            bars.systemBarsBehavior = behavior
            if (insets?.isVisible(status) != false) bars.show(status)
            if (insets?.isVisible(nav) != false) bars.show(nav)
        }
    }

    val latestFullscreen by rememberUpdatedState(fullscreen)
    val latestSeekCommitted by rememberUpdatedState(onSeekCommitted)
    fun toggleFullscreenAuto() {
        transform = transform.copy(zoomScale = 1f, panX = 0f, panY = 0f)
        if (latestFullscreen) {
            controlsLocked = false
            fullscreen = false
        } else {
            val size = player.videoSize
            portraitFullscreen = size.width > 0 && size.width * size.pixelWidthHeightRatio < size.height
            fullscreen = true
        }
    }

    val stageCallbacks = remember(player) {
        object : VideoStageCallbacks {
            override fun onSingleTap() { controlsVisible = !controlsVisible }
            override fun onSeekRipple(state: SeekRippleState?) { seekRipple = state }
            override fun onSpeedRamp(state: SpeedRampState?) { speedRamp = state }
            override fun onHud(state: PlayerHudState?) {
                transientHudJob?.cancel()
                hudState = state
            }
            override fun onDismissProgress(progress: Float) { dismissProgress = progress }
            override fun onDismissCommit() {
                if (latestFullscreen) {
                    controlsLocked = false
                    transform = transform.copy(zoomScale = 1f, panX = 0f, panY = 0f)
                    fullscreen = false
                }
            }
            override fun onTransformChanged(transform: VideoTransformState) { applyTransform(transform) }
            override fun onToggleFullscreen() { toggleFullscreenAuto() }
            override fun onExitFullscreen() {
                if (latestFullscreen) {
                    controlsLocked = false
                    transform = transform.copy(zoomScale = 1f, panX = 0f, panY = 0f)
                    fullscreen = false
                }
            }
            override fun onSeekCommit() { latestSeekCommitted() }
            private fun applyTransform(state: VideoTransformState) { transform = state }
        }
    }

    @Composable
    fun StageContent(stageModifier: Modifier) {
        Box(
            stageModifier
                .background(Color.Black)
                .graphicsLayer {
                    val scale = 1f - dismissProgress * 0.12f
                    scaleX = scale
                    scaleY = scale
                    translationY = dismissProgress * 120f
                },
        ) {
            AndroidView(
                factory = {
                    VideoStage(
                        context = it,
                        playback = player,
                        volume = ::streamVolume,
                        changeVolume = ::changeVolume,
                        mute = ::mute,
                        callbacks = stageCallbacks,
                        useTextureView = useTextureView,
                    )
                },
                update = {
                    it.callbacks = stageCallbacks
                    it.gesturesLocked = controlsLocked
                    it.allowHorizontalSeekDrag = fullscreen || allowInlineHorizontalSeek
                    it.forceLive = forceLive
                    it.updateTransform(transform)
                },
                onRelease = { it.detach() },
                modifier = Modifier.fillMaxSize(),
            )
            underlayContent()
            TelegramPlayerOverlay(
                player = player,
                prefs = prefs,
                title = title,
                fullscreen = fullscreen,
                portraitFullscreen = portraitFullscreen,
                controlsVisible = controlsVisible,
                locked = controlsLocked,
                playbackSpeed = playbackSpeed,
                transform = transform,
                muted = volume <= 0f,
                activeSheet = activeSheet,
                canPip = false,
                options = options,
                selectedLine = selectedLine,
                chapters = emptyList(),
                currentChapterId = null,
                queuePrevious = null,
                queueNext = null,
                queueLabel = null,
                onOpenQueue = null,
                onBack = {
                    controlsLocked = false
                    transform = transform.copy(zoomScale = 1f, panX = 0f, panY = 0f)
                    fullscreen = false
                },
                onControlsVisibilityChange = { controlsVisible = it },
                onLockedChange = { controlsLocked = it },
                onPlaybackSpeedChange = { speed ->
                    playbackSpeed = speed
                    player.setPlaybackSpeed(speed)
                },
                onCycleAspectMode = {
                    val nextMode = transform.aspectMode.next()
                    transform = transform.copy(aspectMode = nextMode, zoomScale = 1f, panX = 0f, panY = 0f)
                    showTransientOverlayHud(PlayerHudState.AspectMode(nextMode))
                },
                onToggleMirror = {
                    val nextMirrored = !transform.mirrored
                    transform = transform.copy(mirrored = nextMirrored)
                    showTransientOverlayHud(PlayerHudState.Mirror(nextMirrored))
                },
                onResetZoom = {
                    transform = transform.copy(zoomScale = 1f, panX = 0f, panY = 0f)
                    showTransientOverlayHud(PlayerHudState.ZoomLevel(1f))
                },
                onToggleMute = ::mute,
                onTogglePortraitLandscape = { portraitFullscreen = !portraitFullscreen },
                onToggleFullscreen = ::toggleFullscreenAuto,
                onEnterPip = {},
                onSelectLine = onSelectLine,
                onSelectChapter = {},
                onActiveSheetChange = { activeSheet = it },
                onScrubHud = { scrub -> hudState = scrub },
                onSeekCommitted = onSeekCommitted,
                seekRipple = seekRipple,
                speedRamp = speedRamp,
                hudState = hudState,
                forceLive = forceLive,
                description = description,
            )
        }
    }

    if (fullscreen) {
        Dialog(
            onDismissRequest = {
                if (controlsLocked) {
                    controlsVisible = true
                } else {
                    transform = transform.copy(zoomScale = 1f, panX = 0f, panY = 0f)
                    fullscreen = false
                }
            },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            val dialogView = LocalView.current
            DisposableEffect(dialogView, portraitFullscreen) {
                val win = (dialogView.parent as? DialogWindowProvider)?.window
                if (win != null) {
                    val controller = WindowCompat.getInsetsController(win, dialogView)
                    controller.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    val types = if (portraitFullscreen) WindowInsetsCompat.Type.statusBars()
                    else WindowInsetsCompat.Type.systemBars()
                    controller.hide(types)
                }
                onDispose {}
            }
            val containerModifier = if (portraitFullscreen) {
                Modifier.fillMaxSize().navigationBarsPadding()
            } else {
                Modifier.fillMaxSize()
            }
            StageContent(containerModifier)
        }
    } else {
        StageContent(modifier)
    }
}
