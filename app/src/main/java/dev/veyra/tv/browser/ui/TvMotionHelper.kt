package dev.veyra.tv.browser.ui

import android.animation.TimeInterpolator
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.ScrollView

/**
 * Production-grade Android TV Motion & Focus Animation Engine.
 * Implements SmartTube / Leanback-style GPU-accelerated motion:
 * - 60fps/120fps hardware-accelerated card scaling (1.0x -> 1.06x) with elevation
 * - Zero-relayout GPU transforms via RenderNode (scaleX, scaleY, translationZ)
 * - Intelligent viewport centering on focus (auto-scrolls active rows/cards into TV sweet spot)
 * - Instant animation cancellation on rapid D-pad remote scrolling to eliminate input lag
 */
object TvMotionHelper {

    private val TV_INTERPOLATOR: TimeInterpolator = DecelerateInterpolator(1.6f)
    private const val ANIM_DURATION_MS: Long = 120L

    /**
     * Attaches production TV focus motion to a card or actionable UI element.
     * When focused, smoothly expands the view, elevates above neighbors,
     * and glides its parent scroll container into optimal TV viewing alignment.
     */
    fun attachTvFocusAnimation(
        view: View,
        scaleFactor: Float = 1.05f,
        elevationDp: Float = 0f,
        parentHorizontalScroll: HorizontalScrollView? = null,
        parentVerticalScroll: ScrollView? = null,
        onFocusChanged: ((View, Boolean) -> Unit)? = null
    ) {
        val density = view.resources.displayMetrics.density
        val elevationPx = elevationDp * density

        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.forceHasOverlappingRendering(false)

        view.setOnFocusChangeListener { v, hasFocus ->
            // Cancel any ongoing animation immediately for zero-latency D-pad response
            v.animate().cancel()

            if (hasFocus) {
                // Elevate Z-index so scaled card draws on top of adjacent neighbors if elevation requested
                if (elevationPx > 0f) {
                    v.z = 20f
                }
                v.animate()
                    .scaleX(scaleFactor)
                    .scaleY(scaleFactor)
                    .translationZ(elevationPx)
                    .setDuration(ANIM_DURATION_MS)
                    .setInterpolator(TV_INTERPOLATOR)
                    .start()

                // Auto-center in horizontal shelf
                parentHorizontalScroll?.let { hScroll ->
                    smoothScrollToHorizontalCenter(hScroll, v)
                }

                // Auto-center in vertical page container
                parentVerticalScroll?.let { vScroll ->
                    smoothScrollToVerticalCenter(vScroll, v)
                }
            } else {
                v.animate()
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .translationZ(0f)
                    .setDuration(ANIM_DURATION_MS)
                    .setInterpolator(TV_INTERPOLATOR)
                    .withEndAction {
                        if (elevationPx > 0f) {
                            v.z = 0f
                        }
                    }
                    .start()
            }
            onFocusChanged?.invoke(v, hasFocus)
        }

        view.setOnKeyListener { v, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == android.view.KeyEvent.KEYCODE_ENTER) {
                if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(0.96f)
                        .scaleY(0.96f)
                        .setDuration(70L)
                        .setInterpolator(TV_INTERPOLATOR)
                        .start()
                } else if (event.action == android.view.KeyEvent.ACTION_UP) {
                    val targetScale = if (v.hasFocus()) scaleFactor else 1.0f
                    v.animate().cancel()
                    v.animate()
                        .scaleX(targetScale)
                        .scaleY(targetScale)
                        .setDuration(ANIM_DURATION_MS)
                        .setInterpolator(TV_INTERPOLATOR)
                        .start()
                }
            }
            false
        }
    }

    /**
     * Smoothly centers the focused card within its horizontal row container.
     * Uses layout parameters invariant to ongoing GPU scale or elevation transforms.
     */
    fun smoothScrollToHorizontalCenter(scroll: HorizontalScrollView, target: View) {
        val containerWidth = scroll.width
        val targetWidth = target.width
        if (containerWidth <= 0 || targetWidth <= 0) {
            target.post { smoothScrollToHorizontalCenter(scroll, target) }
            return
        }

        val content = scroll.getChildAt(0) ?: return
        var targetLeftInContent = 0
        var current: View? = target
        while (current != null && current != content && current != scroll) {
            targetLeftInContent += current.left
            current = current.parent as? View
        }

        val targetCenter = targetLeftInContent + (targetWidth / 2)
        val scrollTo = targetCenter - (containerWidth / 2)
        val maxScroll = (content.width - containerWidth).coerceAtLeast(0)
        val targetScrollX = scrollTo.coerceIn(0, maxScroll)

        if (targetScrollX != scroll.scrollX) {
            scroll.scrollTo(targetScrollX, 0)
        }
    }

    /**
     * Smoothly brings the focused shelf/card into comfortable vertical viewing range.
     * Uses layout parameters invariant to ongoing GPU scale or elevation transforms.
     */
    fun smoothScrollToVerticalCenter(scroll: ScrollView, target: View) {
        val containerHeight = scroll.height
        val targetHeight = target.height
        if (containerHeight <= 0 || targetHeight <= 0) {
            target.post { smoothScrollToVerticalCenter(scroll, target) }
            return
        }

        val content = scroll.getChildAt(0) ?: return
        var targetTopInContent = 0
        var current: View? = target
        while (current != null && current != content && current != scroll) {
            targetTopInContent += current.top
            current = current.parent as? View
        }

        val targetCenter = targetTopInContent + (targetHeight / 2)
        // If the target is located in the top fold (e.g. Top Nav Bar or Hero Card),
        // keep the top of the app at 0 so the header and nav bar are never pushed off screen.
        val scrollTo = if (targetTopInContent < containerHeight * 0.7f) {
            0
        } else {
            targetCenter - (containerHeight / 2)
        }
        val maxScroll = (content.height - containerHeight).coerceAtLeast(0)
        val targetScrollY = scrollTo.coerceIn(0, maxScroll)

        if (targetScrollY != scroll.scrollY) {
            scroll.scrollTo(0, targetScrollY)
        }
    }

    /**
     * Subtle focus pulse for toolbar navigation buttons.
     * Uses .withLayer() to promote the button to a hardware layer during the transform so the
     * GPU composites the scale in a single draw call — identical to attachTvFocusAnimation().
     */
    fun attachToolbarFocusAnimation(view: View) {
        view.setOnFocusChangeListener { v, hasFocus ->
            v.animate().cancel()
            if (hasFocus) {
                v.z = 10f
                v.animate()
                    .scaleX(1.06f)
                    .scaleY(1.06f)
                    .setDuration(110L)
                    .setInterpolator(TV_INTERPOLATOR)
                    .withLayer() // GPU-accelerated layer promotion during transform
                    .start()
            } else {
                v.animate()
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .setDuration(110L)
                    .setInterpolator(TV_INTERPOLATOR)
                    .withLayer()
                    .withEndAction { v.z = 0f }
                    .start()
            }
        }
    }
}
