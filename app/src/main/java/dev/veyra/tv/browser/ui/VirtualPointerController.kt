package dev.veyra.tv.browser.ui

import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.webkit.WebView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.ScrollView
import dev.veyra.tv.browser.R

/**
 * High-Performance Pixel-Accurate TV Virtual Pointer Controller.
 * Engineered for silky 60fps/120fps fluid cursor motion on television hardware:
 * - Pixel-accurate hotspot targeting locked precisely to the apex tip of the cursor
 * - Progressive acceleration curve: micro-pixel precision (5.5dp) on single taps, ramping to 50dp on hold
 * - Hardware-accelerated continuous interpolation (no coordinate jumps or teleportation)
 * - Dynamic organic tilt animation (-7° to +7°) during horizontal movement
 * - Tactile press spring-animation and anchored hover scaling
 * - Universal hit-testing across Native UI (Home & Toolbar) and WebView HTML elements
 */
class VirtualPointerController(
    private val cursorView: ImageView,
    private val webViewProvider: () -> WebView?,
    private val container: ViewGroup,
    private val toolbarProvider: () -> ViewGroup?,
    private val homeScrollProvider: () -> ScrollView? = { null },
    private val horizontalShelvesProvider: () -> List<HorizontalScrollView> = { emptyList() },
    private val fullscreenTargetProvider: () -> View? = { null }
) {
    var isPointerModeActive: Boolean = false
        private set

    var onTopEdgeDwellReveal: (() -> Unit)? = null
    var onWebClick: (() -> Unit)? = null
    private var isTopEdgeDwellScheduled: Boolean = false
    private var isHiddenForOverlay: Boolean = false
    private var pendingCenterRunnable: Runnable? = null
    private val topEdgeDwellRunnable = Runnable {
        isTopEdgeDwellScheduled = false
        if (isPointerModeActive && !isHiddenForOverlay && cursorY <= 0f) {
            onTopEdgeDwellReveal?.invoke()
        }
    }
    var onPointerAutoHidden: (() -> Unit)? = null

    private var cursorX: Float = 0f
    private var cursorY: Float = 0f

    private val density: Float
        get() = cursorView.resources.displayMetrics.density

    // Hotspot is locked directly to the apex point of ic_tv_pointer.xml (5/24*44dp X, 3/24*44dp Y)
    private val tipOffsetX: Float
        get() = (5f / 24f * 44f) * density
    private val tipOffsetY: Float
        get() = (3f / 24f * 44f) * density

    private val handler = Handler(Looper.getMainLooper())
    private var isHoveringClickable: Boolean = false
    private var isCheckingHover: Boolean = false
    private var isFullscreenMode: Boolean = false

    private val fullscreenAutoHideRunnable = Runnable {
        if (isFullscreenMode && isPointerModeActive) {
            cursorView.animate()
                .alpha(0f)
                .setDuration(200L)
                .withEndAction {
                    if (isFullscreenMode) {
                        cursorView.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    private val inactivityAutoHideRunnable = Runnable {
        if (isPointerModeActive && cursorView.visibility == View.VISIBLE) {
            cursorView.animate()
                .alpha(0f)
                .setDuration(200L)
                .withEndAction {
                    if (isPointerModeActive) {
                        cursorView.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    private fun scheduleInactivityAutoHide() {
        handler.removeCallbacks(inactivityAutoHideRunnable)
        if (isPointerModeActive) {
            handler.postDelayed(inactivityAutoHideRunnable, 5_000L)
        }
    }

    private fun scheduleFullscreenAutoHide() {
        handler.removeCallbacks(fullscreenAutoHideRunnable)
        if (isFullscreenMode && isPointerModeActive) {
            handler.postDelayed(fullscreenAutoHideRunnable, 3000L)
        }
    }

    private fun wakeCursor() {
        if (!isPointerModeActive || isHiddenForOverlay) return
        handler.removeCallbacks(fullscreenAutoHideRunnable)
        handler.removeCallbacks(inactivityAutoHideRunnable)
        cursorView.animate().cancel()
        cursorView.alpha = 1f
        if (cursorView.visibility != View.VISIBLE) {
            cursorView.visibility = View.VISIBLE
        }
        cursorView.bringToFront()
        scheduleFullscreenAutoHide()
        scheduleInactivityAutoHide()
    }

    fun setFullscreenMode(fullscreen: Boolean) {
        isFullscreenMode = fullscreen
        handler.removeCallbacks(fullscreenAutoHideRunnable)
        if (isHiddenForOverlay) return
        if (fullscreen) {
            if (isPointerModeActive) {
                cursorView.animate().cancel()
                cursorView.alpha = 1f
                cursorView.visibility = View.VISIBLE
                cursorView.bringToFront()
                scheduleFullscreenAutoHide()
            }
        } else {
            if (isPointerModeActive) {
                cursorView.animate().cancel()
                cursorView.alpha = 1f
                cursorView.visibility = View.VISIBLE
                cursorView.bringToFront()
            }
        }
    }

    private val decelerateInterpolator = DecelerateInterpolator(1.4f)
    private val resetRotationRunnable = Runnable {
        cursorView.animate()
            .rotation(0f)
            .setDuration(120L)
            .setInterpolator(decelerateInterpolator)
            .start()
    }

    private val hoverDebounceRunnable = Runnable {
        checkHoverTargetInternal()
    }

    /**
     * Pre-compiled hover hit-test JS template.
     * Uses %1$s and %2$s as placeholders for cssX and cssY — avoids allocating a new multi-line
     * string on every 200ms hover tick. String.format() is cheap; building a new trimIndent() block is not.
     */
    private val HOVER_JS_TEMPLATE = """
        (function() {
            try {
                function isClickable(node) {
                    if (!node || node === document.body || node === document.documentElement) return false;
                    var s = window.getComputedStyle(node);
                    if (s && (s.cursor === 'pointer' || s.cursor === 'grab')) return true;
                    return node.closest('a, button, input, select, textarea, [role="button"], [role="link"], [onclick], [tabindex], [role="slider"], [class*="slider"], [class*="volume"], [aria-label*="volume" i], ytd-thumbnail, ytd-rich-item-renderer, .yt-simple-endpoint') !== null;
                }
                var el1 = document.elementFromPoint(%1${"$"}s, %2${"$"}s);
                if (isClickable(el1)) return 'true';
                var dpr = window.devicePixelRatio || 1;
                if (dpr !== 1) {
                    var el2 = document.elementFromPoint(%1${"$"}s / dpr, %2${"$"}s / dpr);
                    if (isClickable(el2)) return 'true';
                }
                return 'false';
            } catch(e) {
                return 'false';
            }
        })();
    """.trimIndent()

    fun initialize() {
        cursorView.isClickable = false
        cursorView.isFocusable = false
        cursorView.setImageResource(R.drawable.ic_tv_pointer)

        // Anchor scale and rotation pivot directly at the arrow apex tip
        cursorView.pivotX = tipOffsetX
        cursorView.pivotY = tipOffsetY

        // Remote Focus Mode is active by default on app launch so TV remotes navigate naturally
        setPointerMode(false)
    }

    fun togglePointerMode(): Boolean {
        setPointerMode(!isPointerModeActive)
        return isPointerModeActive
    }

    /**
     * Returns the cursor tip's current CSS pixel coordinates inside [targetView],
     * or null if the view is not visible or laid out.
     */
    fun getTipCssCoordinates(targetView: View): Pair<Float, Float>? {
        if (!targetView.isShown || targetView.width <= 0 || targetView.height <= 0) return null
        val loc = IntArray(2)
        targetView.getLocationOnScreen(loc)
        val localX = (cursorX + tipOffsetX - loc[0]).coerceIn(0f, targetView.width.toFloat())
        val localY = (cursorY + tipOffsetY - loc[1]).coerceIn(0f, targetView.height.toFloat())
        val d = density.takeIf { it > 0f } ?: 1f
        return (localX / d) to (localY / d)
    }

    private fun cancelPendingCenter() {
        pendingCenterRunnable?.let { container.removeCallbacks(it) }
        pendingCenterRunnable = null
    }

    private fun centerCursorPosition() {
        val w = container.width.toFloat()
        val h = container.height.toFloat()
        cursorX = if (w > 0) (w / 2f) - tipOffsetX else 960f
        cursorY = if (h > 0) (h / 2f) - tipOffsetY else 540f
    }

    fun setPointerMode(active: Boolean) {
        isPointerModeActive = active
        cancelPendingCenter()
        if (active) {
            isHiddenForOverlay = false
            // Center the cursor initially if not already placed
            if (cursorX <= 0f && cursorY <= 0f) {
                val r = Runnable {
                    pendingCenterRunnable = null
                    if (!isPointerModeActive || isHiddenForOverlay) return@Runnable
                    centerCursorPosition()
                    cursorView.x = cursorX
                    cursorView.y = cursorY
                    cursorView.alpha = 0f
                    cursorView.visibility = View.VISIBLE
                    cursorView.bringToFront()
                    cursorView.animate().alpha(1f).setDuration(150L).start()
                    scheduleHoverCheck()
                    scheduleFullscreenAutoHide()
                    scheduleInactivityAutoHide()
                }
                pendingCenterRunnable = r
                container.post(r)
            } else {
                cursorView.x = cursorX
                cursorView.y = cursorY
                cursorView.alpha = 1f
                cursorView.visibility = View.VISIBLE
                cursorView.bringToFront()
                scheduleHoverCheck()
                scheduleFullscreenAutoHide()
                scheduleInactivityAutoHide()
            }
        } else {
            isHiddenForOverlay = false
            cursorView.animate().cancel()
            cursorView.visibility = View.GONE
            handler.removeCallbacks(hoverDebounceRunnable)
            handler.removeCallbacks(resetRotationRunnable)
            handler.removeCallbacks(fullscreenAutoHideRunnable)
            handler.removeCallbacks(inactivityAutoHideRunnable)
            cancelTopEdgeDwell()
        }
    }

    private fun canTargetScrollUp(): Boolean {
        val targetWebView = webViewProvider()
        if (targetWebView != null && targetWebView.isShown) {
            return targetWebView.canScrollVertically(-1) || targetWebView.scrollY > 0
        }
        val homeScroll = homeScrollProvider()
        return homeScroll != null && homeScroll.isShown && homeScroll.canScrollVertically(-1)
    }

    private fun scheduleTopEdgeDwell() {
        if (!isTopEdgeDwellScheduled) {
            isTopEdgeDwellScheduled = true
            handler.postDelayed(topEdgeDwellRunnable, TOP_EDGE_DWELL_MS)
        }
    }

    fun cancelTopEdgeDwell() {
        if (isTopEdgeDwellScheduled) {
            isTopEdgeDwellScheduled = false
            handler.removeCallbacks(topEdgeDwellRunnable)
        }
    }

    fun hideCursorForOverlay() {
        isHiddenForOverlay = true
        cancelPendingCenter()
        cancelTopEdgeDwell()
        cursorView.animate().cancel()
        cursorView.visibility = View.GONE
        handler.removeCallbacks(hoverDebounceRunnable)
        handler.removeCallbacks(resetRotationRunnable)
        handler.removeCallbacks(fullscreenAutoHideRunnable)
        handler.removeCallbacks(inactivityAutoHideRunnable)
    }

    fun restoreCursorAfterOverlay(nudgeY: Float = 24f) {
        isHiddenForOverlay = false
        if (!isPointerModeActive) return
        if (cursorX <= 0f && cursorY <= 0f) {
            centerCursorPosition()
        } else {
            val maxY = (container.height - cursorView.height).toFloat().coerceAtLeast(0f)
            cursorY = cursorY.coerceAtLeast(nudgeY).coerceAtMost(maxY)
        }
        cursorView.x = cursorX
        cursorView.y = cursorY
        cursorView.alpha = 1f
        cursorView.visibility = View.VISIBLE
        cursorView.bringToFront()
        scheduleHoverCheck()
        scheduleFullscreenAutoHide()
        scheduleInactivityAutoHide()
    }

    /**
     * Translates TV remote D-pad presses into smooth, pixel-accurate on-screen cursor motion.
     * Acceleration curve:
     * - Repeat 0 (single tap): 5.5dp (~11px) micro-step for exact single-pixel targeting
     * - Repeat 1-3: 12dp smooth ramp-up
     * - Repeat 4-7: 22dp cruising speed
     * - Repeat 8-14: 36dp fast screen coverage
     * - Repeat >= 15: 50dp high-speed 4K TV traversal
     */
    fun handleKeyEvent(rawEvent: KeyEvent): Boolean {
        if (!isPointerModeActive) return false
        val event = TvKeyTranslator.translate(rawEvent)

        if (event.action == KeyEvent.ACTION_DOWN) {
            wakeCursor()
            val maxX = (container.width - cursorView.width).toFloat().coerceAtLeast(0f)
            val maxY = (container.height - cursorView.height).toFloat().coerceAtLeast(0f)

            val stepDp = when {
                event.repeatCount == 0 -> 5.5f   // Micro-pixel precision on tap
                event.repeatCount in 1..3 -> 12f // Gentle pickup
                event.repeatCount in 4..7 -> 22f // Cruising
                event.repeatCount in 8..14 -> 36f// Fast
                else -> 50f                      // Maximum sprint
            }
            val step = stepDp * density

            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    val wasAtTop = cursorY <= 0f
                    cursorY = (cursorY - step).coerceIn(0f, maxY)
                    animateCursorMotion(cursorX, cursorY, tiltAngle = 0f)
                    if (cursorY <= 0f) {
                        val atScrollTop = !canTargetScrollUp()
                        if ((wasAtTop && event.repeatCount == 0 && atScrollTop) ||
                            (event.isLongPress && atScrollTop)
                        ) {
                            cancelTopEdgeDwell()
                            onTopEdgeDwellReveal?.invoke()
                            return true
                        }
                        scheduleTopEdgeDwell()
                    } else {
                        cancelTopEdgeDwell()
                    }

                    // Edge scroll assist at page top
                    if (cursorY <= 28f * density) {
                        val targetWebView = webViewProvider()
                        if (targetWebView != null && targetWebView.isShown) {
                            val scrollAmount = (step * 3.5f).toInt().coerceAtLeast(40)
                            scrollWebView(0, -scrollAmount, targetWebView)
                        } else {
                            val homeScroll = homeScrollProvider()
                            if (homeScroll != null && homeScroll.isShown && homeScroll.canScrollVertically(-1)) {
                                val scrollAmount = (step * 3.5f).toInt().coerceAtLeast(35)
                                homeScroll.smoothScrollBy(0, -scrollAmount)
                            }
                        }
                    }
                    if (event.repeatCount == 0) scheduleHoverCheck() else handler.removeCallbacks(hoverDebounceRunnable)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    cancelTopEdgeDwell()
                    cursorY = (cursorY + step).coerceIn(0f, maxY)
                    animateCursorMotion(cursorX, cursorY, tiltAngle = 0f)

                    // Edge scroll assist at page bottom
                    if (cursorY >= maxY - (28f * density)) {
                        val targetWebView = webViewProvider()
                        if (targetWebView != null && targetWebView.isShown) {
                            val scrollAmount = (step * 3.5f).toInt().coerceAtLeast(40)
                            scrollWebView(0, scrollAmount, targetWebView)
                        } else {
                            val homeScroll = homeScrollProvider()
                            if (homeScroll != null && homeScroll.isShown && homeScroll.canScrollVertically(1)) {
                                val scrollAmount = (step * 3.5f).toInt().coerceAtLeast(35)
                                homeScroll.smoothScrollBy(0, scrollAmount)
                            }
                        }
                    }
                    if (event.repeatCount == 0) scheduleHoverCheck() else handler.removeCallbacks(hoverDebounceRunnable)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    cancelTopEdgeDwell()
                    cursorX = (cursorX - step).coerceIn(0f, maxX)
                    animateCursorMotion(cursorX, cursorY, tiltAngle = -7f)
                    val targetWebView = webViewProvider()
                    if (targetWebView != null && targetWebView.isShown) {
                        if (cursorX <= 28f * density) {
                            val scrollAmount = (step * 3.5f).toInt().coerceAtLeast(40)
                            scrollWebView(-scrollAmount, 0, targetWebView)
                        }
                    } else {
                        checkAndScrollHorizontalShelf(isRight = false, step = step)
                    }
                    if (event.repeatCount == 0) scheduleHoverCheck() else handler.removeCallbacks(hoverDebounceRunnable)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    cancelTopEdgeDwell()
                    cursorX = (cursorX + step).coerceIn(0f, maxX)
                    animateCursorMotion(cursorX, cursorY, tiltAngle = 7f)
                    val targetWebView = webViewProvider()
                    if (targetWebView != null && targetWebView.isShown) {
                        if (cursorX >= maxX - (28f * density)) {
                            val scrollAmount = (step * 3.5f).toInt().coerceAtLeast(40)
                            scrollWebView(scrollAmount, 0, targetWebView)
                        }
                    } else {
                        checkAndScrollHorizontalShelf(isRight = true, step = step)
                    }
                    if (event.repeatCount == 0) scheduleHoverCheck() else handler.removeCallbacks(hoverDebounceRunnable)
                    return true
                }
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    val targetWebView = webViewProvider()
                    if (targetWebView != null && targetWebView.isShown) {
                        val scrollAmount = (targetWebView.height * 0.75f).toInt().coerceAtLeast(300)
                        scrollWebView(0, scrollAmount, targetWebView)
                        scheduleHoverCheck()
                        return true
                    } else {
                        val homeScroll = homeScrollProvider()
                        if (homeScroll != null && homeScroll.isShown && homeScroll.canScrollVertically(1)) {
                            homeScroll.pageScroll(View.FOCUS_DOWN)
                            scheduleHoverCheck()
                            return true
                        }
                    }
                }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    val targetWebView = webViewProvider()
                    if (targetWebView != null && targetWebView.isShown) {
                        val scrollAmount = (targetWebView.height * 0.75f).toInt().coerceAtLeast(300)
                        scrollWebView(0, -scrollAmount, targetWebView)
                        scheduleHoverCheck()
                        return true
                    } else {
                        val homeScroll = homeScrollProvider()
                        if (homeScroll != null && homeScroll.isShown && homeScroll.canScrollVertically(-1)) {
                            homeScroll.pageScroll(View.FOCUS_UP)
                            scheduleHoverCheck()
                            return true
                        }
                    }
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.repeatCount == 0) {
                        performClickAtCursor()
                    }
                    return true
                }
            }
        } else if (event.action == KeyEvent.ACTION_UP) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                        cancelTopEdgeDwell()
                    }
                    scheduleRotationReset()
                    scheduleHoverCheck(delayMs = 60L)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Smooth hardware-accelerated position interpolation (50ms duration matching D-pad repeat).
     */
    private fun animateCursorMotion(targetX: Float, targetY: Float, tiltAngle: Float) {
        cursorView.animate()
            .x(targetX)
            .y(targetY)
            .setDuration(50L)
            .setInterpolator(decelerateInterpolator)
            .start()

        if (tiltAngle != 0f) {
            cursorView.animate()
                .rotation(tiltAngle)
                .setDuration(70L)
                .start()
            handler.removeCallbacks(resetRotationRunnable)
            handler.postDelayed(resetRotationRunnable, 140L)
        }

        // Dispatch continuous hover movement to WebView so video cards, previews, and hover styles respond
        val targetWebView = webViewProvider()
        if (targetWebView != null && targetWebView.isShown) {
            val loc = IntArray(2)
            targetWebView.getLocationOnScreen(loc)
            val lx = (targetX + tipOffsetX - loc[0]).coerceIn(0f, targetWebView.width.toFloat())
            val ly = (targetY + tipOffsetY - loc[1]).coerceIn(0f, targetWebView.height.toFloat())
            dispatchHoverToWebView(targetWebView, lx, ly)
        }
    }

    private fun dispatchHoverToWebView(webView: WebView, localX: Float, localY: Float) {
        try {
            val now = SystemClock.uptimeMillis()
            val props = arrayOf(MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            })
            val coords = arrayOf(MotionEvent.PointerCoords().apply {
                x = localX
                y = localY
            })
            val hoverEvent = MotionEvent.obtain(
                now, now,
                MotionEvent.ACTION_HOVER_MOVE,
                1, props, coords,
                0, 0, 1.0f, 1.0f,
                0, 0,
                InputDevice.SOURCE_MOUSE,
                0
            )
            webView.dispatchGenericMotionEvent(hoverEvent)
            hoverEvent.recycle()
        } catch (_: Exception) {}
    }

    private fun scheduleRotationReset() {
        handler.removeCallbacks(resetRotationRunnable)
        handler.postDelayed(resetRotationRunnable, 60L)
    }

    /**
     * Smoothly scrolls the active WebView horizontally and/or vertically using native
     * compositor-driven mouse wheel MotionEvents at the cursor apex point.
     * Prevents UI thread blocking and avoids V8 JavaScript execution during high-frequency scrolling.
     */
    private fun scrollWebView(dx: Int, dy: Int, webView: WebView) {
        if (dx == 0 && dy == 0) return

        // 1. Native View scroll
        webView.scrollBy(dx, dy)

        // 2. Synthesize mouse wheel ACTION_SCROLL event at cursor tip for Chromium compositor thread
        try {
            val now = SystemClock.uptimeMillis()
            val webLoc = IntArray(2)
            webView.getLocationOnScreen(webLoc)
            val localX = (cursorX + tipOffsetX - webLoc[0]).coerceIn(0f, webView.width.toFloat())
            val localY = (cursorY + tipOffsetY - webLoc[1]).coerceIn(0f, webView.height.toFloat())

            val props = arrayOf(MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            })
            val coords = arrayOf(MotionEvent.PointerCoords().apply {
                x = localX
                y = localY
                setAxisValue(MotionEvent.AXIS_VSCROLL, if (dy > 0) -1f else if (dy < 0) 1f else 0f)
                setAxisValue(MotionEvent.AXIS_HSCROLL, if (dx > 0) 1f else if (dx < 0) -1f else 0f)
            })

            val scrollEvent = MotionEvent.obtain(
                now, now,
                MotionEvent.ACTION_SCROLL,
                1, props, coords,
                0, 0, 1.0f, 1.0f,
                0, 0,
                InputDevice.SOURCE_MOUSE,
                0
            )
            webView.dispatchGenericMotionEvent(scrollEvent)
            scrollEvent.recycle()
        } catch (_: Exception) {}
    }

    private fun checkAndScrollHorizontalShelf(isRight: Boolean, step: Float) {
        val shelves = horizontalShelvesProvider()
        if (shelves.isEmpty()) return
        val targetX = cursorX + tipOffsetX
        val targetY = cursorY + tipOffsetY

        for (shelf in shelves) {
            if (!shelf.isShown) continue
            val loc = IntArray(2)
            shelf.getLocationOnScreen(loc)
            val shelfTop = loc[1].toFloat()
            val shelfBottom = shelfTop + shelf.height
            if (targetY in shelfTop..shelfBottom) {
                val scrollAmount = (step * 3.5f).toInt().coerceAtLeast(35)
                val shelfLeft = loc[0].toFloat()
                val shelfRight = shelfLeft + shelf.width
                val edgeThreshold = 60f * density
                if (isRight && targetX >= shelfRight - edgeThreshold) {
                    if (shelf.canScrollHorizontally(1)) {
                        shelf.smoothScrollBy(scrollAmount, 0)
                    }
                } else if (!isRight && targetX <= shelfLeft + edgeThreshold) {
                    if (shelf.canScrollHorizontally(-1)) {
                        shelf.smoothScrollBy(-scrollAmount, 0)
                    }
                }
                break
            }
        }
    }

    /**
     * Executes 100% deterministic pixel-accurate clicks at the exact cursor apex point:
     * 1. Hit-test native top navigation toolbar if open.
     * 2. Hit-test active WebView web content (dispatches native touch events).
     * 3. Hit-test native views on the Home dashboard or modals.
     */
    private fun performClickAtCursor() {
        dev.veyra.tv.browser.engine.RedirectGuard.recordUserGesture()
        onWebClick?.invoke()
        val downTime = SystemClock.uptimeMillis()
        val targetX = cursorX + tipOffsetX
        val targetY = cursorY + tipOffsetY

        // Tactile spring press feedback anchored at tip
        cursorView.animate()
            .scaleX(0.88f)
            .scaleY(0.88f)
            .setDuration(45L)
            .withEndAction {
                val targetScale = if (isHoveringClickable) 1.06f else 1.0f
                cursorView.animate()
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .setDuration(90L)
                    .setInterpolator(OvershootInterpolator(1.15f))
                    .start()
            }.start()

        // 1. Check if clicking inside native top toolbar
        val toolbar = toolbarProvider()
        if (toolbar != null && toolbar.isShown) {
            val toolbarLoc = IntArray(2)
            toolbar.getLocationOnScreen(toolbarLoc)
            val toolbarLeft = toolbarLoc[0].toFloat()
            val toolbarTop = toolbarLoc[1].toFloat()
            val toolbarRight = toolbarLeft + toolbar.width
            val toolbarBottom = toolbarTop + toolbar.height

            if (targetY in toolbarTop..toolbarBottom && targetX in toolbarLeft..toolbarRight) {
                for (i in 0 until toolbar.childCount) {
                    val child = toolbar.getChildAt(i)
                    if (child.isShown && (child.isClickable || child.isFocusable)) {
                        val childLoc = IntArray(2)
                        child.getLocationOnScreen(childLoc)
                        val r = RectF(
                            childLoc[0].toFloat(),
                            toolbarTop,
                            (childLoc[0] + child.width).toFloat(),
                            toolbarBottom
                        )
                        if (r.contains(targetX, targetY)) {
                            child.requestFocus()
                            child.performClick()
                            return
                        }
                    }
                }
            }
        }

        // 2. Check if clicking inside fullscreen target or active WebView
        val fullscreenTarget = fullscreenTargetProvider()
        val dispatchTarget: View? = if (fullscreenTarget != null && fullscreenTarget.isShown) {
            fullscreenTarget
        } else {
            webViewProvider()
        }
        val targetWebView = webViewProvider()
        if (dispatchTarget != null && dispatchTarget.isShown) {
            val targetLoc = IntArray(2)
            dispatchTarget.getLocationOnScreen(targetLoc)
            val localX = targetX - targetLoc[0]
            val localY = targetY - targetLoc[1]

            if (localX >= 0 && localY >= 0 && localX <= dispatchTarget.width && localY <= dispatchTarget.height) {
                // A. Dispatch trusted native touch event (activates Chromium UserActivation for Fullscreen API, video playback, etc.)
                try {
                    val downEvent = MotionEvent.obtain(
                        downTime, downTime,
                        MotionEvent.ACTION_DOWN,
                        localX, localY,
                        0
                    ).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    dispatchTarget.dispatchTouchEvent(downEvent)
                    downEvent.recycle()

                    handler.postDelayed({
                        val upEvent = MotionEvent.obtain(
                            downTime, SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_UP,
                            localX, localY,
                            0
                        ).apply {
                            source = InputDevice.SOURCE_TOUCHSCREEN
                        }
                        dispatchTarget.dispatchTouchEvent(upEvent)
                        upEvent.recycle()
                    }, 40L)
                } catch (_: Exception) {}

                // B. Direct DOM event dispatch with accurate DPR coordinate resolution
                val js = """
                    (function() {
                        try {
                            function findClickable(x, y) {
                                var el = document.elementFromPoint(x, y);
                                if (!el) return null;
                                return el.closest('button, [role="button"], a, [role="link"], input, textarea, select, [onclick], [tabindex], [role="slider"], [class*="slider"], [class*="volume"], [aria-label*="volume" i], ytd-thumbnail, ytd-rich-item-renderer, .yt-simple-endpoint, .selectable, ytm-compact-video-renderer, .ytp-play-button, .ytp-fullscreen-button, [data-testid*="fullscreen"], [aria-label*="fullscreen" i], [title*="fullscreen" i], [aria-label*="Full screen" i], [title*="Full screen" i]') || el;
                            }
                            var clickable = findClickable($localX, $localY);
                            var dpr = window.devicePixelRatio || 1;
                            if (!clickable && dpr !== 1) {
                                clickable = findClickable($localX / dpr, $localY / dpr);
                            }
                            if (clickable) {
                                // Dedicated Fullscreen trigger handler
                                var isFsTrigger = (clickable.classList && clickable.classList.contains('ytp-fullscreen-button')) ||
                                    (clickable.matches && clickable.matches('[aria-label*="fullscreen" i], [title*="fullscreen" i], [data-testid*="fullscreen"], [aria-label*="Full screen" i], [title*="Full screen" i]'));
                                if (isFsTrigger) {
                                    var v = document.querySelector('video');
                                    if (v) {
                                        var target = v.closest('.html5-video-player, #movie_player, [class*="player"]') || v;
                                        if (target.requestFullscreen) {
                                            target.requestFullscreen().catch(function() {
                                                if (v.webkitEnterFullscreen) v.webkitEnterFullscreen();
                                            });
                                        } else if (v.webkitEnterFullscreen) {
                                            v.webkitEnterFullscreen();
                                        }
                                    }
                                }

                                // For YouTube TV (Cobalt) leanback cards: dispatch Enter keydown & keyup
                                if (window.location && window.location.href && window.location.href.indexOf('youtube.com/tv') !== -1) {
                                    var kDown = new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true });
                                    clickable.dispatchEvent(kDown);
                                    var kUp = new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true });
                                    clickable.dispatchEvent(kUp);
                                }
                            }
                        } catch(e) {}
                    })();
                """.trimIndent()
                targetWebView?.evaluateJavascript(js, null)
                return
            }
        }

        // 3. Fallback: Hit-test native views in container (Home screen dashboard cards, buttons, etc.)
        val clickedNativeView = findClickableViewAt(container, targetX, targetY)
        if (clickedNativeView != null && clickedNativeView != cursorView) {
            clickedNativeView.requestFocus()
            clickedNativeView.performClick()
        }
    }

    private fun findClickableViewAt(view: View, x: Float, y: Float): View? {
        if (!view.isShown || view.alpha < 0.05f || view == cursorView) return null
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val vx = loc[0].toFloat()
        val vy = loc[1].toFloat()
        val rect = RectF(vx, vy, vx + view.width, vy + view.height)
        if (!rect.contains(x, y)) return null

        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                val child = view.getChildAt(i)
                val hit = findClickableViewAt(child, x, y)
                if (hit != null) return hit
            }
        }

        if (view.isClickable || view.isFocusable) {
            return view
        }
        return null
    }

    private fun scheduleHoverCheck(delayMs: Long = 200L) {
        handler.removeCallbacks(hoverDebounceRunnable)
        handler.postDelayed(hoverDebounceRunnable, delayMs)
    }

    /**
     * Checks if pointer tip is hovering over an interactive HTML element or native clickable button.
     * Anchored pivot ensures hover scaling never causes cursor tip drift.
     */
    private fun checkHoverTargetInternal() {
        val targetX = cursorX + tipOffsetX
        val targetY = cursorY + tipOffsetY

        // 1. Check native toolbar
        val toolbar = toolbarProvider()
        if (toolbar != null && toolbar.isShown) {
            val loc = IntArray(2)
            toolbar.getLocationOnScreen(loc)
            val toolbarTop = loc[1].toFloat()
            val toolbarBottom = toolbarTop + toolbar.height
            if (targetY in toolbarTop..toolbarBottom) {
                for (i in 0 until toolbar.childCount) {
                    val child = toolbar.getChildAt(i)
                    if (child.isShown && (child.isClickable || child.isFocusable)) {
                        val childLoc = IntArray(2)
                        child.getLocationOnScreen(childLoc)
                        if (targetX in childLoc[0].toFloat()..(childLoc[0] + child.width).toFloat()) {
                            setHoverPointer(true)
                            return
                        }
                    }
                }
                setHoverPointer(false)
                return
            }
        }

        // 2. Check active WebView content
        val targetWebView = webViewProvider()
        if (targetWebView != null && targetWebView.isShown) {
            if (isCheckingHover) return
            isCheckingHover = true
            val loc = IntArray(2)
            targetWebView.getLocationOnScreen(loc)
            val localX = (targetX - loc[0]).coerceAtLeast(0f)
            val localY = (targetY - loc[1]).coerceAtLeast(0f)
            val cssX = localX / density
            val cssY = localY / density

            // Use pre-compiled template — avoids building a new trimIndent() string object every 200ms
            val js = String.format(HOVER_JS_TEMPLATE, cssX, cssY)

            targetWebView.evaluateJavascript(js) { result ->
                isCheckingHover = false
                val isHover = result?.replace("\"", "")?.trim()?.equals("true", ignoreCase = true) == true
                setHoverPointer(isHover)
            }
            return
        }

        // 3. Check native Home screen views
        val nativeClickable = findClickableViewAt(container, targetX, targetY)
        setHoverPointer(nativeClickable != null && nativeClickable != container)
    }

    private fun setHoverPointer(hover: Boolean) {
        if (hover != isHoveringClickable) {
            isHoveringClickable = hover
            cursorView.setImageResource(
                if (hover) R.drawable.ic_tv_pointer_hover else R.drawable.ic_tv_pointer
            )
            val targetScale = if (hover) 1.06f else 1.0f
            cursorView.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .setDuration(95L)
                .setInterpolator(decelerateInterpolator)
                .start()
        }
    }

    /**
     * Moves the virtual cursor by relative pixel deltas (e.g. from Phone Web Remote trackpad).
     * Automatically activates pointer mode if needed.
     */
    fun movePointerBy(dx: Float, dy: Float) {
        if (!isPointerModeActive) {
            setPointerMode(true)
        }
        wakeCursor()
        val maxX = (container.width - cursorView.width).toFloat().coerceAtLeast(0f)
        val maxY = (container.height - cursorView.height).toFloat().coerceAtLeast(0f)
        cursorX = (cursorX + dx).coerceIn(0f, maxX)
        cursorY = (cursorY + dy).coerceIn(0f, maxY)
        cursorView.x = cursorX
        cursorView.y = cursorY

        val targetWebView = webViewProvider()
        if (targetWebView != null && targetWebView.isShown) {
            val loc = IntArray(2)
            targetWebView.getLocationOnScreen(loc)
            val lx = (cursorX + tipOffsetX - loc[0]).coerceIn(0f, targetWebView.width.toFloat())
            val ly = (cursorY + tipOffsetY - loc[1]).coerceIn(0f, targetWebView.height.toFloat())
            dispatchHoverToWebView(targetWebView, lx, ly)
        }
        scheduleHoverCheck(delayMs = 120L)
    }

    /**
     * Dispatches a click at the current cursor apex position (used by Phone Web Remote).
     */
    fun getTipScreenPosition(out: FloatArray) {
        cursorView.getLocationOnScreen(tmpScreenLoc)
        out[0] = tmpScreenLoc[0] + tipOffsetX
        out[1] = tmpScreenLoc[1] + tipOffsetY
    }

    private val tmpScreenLoc = IntArray(2)

    fun clickAtCursor() {
        if (!isPointerModeActive) {
            setPointerMode(true)
        }
        wakeCursor()
        performClickAtCursor()
    }

    /**
     * Scrolls the active WebView or Home scroll container by the given pixel deltas.
     */
    fun scrollBy(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        val targetWebView = webViewProvider()
        if (targetWebView != null && targetWebView.isShown) {
            scrollWebView(dx, dy, targetWebView)
        } else {
            val homeScroll = homeScrollProvider()
            if (homeScroll != null && homeScroll.isShown) {
                homeScroll.scrollBy(dx, dy)
            }
        }
    }

    /**
     * Releases handler callbacks and running animations when parent Activity is destroyed.
     */
    fun destroy() {
        cancelPendingCenter()
        cancelTopEdgeDwell()
        handler.removeCallbacksAndMessages(null)
        cursorView.animate().cancel()
        isCheckingHover = false
        onTopEdgeDwellReveal = null
    }

    companion object {
        const val TOP_EDGE_DWELL_MS = 350L
    }
}
