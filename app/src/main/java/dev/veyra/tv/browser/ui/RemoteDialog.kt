package dev.veyra.tv.browser.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import dev.veyra.tv.browser.R
import dev.veyra.tv.browser.remote.LanRemoteServer
import dev.veyra.tv.browser.remote.QrCodeEncoder

/**
 * Clean 10-foot TV modal displaying the on-demand Phone Web Remote QR code and URL.
 * Dismissing with Back keeps the server running for the current browsing session;
 * clicking "Stop Remote" shuts down the socket immediately.
 */
object RemoteDialog {

    fun show(
        context: Context,
        info: LanRemoteServer.ServerInfo?,
        errorMessage: String?,
        onStopRequested: () -> Unit,
        onNewQrRequested: (() -> Unit)? = null,
        onRetryRequested: (() -> Unit)? = null
    ): Dialog {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val dialog = Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val cardBg = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.bg_surface_1))
            cornerRadius = dp(20).toFloat()
            setStroke(dp(1), ContextCompat.getColor(context, R.color.divider_light))
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBg
            setPadding(dp(32), dp(26), dp(32), dp(26))
        }

        val title = TextView(context).apply {
            text = "Phone Remote"
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        root.addView(title)

        val subtitle = TextView(context).apply {
            text = if (errorMessage != null) {
                errorMessage
            } else {
                "Ready — scan with phone on same Wi-Fi"
            }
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
        root.addView(subtitle)

        if (info != null && errorMessage == null) {
            val qrBitmap = try {
                QrCodeEncoder.renderBitmap(info.url, moduleSizePx = 10, quietZoneModules = 4)
            } catch (_: Throwable) {
                null
            }

            if (qrBitmap != null) {
                val qrFrameBg = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(14).toFloat()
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
                qrFrame.addView(qrImage)
                root.addView(qrFrame)
            }

            val urlText = TextView(context).apply {
                text = "StreamSurf TV · http://${info.host}:${info.port}"
                setTextColor(ContextCompat.getColor(context, R.color.accent_iris))
                textSize = 15f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, dp(4))
            }
            root.addView(urlText)

            if (info.port != LanRemoteServer.DEFAULT_PORT) {
                val portWarn = TextView(context).apply {
                    text = "Port ${LanRemoteServer.DEFAULT_PORT} busy — using :${info.port}"
                    setTextColor(ContextCompat.getColor(context, R.color.semantic_warn))
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setPadding(0, dp(2), 0, dp(4))
                }
                root.addView(portWarn)
            }

            val hintText = TextView(context).apply {
                text = "Press Back to keep running while you browse"
                setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(18))
            }
            root.addView(hintText)
        }

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        val stopBtn = TextView(context).apply {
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
                dialog.dismiss()
            }
        }
        btnRow.addView(stopBtn)

        if (info == null && onRetryRequested != null) {
            val retryBtn = TextView(context).apply {
                text = "Retry"
                setTextColor(ContextCompat.getColor(context, R.color.accent_iris))
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                setBackgroundResource(R.drawable.bg_drawer_row_selector)
                setPadding(dp(24), dp(12), dp(24), dp(12))
                setOnClickListener {
                    dialog.dismiss()
                    onRetryRequested()
                }
            }
            btnRow.addView(retryBtn)
        }

        if (info != null && errorMessage == null) {
            if (info.port != LanRemoteServer.DEFAULT_PORT && onRetryRequested != null) {
                val retryPortBtn = TextView(context).apply {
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
                        dialog.dismiss()
                        onRetryRequested()
                    }
                }
                btnRow.addView(retryPortBtn)
            }

            if (onNewQrRequested != null) {
                val newQrBtn = TextView(context).apply {
                    text = "New QR"
                    setTextColor(ContextCompat.getColor(context, R.color.accent_iris))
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
                        dialog.dismiss()
                        onNewQrRequested()
                    }
                }
                btnRow.addView(newQrBtn)
            }

            val doneBtn = TextView(context).apply {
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
                setOnClickListener { dialog.dismiss() }
            }
            btnRow.addView(doneBtn)
        }

        root.addView(btnRow)
        dialog.setContentView(
            root,
            ViewGroup.LayoutParams(dp(440), ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        dialog.setOnShowListener {
            if (btnRow.childCount > 1) {
                btnRow.getChildAt(1).requestFocus()
            } else {
                stopBtn.requestFocus()
            }
        }
        dialog.show()
        return dialog
    }
}
