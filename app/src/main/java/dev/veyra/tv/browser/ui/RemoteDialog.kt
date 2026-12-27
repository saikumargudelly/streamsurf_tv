package dev.veyra.tv.browser.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import dev.veyra.tv.browser.R
import dev.veyra.tv.browser.remote.LanRemoteServer
import dev.veyra.tv.browser.remote.QrCodeEncoder

/**
 * Clean 10-foot TV in-window overlay displaying the on-demand Phone Web Remote QR code and URL.
 * Dismissing with Back keeps the server running for the current browsing session;
 * clicking "Stop Remote" shuts down the socket immediately.
 */
object RemoteDialog {

    class OverlayHandle internal constructor(
        private val container: ViewGroup,
        private val overlayRoot: View,
        private val qrImageView: ImageView?,
        private val buttons: List<View>,
        private val defaultFocusView: View,
        val previousFocus: View?
    ) {
        private var dismissed = false
        private var onDismissListener: ((restoreFocus: Boolean) -> Unit)? = null

        val isShowing: Boolean
            get() = !dismissed && overlayRoot.parent === container

        fun setOnDismissListener(listener: (restoreFocus: Boolean) -> Unit) {
            onDismissListener = listener
        }

        fun handleKeyEvent(event: KeyEvent): Boolean {
            if (!isShowing) return false
            return when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    if (event.action == KeyEvent.ACTION_UP) {
                        dismiss(restoreFocus = true)
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!overlayRoot.hasFocus()) {
                        defaultFocusView.requestFocus()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        val currentIndex = buttons.indexOfFirst { it.hasFocus() }
                        if (currentIndex < 0) {
                            defaultFocusView.requestFocus()
                        } else if (buttons.size > 1) {
                            val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                            val nextIndex = (currentIndex + delta).coerceIn(0, buttons.lastIndex)
                            buttons[nextIndex].requestFocus()
                        }
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (!overlayRoot.hasFocus()) {
                        defaultFocusView.requestFocus()
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }

        fun dismiss(restoreFocus: Boolean = true) {
            if (dismissed) return
            dismissed = true
            qrImageView?.setImageDrawable(null)
            container.removeView(overlayRoot)
            val callback = onDismissListener
            onDismissListener = null
            callback?.invoke(restoreFocus)
            if (restoreFocus) {
                previousFocus?.takeIf { it.isAttachedToWindow && it.isShown && it.isFocusable }?.requestFocus()
            }
        }
    }

    fun show(
        container: ViewGroup,
        info: LanRemoteServer.ServerInfo?,
        errorMessage: String?,
        previousFocusOverride: View? = null,
        onStopRequested: () -> Unit,
        onNewQrRequested: (() -> Unit)? = null,
        onRetryRequested: (() -> Unit)? = null
    ): OverlayHandle {
        val context = container.context
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val savedFocus = previousFocusOverride ?: container.findFocus()

        lateinit var handle: OverlayHandle

        val overlayRoot = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(ContextCompat.getColor(context, R.color.scrim_osd))
            isClickable = true
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            elevation = 0f
            outlineProvider = null
            translationZ = 48f * density
            setOnClickListener {
                handle.dismiss(restoreFocus = true)
            }
        }

        val cardBg = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.bg_surface_1))
            cornerRadius = 0f
            setStroke(dp(1), ContextCompat.getColor(context, R.color.border_strong))
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBg
            isClickable = true
            isFocusable = false
            setPadding(dp(32), dp(26), dp(32), dp(26))
            layoutParams = FrameLayout.LayoutParams(
                dp(440),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        val title = TextView(context).apply {
            text = "Phone Remote"
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        card.addView(title)

        val subtitle = TextView(context).apply {
            text = errorMessage ?: "Ready — scan with phone on same Wi-Fi"
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (errorMessage != null) R.color.semantic_warn else R.color.text_secondary
                )
            )
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(18))
        }
        card.addView(subtitle)

        var qrImageView: ImageView? = null
        if (info != null && errorMessage == null) {
            val qrBitmap = try {
                QrCodeEncoder.renderBitmap(info.url, moduleSizePx = 10, quietZoneModules = 4)
            } catch (_: Throwable) {
                null
            }

            if (qrBitmap != null) {
                val qrFrameBg = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = 0f
                }
                val qrFrame = LinearLayout(context).apply {
                    background = qrFrameBg
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    gravity = Gravity.CENTER
                }
                val qrImage = ImageView(context).apply {
                    setImageBitmap(qrBitmap)
                    adjustViewBounds = true
                    layoutParams = LinearLayout.LayoutParams(dp(220), dp(220))
                }
                qrImageView = qrImage
                qrFrame.addView(qrImage)
                card.addView(qrFrame)
            }

            val urlText = TextView(context).apply {
                text = "StreamSurf TV · http://${info.host}:${info.port}"
                setTextColor(ContextCompat.getColor(context, R.color.accent_primary))
                textSize = 15f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, dp(4))
            }
            card.addView(urlText)

            if (info.port != LanRemoteServer.DEFAULT_PORT) {
                val portWarn = TextView(context).apply {
                    text = "Port ${LanRemoteServer.DEFAULT_PORT} busy — using :${info.port}"
                    setTextColor(ContextCompat.getColor(context, R.color.semantic_warn))
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setPadding(0, dp(2), 0, dp(4))
                }
                card.addView(portWarn)
            }

            val hintText = TextView(context).apply {
                text = "Press Back to keep running while you browse"
                setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(18))
            }
            card.addView(hintText)
        }

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val buttons = ArrayList<View>(4)

        val stopBtn = TextView(context).apply {
            id = View.generateViewId()
            text = if (info != null) "Stop Remote" else "Close"
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (info != null) R.color.semantic_warn else R.color.text_primary
                )
            )
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setBackgroundResource(
                if (info != null) R.drawable.bg_drawer_confirm_warn_selector
                else R.drawable.bg_drawer_row_selector
            )
            setPadding(dp(24), dp(12), dp(24), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = if (info != null || onRetryRequested != null) dp(12) else 0
            }
            setOnClickListener {
                if (info != null) {
                    onStopRequested()
                }
                handle.dismiss(restoreFocus = true)
            }
        }
        btnRow.addView(stopBtn)
        buttons.add(stopBtn)

        var retryBtnRef: TextView? = null
        var newQrBtnRef: TextView? = null
        var doneBtnRef: TextView? = null

        if (info == null && onRetryRequested != null) {
            val retryBtn = TextView(context).apply {
                id = View.generateViewId()
                text = "Retry"
                setTextColor(ContextCompat.getColor(context, R.color.accent_primary))
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                setBackgroundResource(R.drawable.bg_drawer_row_selector)
                setPadding(dp(24), dp(12), dp(24), dp(12))
                setOnClickListener {
                    handle.dismiss(restoreFocus = false)
                    onRetryRequested()
                }
            }
            btnRow.addView(retryBtn)
            buttons.add(retryBtn)
            retryBtnRef = retryBtn
        }

        if (info != null && errorMessage == null) {
            if (info.port != LanRemoteServer.DEFAULT_PORT && onRetryRequested != null) {
                val retryPortBtn = TextView(context).apply {
                    id = View.generateViewId()
                    text = "Retry :${LanRemoteServer.DEFAULT_PORT}"
                    setTextColor(ContextCompat.getColor(context, R.color.semantic_warn))
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    gravity = Gravity.CENTER
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isClickable = true
                    setBackgroundResource(R.drawable.bg_drawer_row_selector)
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = dp(12)
                    }
                    setOnClickListener {
                        handle.dismiss(restoreFocus = false)
                        onRetryRequested()
                    }
                }
                btnRow.addView(retryPortBtn)
                buttons.add(retryPortBtn)
                if (retryBtnRef == null) retryBtnRef = retryPortBtn
            }

            if (onNewQrRequested != null) {
                val newQrBtn = TextView(context).apply {
                    id = View.generateViewId()
                    text = "New QR"
                    setTextColor(ContextCompat.getColor(context, R.color.accent_primary))
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    gravity = Gravity.CENTER
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isClickable = true
                    setBackgroundResource(R.drawable.bg_drawer_row_selector)
                    setPadding(dp(20), dp(12), dp(20), dp(12))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = dp(12)
                    }
                    setOnClickListener {
                        handle.dismiss(restoreFocus = false)
                        onNewQrRequested()
                    }
                }
                btnRow.addView(newQrBtn)
                buttons.add(newQrBtn)
                newQrBtnRef = newQrBtn
            }

            val doneBtn = TextView(context).apply {
                id = View.generateViewId()
                text = "Keep Active"
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                setBackgroundResource(R.drawable.bg_drawer_row_selector)
                setPadding(dp(20), dp(12), dp(20), dp(12))
                setOnClickListener { handle.dismiss(restoreFocus = true) }
            }
            btnRow.addView(doneBtn)
            buttons.add(doneBtn)
            doneBtnRef = doneBtn
        }

        // Trap D-pad focus inside the overlay button row
        for (i in buttons.indices) {
            val btn = buttons[i]
            btn.nextFocusUpId = btn.id
            btn.nextFocusDownId = btn.id
            btn.nextFocusLeftId = buttons[if (i > 0) i - 1 else 0].id
            btn.nextFocusRightId = buttons[if (i < buttons.lastIndex) i + 1 else buttons.lastIndex].id
        }

        card.addView(btnRow)
        overlayRoot.addView(card)

        val defaultFocus = newQrBtnRef ?: doneBtnRef ?: retryBtnRef ?: stopBtn
        handle = OverlayHandle(
            container = container,
            overlayRoot = overlayRoot,
            qrImageView = qrImageView,
            buttons = buttons,
            defaultFocusView = defaultFocus,
            previousFocus = savedFocus
        )

        container.addView(overlayRoot)
        overlayRoot.bringToFront()
        defaultFocus.requestFocus()
        overlayRoot.post {
            if (handle.isShowing && !overlayRoot.hasFocus()) {
                defaultFocus.requestFocus()
            }
        }
        return handle
    }
}
