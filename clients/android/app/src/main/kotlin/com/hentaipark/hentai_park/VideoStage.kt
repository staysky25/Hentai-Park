package com.hentaipark.hentai_park

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.media3.common.Player
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

internal enum class SeekDirection { REWIND, FORWARD }

internal data class SeekRippleState(
    val direction: SeekDirection,
    val accumulatedSeconds: Int,
    val tapXFraction: Float,
    val tapYFraction: Float,
    val nonce: Long,
)

internal data class SpeedRampState(
    val speed: Float,
    val baseSpeed: Float,
    val progress: Float,
)

internal enum class VideoAspectMode {
    FIT,
    FILL,
    STRETCH;

    fun next(): VideoAspectMode = when (this) {
        FIT -> FILL
        FILL -> STRETCH
        STRETCH -> FIT
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun toResizeMode(): Int = when (this) {
        FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    }
}

internal data class VideoTransformState(
    val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val zoomScale: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val mirrored: Boolean = false,
) {
    val isZoomed: Boolean get() = zoomScale > 1.02f
}

internal sealed interface PlayerHudState {
    data class Brightness(val percent: Int) : PlayerHudState
    data class Volume(val percent: Int) : PlayerHudState
    data class Scrub(
        val targetMs: Long,
        val deltaMs: Long,
        val durationMs: Long,
        val speedLabel: String? = null,
        val fromSeekBar: Boolean = false,
        val anchorXFraction: Float = 0.5f,
    ) : PlayerHudState
    data class AspectMode(val mode: VideoAspectMode) : PlayerHudState
    data class ZoomLevel(val scale: Float) : PlayerHudState
    data class Mirror(val mirrored: Boolean) : PlayerHudState
    data class PlayToggle(val playing: Boolean) : PlayerHudState
}

internal interface VideoStageCallbacks {
    fun onSingleTap()
    fun onSeekRipple(state: SeekRippleState?)
    fun onSpeedRamp(state: SpeedRampState?)
    fun onHud(state: PlayerHudState?)
    fun onDismissProgress(progress: Float)
    fun onDismissCommit()
    fun onTransformChanged(transform: VideoTransformState)
    fun onToggleFullscreen()
    fun onExitFullscreen()
    fun onSeekCommit() {}
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class VideoStage(
    context: Context,
    val playback: Player,
    val volume: () -> Float,
    val changeVolume: (Float) -> Unit,
    val mute: () -> Unit,
    var callbacks: VideoStageCallbacks,
    useTextureView: Boolean = true,
) : FrameLayout(context) {

    private val display: PlayerView = (if (useTextureView) {
        LayoutInflater.from(context).inflate(R.layout.offline_player, null) as PlayerView
    } else {
        PlayerView(context)
    }).apply {
        player = playback
        useController = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
    }

    var gesturesLocked: Boolean = false
    var allowHorizontalSeekDrag: Boolean = true
    var forceLive: Boolean = false

    private fun canSeek(): Boolean =
        !forceLive && !playback.isCurrentMediaItemLive && playback.isCurrentMediaItemSeekable

    private fun canBoost(): Boolean =
        !forceLive && playback.currentMediaItem != null && !playback.isCurrentMediaItemLive

    private var transformState = VideoTransformState()

    fun updateTransform(state: VideoTransformState) {
        val clamped = clampTransform(state)
        if (clamped != transformState || display.resizeMode != clamped.aspectMode.toResizeMode()) {
            transformState = clamped
            applyDisplayTransform()
        }
    }

    private fun clampTransform(state: VideoTransformState): VideoTransformState {
        val scale = state.zoomScale.coerceIn(1f, 4f)
        if (scale <= 1.02f || width <= 0 || height <= 0) {
            return if (scale <= 1.02f) state.copy(zoomScale = 1f, panX = 0f, panY = 0f)
            else state.copy(zoomScale = scale)
        }
        val maxPanX = width * (scale - 1f) * 0.5f
        val maxPanY = height * (scale - 1f) * 0.5f
        return state.copy(
            zoomScale = scale,
            panX = state.panX.coerceIn(-maxPanX, maxPanX),
            panY = state.panY.coerceIn(-maxPanY, maxPanY),
        )
    }

    private fun applyDisplayTransform() {
        val mode = transformState.aspectMode.toResizeMode()
        if (display.resizeMode != mode) {
            display.resizeMode = mode
        }
        if (width > 0 && height > 0) {
            display.pivotX = width * 0.5f
            display.pivotY = height * 0.5f
        }
        val s = transformState.zoomScale
        display.scaleX = if (transformState.mirrored) -s else s
        display.scaleY = s
        display.translationX = transformState.panX
        display.translationY = transformState.panY
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        transformState = clampTransform(transformState)
        applyDisplayTransform()
    }

    private val window = context.activity()?.window
    private val initialBrightness = window?.attributes?.screenBrightness ?: -1f
    private var requestedBrightness: Float? = null
    private var hostLifecycle: Lifecycle? = null

    private fun brightness(level: Float) {
        window?.let { w -> w.attributes = w.attributes.apply { screenBrightness = level } }
    }

    private val observer = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_STOP -> {
                endBoost()
                brightness(initialBrightness)
            }
            Lifecycle.Event.ON_START -> requestedBrightness?.let(::brightness)
            else -> Unit
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        hostLifecycle = findViewTreeLifecycleOwner()?.lifecycle
        hostLifecycle?.addObserver(observer)
    }

    override fun onDetachedFromWindow() {
        hostLifecycle?.removeObserver(observer)
        hostLifecycle = null
        clearPendingRunnables()
        endBoost()
        brightness(initialBrightness)
        super.onDetachedFromWindow()
    }

    private val density = resources.displayMetrics.density
    private val touchSlop = 12f * density
    private val doubleTapSlop = ViewConfiguration.get(context).scaledDoubleTapSlop.toFloat()

    private enum class Drag { SEEK, BRIGHTNESS, VOLUME, DISMISS, PAN }

    private var drag: Drag? = null
    private var enabledStart = false
    private var pinchActive = false
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var x0 = 0f
    private var y0 = 0f
    private var lastMoveX = 0f
    private var lastMoveY = 0f
    private var startTime = 0L
    private var startBrightness = 1f
    private var startVolume = 1f
    private var target = 0L
    private var lastTapAt = 0L
    private var tapX = 0f
    private var tapY = 0f

    private var previousSpeed: Float? = null
    private var boostAnchorX = 0f
    private var lastSpeedStep = 15

    private var accumulateDirection: SeekDirection? = null
    private var accumulatedSeconds = 0
    private var accumulateAnchorMs = 0L
    private var accumulateExpiresAt = 0L
    private var rippleNonce = 0L

    private val singleTapRunnable = Runnable {
        callbacks.onSingleTap()
    }

    private val clearRippleRunnable = Runnable {
        accumulateDirection = null
        accumulatedSeconds = 0
        callbacks.onSeekRipple(null)
    }

    private val clearHudRunnable = Runnable {
        callbacks.onHud(null)
    }

    private val boostRunnable = Runnable {
        if (enabledStart && !gesturesLocked && !pinchActive && drag == null &&
            previousSpeed == null && canBoost()
        ) {
            val base = playback.playbackParameters.speed
            previousSpeed = base
            boostAnchorX = x0
            lastSpeedStep = 15
            playback.setPlaybackSpeed(1.5f)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            callbacks.onSpeedRamp(SpeedRampState(speed = 1.5f, baseSpeed = base, progress = 0f))
        }
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (gesturesLocked) return false
                pinchActive = true
                lastFocusX = detector.focusX
                lastFocusY = detector.focusY
                removeCallbacks(boostRunnable)
                removeCallbacks(singleTapRunnable)
                removeCallbacks(clearHudRunnable)
                endBoost()
                drag = null
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (gesturesLocked) return false
                val oldScale = transformState.zoomScale
                val newScale = (oldScale * detector.scaleFactor).coerceIn(1f, 4f)
                val factor = if (oldScale > 0f) newScale / oldScale else 1f
                val fx = detector.focusX
                val fy = detector.focusY
                val cx = width * 0.5f
                val cy = height * 0.5f
                val focusDx = fx - lastFocusX
                val focusDy = fy - lastFocusY
                lastFocusX = fx
                lastFocusY = fy
                val rawPanX = transformState.panX * factor + (fx - cx) * (1f - factor) + focusDx
                val rawPanY = transformState.panY * factor + (fy - cy) * (1f - factor) + focusDy
                val updated = clampTransform(
                    transformState.copy(
                        zoomScale = newScale,
                        panX = rawPanX,
                        panY = rawPanY,
                    ),
                )
                transformState = updated
                applyDisplayTransform()
                callbacks.onTransformChanged(updated)
                removeCallbacks(clearHudRunnable)
                callbacks.onHud(PlayerHudState.ZoomLevel(updated.zoomScale))
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                finishPinchGesture()
            }
        },
    )

    private fun finishPinchGesture() {
        if (transformState.zoomScale <= 1.04f) {
            if (transformState.zoomScale != 1f || transformState.panX != 0f || transformState.panY != 0f) {
                transformState = transformState.copy(zoomScale = 1f, panX = 0f, panY = 0f)
                applyDisplayTransform()
                callbacks.onTransformChanged(transformState)
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            showTransientHud(PlayerHudState.ZoomLevel(1f))
        } else {
            removeCallbacks(clearHudRunnable)
            postDelayed(clearHudRunnable, 750L)
        }
    }

    init {
        clipChildren = true
        clipToPadding = true
        addView(display, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun clearPendingRunnables() {
        removeCallbacks(singleTapRunnable)
        removeCallbacks(clearRippleRunnable)
        removeCallbacks(clearHudRunnable)
        removeCallbacks(boostRunnable)
    }

    private fun showTransientHud(hud: PlayerHudState, delayMs: Long = 750L) {
        removeCallbacks(clearHudRunnable)
        callbacks.onHud(hud)
        postDelayed(clearHudRunnable, delayMs)
    }

    private fun endBoost(): Boolean {
        removeCallbacks(boostRunnable)
        val original = previousSpeed ?: return false
        previousSpeed = null
        playback.setPlaybackSpeed(original)
        callbacks.onSpeedRamp(null)
        return true
    }

    private fun triggerSeekStep(direction: SeekDirection, tapXFrac: Float, tapYFrac: Float, resetAccumulator: Boolean) {
        if (!canSeek()) return
        val duration = playback.duration.coerceAtLeast(0L)
        val basePos = if (resetAccumulator || accumulateDirection != direction) {
            accumulatedSeconds = 0
            playback.currentPosition.coerceAtLeast(0L)
        } else {
            accumulateAnchorMs
        }
        val nextSeconds = accumulatedSeconds + 15
        val signedDeltaMs = (if (direction == SeekDirection.FORWARD) 1L else -1L) * nextSeconds * 1000L
        val targetPos = (basePos + signedDeltaMs).coerceIn(0L, duration)
        accumulateDirection = direction
        accumulatedSeconds = nextSeconds
        accumulateAnchorMs = basePos
        accumulateExpiresAt = android.os.SystemClock.uptimeMillis() + ACCUMULATE_WINDOW_MS
        playback.seekTo(targetPos)
        callbacks.onSeekCommit()
        rippleNonce++
        callbacks.onSeekRipple(
            SeekRippleState(
                direction = direction,
                accumulatedSeconds = nextSeconds,
                tapXFraction = tapXFrac,
                tapYFraction = tapYFrac,
                nonce = rippleNonce,
            ),
        )
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        removeCallbacks(clearRippleRunnable)
        postDelayed(clearRippleRunnable, ACCUMULATE_WINDOW_MS)
    }

    private fun toggleDoubleTapZoom(tapX: Float, tapY: Float) {
        val next = if (transformState.isZoomed) {
            transformState.copy(zoomScale = 1f, panX = 0f, panY = 0f)
        } else {
            val targetScale = 2f
            val rawPanX = (width * 0.5f - tapX) * (targetScale - 1f)
            val rawPanY = (height * 0.5f - tapY) * (targetScale - 1f)
            clampTransform(
                transformState.copy(
                    zoomScale = targetScale,
                    panX = rawPanX,
                    panY = rawPanY,
                ),
            )
        }
        transformState = next
        applyDisplayTransform()
        callbacks.onTransformChanged(next)
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        showTransientHud(PlayerHudState.ZoomLevel(next.zoomScale), 750L)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            enabledStart = false
            pinchActive = false
            endBoost()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!event.hasNoModifiers()) return super.dispatchKeyEvent(event)
        val keyCode = event.keyCode
        if (gesturesLocked) {
            if (keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                callbacks.onSingleTap()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        when (keyCode) {
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_K -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    val willPlay = !playback.playWhenReady
                    if (willPlay) playback.play() else playback.pause()
                    showTransientHud(PlayerHudState.PlayToggle(willPlay), 650L)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (canSeek()) {
                        val dir = if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) SeekDirection.FORWARD else SeekDirection.REWIND
                        val withinWindow = android.os.SystemClock.uptimeMillis() <= accumulateExpiresAt && accumulateDirection == dir
                        triggerSeekStep(dir, if (dir == SeekDirection.FORWARD) 0.8f else 0.2f, 0.5f, !withinWindow)
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val delta = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) 0.05f else -0.05f
                    val next = (volume() + delta).coerceIn(0f, 1f)
                    changeVolume(next)
                    showTransientHud(PlayerHudState.Volume((next * 100f).roundToInt()))
                }
                return true
            }
            KeyEvent.KEYCODE_M -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    mute()
                    showTransientHud(PlayerHudState.Volume((volume() * 100f).roundToInt()))
                }
                return true
            }
            KeyEvent.KEYCODE_F -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    callbacks.onToggleFullscreen()
                }
                return true
            }
            KeyEvent.KEYCODE_ESCAPE -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    callbacks.onExitFullscreen()
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (event.pointerCount > 1) {
            if (!gesturesLocked) {
                pinchActive = true
                enabledStart = false
                removeCallbacks(boostRunnable)
                removeCallbacks(singleTapRunnable)
                endBoost()
                drag = null
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                pinchActive = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            return true
        }
        if (pinchActive) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                pinchActive = false
                finishPinchGesture()
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x0 = event.x
                y0 = event.y
                lastMoveX = event.x
                lastMoveY = event.y
                drag = null
                enabledStart = y0 >= 16f * density && y0 < height - 24f * density
                startTime = playback.currentPosition.coerceAtLeast(0L)
                target = startTime
                startVolume = volume()
                startBrightness = window?.attributes?.screenBrightness?.takeIf { it >= 0f }
                    ?: (Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
                if (enabledStart && !gesturesLocked) {
                    postDelayed(boostRunnable, LONG_PRESS_SPEED_TIMEOUT_MS)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (gesturesLocked) return true
                if (enabledStart && width > 0 && height > 0) {
                    val base = previousSpeed
                    if (base != null) {
                        val dx = event.x - boostAnchorX
                        val progress = (dx / (120f * density)).coerceIn(0f, 1f)
                        val step = 15 + (progress * 10f).roundToInt()
                        val nextSpeed = step / 10f
                        if (step != lastSpeedStep) {
                            lastSpeedStep = step
                            playback.setPlaybackSpeed(nextSpeed)
                            if (step == 15 || step == 20 || step == 25) {
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            callbacks.onSpeedRamp(SpeedRampState(speed = nextSpeed, baseSpeed = base, progress = progress))
                        } else {
                            callbacks.onSpeedRamp(SpeedRampState(speed = nextSpeed, baseSpeed = base, progress = progress))
                        }
                        return true
                    }

                    val dx = event.x - x0
                    val dy = event.y - y0
                    val stepDx = event.x - lastMoveX
                    val stepDy = event.y - lastMoveY
                    lastMoveX = event.x
                    lastMoveY = event.y
                    if (drag == null && hypot(dx, dy) >= touchSlop) {
                        removeCallbacks(boostRunnable)
                        removeCallbacks(singleTapRunnable)
                        drag = when {
                            transformState.isZoomed -> Drag.PAN
                            allowHorizontalSeekDrag && abs(dx) > abs(dy) && canSeek() -> Drag.SEEK
                            abs(dy) >= abs(dx) && x0 < width / 3f -> Drag.BRIGHTNESS
                            abs(dy) >= abs(dx) && x0 > width * 2f / 3f -> Drag.VOLUME
                            abs(dy) >= abs(dx) && dy > 0f -> Drag.DISMISS
                            else -> null
                        }
                        if (drag != null) {
                            lastTapAt = 0L
                            parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }

                    when (drag) {
                        Drag.PAN -> {
                            val updated = clampTransform(
                                transformState.copy(
                                    panX = transformState.panX + stepDx,
                                    panY = transformState.panY + stepDy,
                                ),
                            )
                            transformState = updated
                            applyDisplayTransform()
                            callbacks.onTransformChanged(updated)
                        }
                        Drag.SEEK -> {
                            removeCallbacks(clearHudRunnable)
                            val duration = playback.duration.coerceAtLeast(0L)
                            target = (startTime + dx.toDouble() / width * minOf(duration, 120_000L))
                                .roundToLong()
                                .coerceIn(0L, duration)
                            callbacks.onHud(PlayerHudState.Scrub(target, target - startTime, duration))
                        }
                        Drag.BRIGHTNESS -> {
                            removeCallbacks(clearHudRunnable)
                            val level = (startBrightness - dy / height).coerceIn(0f, 1f)
                            requestedBrightness = level
                            brightness(level)
                            callbacks.onHud(PlayerHudState.Brightness((level * 100f).roundToInt()))
                        }
                        Drag.VOLUME -> {
                            removeCallbacks(clearHudRunnable)
                            val level = (startVolume - dy / height).coerceIn(0f, 1f)
                            changeVolume(level)
                            callbacks.onHud(PlayerHudState.Volume((level * 100f).roundToInt()))
                        }
                        Drag.DISMISS -> {
                            val progress = (dy / (140f * density)).coerceIn(0f, 1f)
                            callbacks.onDismissProgress(progress)
                        }
                        null -> Unit
                    }
                    return true
                }
            }

            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                if (endBoost()) {
                    return true
                }
                val activeDrag = drag
                if (activeDrag != null) {
                    drag = null
                    parent?.requestDisallowInterceptTouchEvent(false)
                    when (activeDrag) {
                        Drag.SEEK -> {
                            if (event.actionMasked == MotionEvent.ACTION_UP) {
                                playback.seekTo(target)
                                callbacks.onSeekCommit()
                            }
                            callbacks.onHud(null)
                        }
                        Drag.BRIGHTNESS, Drag.VOLUME -> {
                            postDelayed(clearHudRunnable, 650L)
                        }
                        Drag.DISMISS -> {
                            val dy = event.y - y0
                            if (event.actionMasked == MotionEvent.ACTION_UP && dy >= 96f * density) {
                                callbacks.onDismissProgress(0f)
                                callbacks.onDismissCommit()
                            } else {
                                callbacks.onDismissProgress(0f)
                            }
                        }
                        Drag.PAN -> Unit
                    }
                    return true
                }

                removeCallbacks(boostRunnable)
                if (enabledStart && event.actionMasked == MotionEvent.ACTION_UP && hypot(event.x - x0, event.y - y0) < touchSlop) {
                    if (gesturesLocked) {
                        callbacks.onSingleTap()
                        return true
                    }

                    val w = width.coerceAtLeast(1)
                    val h = height.coerceAtLeast(1)
                    val xFrac = (x0 / w).coerceIn(0f, 1f)
                    val yFrac = (y0 / h).coerceIn(0f, 1f)
                    val tapZoneDirection = when {
                        xFrac <= 0.35f -> SeekDirection.REWIND
                        xFrac >= 0.65f -> SeekDirection.FORWARD
                        else -> null
                    }

                    val now = event.eventTime
                    if (android.os.SystemClock.uptimeMillis() <= accumulateExpiresAt &&
                        tapZoneDirection != null && tapZoneDirection == accumulateDirection &&
                        canSeek()
                    ) {
                        removeCallbacks(singleTapRunnable)
                        lastTapAt = 0L
                        triggerSeekStep(tapZoneDirection, xFrac, yFrac, resetAccumulator = false)
                        return true
                    }

                    val elapsed = now - lastTapAt
                    if (elapsed in 1..DOUBLE_TAP_TIMEOUT_MS && hypot(x0 - tapX, y0 - tapY) < doubleTapSlop) {
                        removeCallbacks(singleTapRunnable)
                        lastTapAt = 0L
                        when {
                            tapZoneDirection != null && canSeek() -> {
                                triggerSeekStep(tapZoneDirection, xFrac, yFrac, resetAccumulator = true)
                            }
                            else -> {
                                toggleDoubleTapZoom(x0, y0)
                            }
                        }
                        return true
                    }

                    lastTapAt = now
                    tapX = x0
                    tapY = y0
                    removeCallbacks(singleTapRunnable)
                    postDelayed(singleTapRunnable, DOUBLE_TAP_TIMEOUT_MS)
                    return true
                }
            }
        }
        return true
    }

    fun detach() {
        clearPendingRunnables()
        endBoost()
        display.player = null
        window?.let { w ->
            val params = w.attributes
            params.screenBrightness = initialBrightness
            w.attributes = params
        }
    }

    private companion object {
        const val DOUBLE_TAP_TIMEOUT_MS = 220L
        const val ACCUMULATE_WINDOW_MS = 700L
        const val LONG_PRESS_SPEED_TIMEOUT_MS = 320L
    }
}
