package dev.veyra.tv.browser.ui

import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import dev.veyra.tv.browser.R

/**
 * Reusable 10-foot TV right-side drawer controller.
 * Lazily inflates [R.layout.layout_tv_side_drawer] via [ViewStub], traps D-pad focus
 * strictly inside the panel, supports inline DPAD_LEFT/RIGHT steppers, in-drawer
 * destructive confirmations, and blocking SSL warning sheets.
 */
class TvSideDrawerController(
    private val activity: AppCompatActivity,
    private val viewStub: ViewStub,
    private val onDrawerOpened: () -> Unit,
    private val onDrawerClosed: (restoreTarget: View?) -> Unit,
    private val onUserInteraction: (() -> Unit)? = null
) {

    interface RowHandle {
        fun updateBadge(text: String, active: Boolean = false)
    }

    sealed class DrawerItem {
        data class Action(
            @DrawableRes val iconRes: Int,
            val title: String,
            val subtitle: String? = null,
            val badge: String? = null,
            val badgeActive: Boolean = false,
            val isDestructive: Boolean = false,
            val dismissOnClick: Boolean = true,
            val onClick: (RowHandle) -> Unit
        ) : DrawerItem()

        data class Stepper(
            @DrawableRes val iconRes: Int,
            val title: String,
            val initialBadge: String,
            val badgeActive: Boolean = true,
            val onDecrement: (RowHandle) -> Unit,
            val onIncrement: (RowHandle) -> Unit,
            val onConfirm: ((RowHandle) -> Unit)? = null
        ) : DrawerItem()
    }

    private data class MenuSnapshot(
        val title: String,
        val subtitle: String?,
        val items: List<DrawerItem>
    )

    private class StepperTag(
        val item: DrawerItem.Stepper,
        val handle: RowHandle
    )

    private var rootView: View? = null
    private lateinit var scrimView: View
    private lateinit var panelView: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var rowsContainer: LinearLayout
    private lateinit var confirmContainer: LinearLayout
    private lateinit var confirmMessageView: TextView
    private lateinit var btnCancel: TextView
    private lateinit var btnConfirm: TextView

    private var previousFocusView: View? = null
    private var isBlockingModal: Boolean = false
    private var onBackOverride: (() -> Unit)? = null
    private val backStack = ArrayDeque<MenuSnapshot>()
    private var currentMenu: MenuSnapshot? = null
    private val tmpLoc = IntArray(2)

    val isOpen: Boolean
        get() = rootView?.visibility == View.VISIBLE

    fun showMenu(
        title: String,
        subtitle: String? = null,
        items: List<DrawerItem>,
        pushToBackStack: Boolean = false
    ) {
        val wasOpen = isOpen
        if (pushToBackStack && wasOpen) {
            currentMenu?.let { backStack.addLast(it) }
        } else if (!wasOpen) {
            backStack.clear()
        }

        ensureInflated()
        isBlockingModal = false
        onBackOverride = null
        currentMenu = MenuSnapshot(title, subtitle, items)

        renderMenu(title, subtitle, items)
        openDrawerIfNeeded(wasOpen)
    }

    fun showConfirmation(
        title: String,
        message: String,
        confirmLabel: String,
        cancelLabel: String = "Cancel",
        isDestructive: Boolean = true,
        pushToBackStack: Boolean = false,
        onCancel: (() -> Unit)? = null,
        onConfirm: () -> Unit
    ) {
        val wasOpen = isOpen
        if (pushToBackStack && wasOpen) {
            currentMenu?.let { backStack.addLast(it) }
        } else if (!wasOpen) {
            backStack.clear()
        }

        ensureInflated()
        isBlockingModal = false
        onBackOverride = null
        currentMenu = null

        renderConfirmation(
            title = title,
            subtitle = null,
            message = message,
            cancelLabel = cancelLabel,
            confirmLabel = confirmLabel,
            isDestructive = isDestructive,
            showConfirmButton = true,
            onCancel = {
                if (pushToBackStack && backStack.isNotEmpty()) {
                    popBackStack()
                } else {
                    dismiss()
                }
                onCancel?.invoke()
            },
            onConfirm = {
                dismiss()
                onConfirm()
            }
        )
        openDrawerIfNeeded(wasOpen)
    }

    fun showSslWarning(
        url: String,
        primaryError: Int,
        onGoBack: () -> Unit
    ) {
        val wasOpen = isOpen
        backStack.clear()
        currentMenu = null

        ensureInflated()
        isBlockingModal = true
        onBackOverride = {
            dismiss()
            onGoBack()
        }

        renderConfirmation(
            title = "SSL Security Warning",
            subtitle = "Connection Blocked",
            message = "The security certificate for $url is not trusted (Error: $primaryError). " +
                "Connection blocked for privacy and security.",
            cancelLabel = "Go Back",
            confirmLabel = "",
            isDestructive = false,
            showConfirmButton = false,
            onCancel = {
                dismiss()
                onGoBack()
            },
            onConfirm = {}
        )
        openDrawerIfNeeded(wasOpen)
    }

    fun dismiss() {
        val root = rootView ?: return
        if (root.visibility != View.VISIBLE) return

        panelView.animate().cancel()
        root.visibility = View.GONE
        backStack.clear()
        currentMenu = null
        isBlockingModal = false
        onBackOverride = null

        val target = previousFocusView
        previousFocusView = null
        onDrawerClosed(target)
    }

    fun isPointInsidePanel(screenX: Float, screenY: Float): Boolean {
        if (!isOpen || !::panelView.isInitialized) return false
        panelView.getLocationOnScreen(tmpLoc)
        val left = tmpLoc[0].toFloat()
        val top = tmpLoc[1].toFloat()
        return screenX >= left && screenX <= left + panelView.width &&
            screenY >= top && screenY <= top + panelView.height
    }

    fun handlePointerScroll(dy: Int): Boolean {
        if (!isOpen || !::scrollView.isInitialized || scrollView.visibility != View.VISIBLE) return false
        scrollView.smoothScrollBy(0, dy)
        onUserInteraction?.invoke()
        return true
    }

    fun handlePointerClick(screenX: Float, screenY: Float): Boolean {
        if (!isOpen || !::panelView.isInitialized) return false
        if (!isPointInsidePanel(screenX, screenY)) {
            if (isBlockingModal) {
                onBackOverride?.invoke()
            } else {
                dismiss()
            }
            return true
        }
        onUserInteraction?.invoke()
        val target = findClickableAt(panelView, screenX, screenY)
        if (target != null) {
            target.requestFocus()
            target.performClick()
        }
        return true
    }

    private fun findClickableAt(view: View, screenX: Float, screenY: Float): View? {
        if (!view.isShown) return null
        view.getLocationOnScreen(tmpLoc)
        val left = tmpLoc[0].toFloat()
        val top = tmpLoc[1].toFloat()
        if (screenX < left || screenX > left + view.width || screenY < top || screenY > top + view.height) {
            return null
        }
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                val hit = findClickableAt(view.getChildAt(i), screenX, screenY)
                if (hit != null) return hit
            }
        }
        return if (view.isClickable && view !== scrimView && view !== panelView) view else null
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isOpen) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            onUserInteraction?.invoke()
        }

        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    if (isBlockingModal) {
                        onBackOverride?.invoke()
                    } else if (backStack.isNotEmpty()) {
                        popBackStack()
                    } else {
                        dismiss()
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_SEARCH,
            KeyEvent.KEYCODE_BOOKMARK -> return true
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val stepper = activity.currentFocus?.tag as? StepperTag
                    if (stepper != null) {
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                            stepper.item.onDecrement(stepper.handle)
                        } else {
                            stepper.item.onIncrement(stepper.handle)
                        }
                    }
                }
                // Consume unconditionally so focus never leaves the drawer horizontally
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                val focused = activity.currentFocus
                if (focused == null || !isDescendantOfPanel(focused)) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        requestDefaultFocus()
                    }
                    return true
                }
                return false
            }
        }
        return false
    }

    private fun popBackStack() {
        val previous = backStack.removeLastOrNull() ?: run {
            dismiss()
            return
        }
        currentMenu = previous
        renderMenu(previous.title, previous.subtitle, previous.items)
        requestDefaultFocus()
    }

    private fun ensureInflated() {
        if (rootView != null) return
        val inflated = viewStub.inflate()
        rootView = inflated
        scrimView = inflated.findViewById(R.id.tvDrawerScrim)
        panelView = inflated.findViewById(R.id.tvDrawerPanel)
        titleView = inflated.findViewById(R.id.tvDrawerTitle)
        subtitleView = inflated.findViewById(R.id.tvDrawerSubtitle)
        scrollView = inflated.findViewById(R.id.tvDrawerScroll)
        rowsContainer = inflated.findViewById(R.id.tvDrawerRowsContainer)
        confirmContainer = inflated.findViewById(R.id.tvDrawerConfirmContainer)
        confirmMessageView = inflated.findViewById(R.id.tvDrawerConfirmMessage)
        btnCancel = inflated.findViewById(R.id.btnDrawerCancel)
        btnConfirm = inflated.findViewById(R.id.btnDrawerConfirm)

        scrimView.setOnClickListener {
            if (isBlockingModal) {
                onBackOverride?.invoke()
            } else {
                dismiss()
            }
        }
    }

    private fun openDrawerIfNeeded(wasOpen: Boolean) {
        val root = rootView ?: return
        if (!wasOpen) {
            val current = activity.currentFocus
            previousFocusView = if (current != null && !isDescendantOfPanel(current)) current else null
            onDrawerOpened()

            root.visibility = View.VISIBLE
            root.bringToFront()

            val slidePx = 488f * activity.resources.displayMetrics.density
            panelView.animate().cancel()
            panelView.translationX = slidePx
            panelView.animate()
                .translationX(0f)
                .setDuration(160L)
                .setInterpolator(DecelerateInterpolator(1.6f))
                .start()
        }
        requestDefaultFocus()
    }

    private fun renderMenu(title: String, subtitle: String?, items: List<DrawerItem>) {
        titleView.text = title
        if (subtitle.isNullOrBlank()) {
            subtitleView.visibility = View.GONE
        } else {
            subtitleView.text = subtitle
            subtitleView.visibility = View.VISIBLE
        }

        confirmContainer.visibility = View.GONE
        scrollView.visibility = View.VISIBLE
        rowsContainer.removeAllViews()

        val density = activity.resources.displayMetrics.density
        val rowHeight = (56 * density).toInt()
        val rowMarginBottom = (8 * density).toInt()
        val rowViews = ArrayList<View>(items.size)
        rowsContainer.setPadding((6 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())

        items.forEach { item ->
            val hasSubtitle = !(item as? DrawerItem.Action)?.subtitle.isNullOrBlank()
            val row = buildDrawerRow(item, density, hasSubtitle, rowHeight)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                if (hasSubtitle) LinearLayout.LayoutParams.WRAP_CONTENT else rowHeight
            ).apply {
                bottomMargin = rowMarginBottom
            }
            rowsContainer.addView(row, lp)
            rowViews.add(row)
        }

        wireVerticalFocusLoop(rowViews)
    }

    private fun buildDrawerRow(item: DrawerItem, density: Float, hasSubtitle: Boolean, minRowHeight: Int): View {
        val row = LinearLayout(activity).apply {
            id = View.generateViewId()
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            minimumHeight = minRowHeight
            val padH = (14 * density).toInt()
            val padV = if (hasSubtitle) (8 * density).toInt() else 0
            setPadding(padH, padV, padH, padV)
            setBackgroundResource(R.drawable.bg_drawer_row_selector)
            nextFocusLeftId = id
            nextFocusRightId = id
        }

        val iconSize = (22 * density).toInt()
        val iconMargin = (12 * density).toInt()
        val iconRes = when (item) {
            is DrawerItem.Action -> item.iconRes
            is DrawerItem.Stepper -> item.iconRes
        }
        val isDestructive = item is DrawerItem.Action && item.isDestructive
        val initialActive = when (item) {
            is DrawerItem.Action -> item.badgeActive
            is DrawerItem.Stepper -> item.badgeActive
        }

        val iconView = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                marginEnd = iconMargin
            }
            setImageResource(iconRes)
            val tintColor = ContextCompat.getColor(
                activity,
                when {
                    isDestructive -> R.color.semantic_warn
                    initialActive -> R.color.accent_primary
                    else -> R.color.icon_default
                }
            )
            imageTintList = ColorStateList.valueOf(tintColor)
        }
        row.addView(iconView)

        val titleText = when (item) {
            is DrawerItem.Action -> item.title
            is DrawerItem.Stepper -> item.title
        }
        val subtitleText = (item as? DrawerItem.Action)?.subtitle?.takeIf { it.isNotBlank() }
        val textStack = LinearLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            orientation = LinearLayout.VERTICAL
        }
        val labelView = TextView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            text = titleText
            textSize = 16f
            fontFamilyFallbackCheck(this)
            setTextColor(
                ContextCompat.getColor(
                    activity,
                    if (isDestructive) R.color.semantic_warn else R.color.text_primary
                )
            )
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textStack.addView(labelView)
        if (subtitleText != null) {
            val subView = TextView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (2 * density).toInt()
                }
                text = subtitleText
                textSize = 14f
                setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            textStack.addView(subView)
        }
        row.addView(textStack)

        val badgeView = TextView(activity).apply {
            val padH = (10 * density).toInt()
            val padV = (4 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (8 * density).toInt()
            }
            setPadding(padH, padV, padH, padV)
            setBackgroundResource(R.drawable.bg_drawer_status_pill)
            textSize = 14f
            maxLines = 1
        }
        row.addView(badgeView)

        val handle = object : RowHandle {
            override fun updateBadge(text: String, active: Boolean) {
                badgeView.text = text
                badgeView.visibility = View.VISIBLE
                badgeView.setTextColor(
                    ContextCompat.getColor(
                        activity,
                        if (active) R.color.accent_primary else R.color.text_secondary
                    )
                )
                if (!isDestructive) {
                    val iconTint = ContextCompat.getColor(
                        activity,
                        if (active) R.color.accent_primary else R.color.icon_default
                    )
                    iconView.imageTintList = ColorStateList.valueOf(iconTint)
                }
            }
        }

        when (item) {
            is DrawerItem.Action -> {
                if (item.badge.isNullOrBlank()) {
                    badgeView.visibility = View.GONE
                } else {
                    handle.updateBadge(item.badge, item.badgeActive)
                }
                row.setOnClickListener {
                    if (item.dismissOnClick) {
                        dismiss()
                    }
                    item.onClick(handle)
                }
            }
            is DrawerItem.Stepper -> {
                handle.updateBadge(item.initialBadge, item.badgeActive)
                row.tag = StepperTag(item, handle)
                row.setOnClickListener {
                    item.onConfirm?.invoke(handle)
                }
            }
        }

        TvMotionHelper.attachTvFocusAnimation(
            view = row,
            scaleFactor = 1.02f,
            parentVerticalScroll = scrollView
        )
        return row
    }

    private fun fontFamilyFallbackCheck(tv: TextView) {
        tv.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }

    private fun renderConfirmation(
        title: String,
        subtitle: String?,
        message: String,
        cancelLabel: String,
        confirmLabel: String,
        isDestructive: Boolean,
        showConfirmButton: Boolean,
        onCancel: () -> Unit,
        onConfirm: () -> Unit
    ) {
        titleView.text = title
        if (subtitle.isNullOrBlank()) {
            subtitleView.visibility = View.GONE
        } else {
            subtitleView.text = subtitle
            subtitleView.visibility = View.VISIBLE
        }

        scrollView.visibility = View.GONE
        confirmContainer.visibility = View.VISIBLE
        confirmMessageView.text = message

        btnCancel.text = cancelLabel
        btnCancel.nextFocusLeftId = btnCancel.id
        btnCancel.nextFocusRightId = btnCancel.id
        btnCancel.setOnClickListener { onCancel() }

        if (showConfirmButton) {
            btnConfirm.visibility = View.VISIBLE
            btnConfirm.text = confirmLabel
            btnConfirm.setBackgroundResource(
                if (isDestructive) R.drawable.bg_drawer_confirm_warn_selector
                else R.drawable.bg_drawer_row_selector
            )
            btnConfirm.setTextColor(
                ContextCompat.getColor(
                    activity,
                    if (isDestructive) R.color.semantic_warn else R.color.accent_primary
                )
            )
            btnConfirm.nextFocusLeftId = btnConfirm.id
            btnConfirm.nextFocusRightId = btnConfirm.id
            btnConfirm.setOnClickListener { onConfirm() }

            wireVerticalFocusLoop(listOf(btnCancel, btnConfirm))
        } else {
            btnConfirm.visibility = View.GONE
            wireVerticalFocusLoop(listOf(btnCancel))
        }
    }

    private fun wireVerticalFocusLoop(views: List<View>) {
        if (views.isEmpty()) return
        if (views.size == 1) {
            val single = views[0]
            single.nextFocusUpId = single.id
            single.nextFocusDownId = single.id
            return
        }
        views.first().nextFocusUpId = views.last().id
        views.last().nextFocusDownId = views.first().id
        for (i in views.indices) {
            if (i > 0) views[i].nextFocusUpId = views[i - 1].id
            if (i < views.lastIndex) views[i].nextFocusDownId = views[i + 1].id
        }
    }

    private fun requestDefaultFocus() {
        val target = if (confirmContainer.visibility == View.VISIBLE) {
            btnCancel
        } else {
            rowsContainer.getChildAt(0)
        }
        target?.post { target.requestFocus() }
    }

    private fun isDescendantOfPanel(view: View): Boolean {
        if (!::panelView.isInitialized) return false
        var current: View? = view
        while (current != null) {
            if (current === panelView) return true
            val parent = current.parent
            current = parent as? ViewGroup
        }
        return false
    }
}
