package dev.veyra.tv.browser.ui

import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewStub
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import dev.veyra.tv.browser.R
import dev.veyra.tv.browser.navigation.UrlHandler
import dev.veyra.tv.browser.storage.BrowserPreferences

/**
 * Top-anchored 10-foot TV Search & URL Modal controller.
 * Lazily inflates [R.layout.layout_tv_search_modal] via [ViewStub], pins the 680dp card
 * to the top overscan safe-zone (27dp), gates Voice Search via [resolveActivity],
 * and keeps the IME closed on launch so DPAD_DOWN reaches chips and recent sites immediately.
 */
class TvSearchModalController(
    private val activity: AppCompatActivity,
    private val viewStub: ViewStub,
    private val onLaunchVoiceSearch: (Intent) -> Unit,
    private val onSubmitQuery: (String) -> Unit,
    private val onModalClosed: (restoreTarget: View?) -> Unit
) {

    private var rootView: View? = null
    private lateinit var scrimView: View
    private lateinit var cardView: LinearLayout
    private lateinit var inputRow: LinearLayout
    private lateinit var etInput: EditText
    private lateinit var btnClear: ImageButton
    private lateinit var btnVoice: ImageButton
    private lateinit var btnGo: ImageButton
    private lateinit var chipDotCom: TextView
    private lateinit var chipDotTv: TextView
    private lateinit var chipDotIn: TextView
    private lateinit var chipYoutube: TextView
    private lateinit var recentsSection: LinearLayout
    private lateinit var recentsContainer: LinearLayout

    private var previousFocusView: View? = null
    private var voiceIntent: Intent? = null

    val isOpen: Boolean
        get() = rootView?.visibility == View.VISIBLE

    fun activeEditText(): EditText? = if (isOpen && ::etInput.isInitialized) etInput else null

    fun submitCurrentText() {
        if (!::etInput.isInitialized) return
        val query = etInput.text?.toString()?.trim().orEmpty()
        if (query.isNotEmpty()) {
            submit(query)
        }
    }

    fun show(initialText: String? = null) {
        if (!isOpen) {
            previousFocusView = activity.currentFocus
        }
        ensureInflated()

        val candidateVoiceIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak a website or search query")
        }
        val voiceSupported = activity.packageManager.resolveActivity(candidateVoiceIntent, 0) != null
        voiceIntent = if (voiceSupported) candidateVoiceIntent else null
        btnVoice.visibility = if (voiceSupported) View.VISIBLE else View.GONE

        etInput.showSoftInputOnFocus = false
        val seed = initialText?.trim().orEmpty()
        etInput.setText(seed)
        if (seed.isNotEmpty()) {
            etInput.setSelection(seed.length)
        }
        btnClear.visibility = if (seed.isNotEmpty()) View.VISIBLE else View.GONE

        populateRecents()
        updateFocusGraph()

        val root = rootView ?: return
        root.visibility = View.VISIBLE
        root.bringToFront()
        root.alpha = 0f
        cardView.translationY = -16f * activity.resources.displayMetrics.density

        root.animate().cancel()
        cardView.animate().cancel()
        root.animate()
            .alpha(1f)
            .setDuration(150L)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .start()
        cardView.animate()
            .translationY(0f)
            .setDuration(160L)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .withLayer()
            .start()

        etInput.post {
            etInput.requestFocus()
            hideSoftKeyboard()
        }
    }

    fun dismiss(restoreFocus: Boolean = true) {
        val root = rootView ?: return
        if (root.visibility != View.VISIBLE) return
        hideSoftKeyboard()
        root.animate().cancel()
        cardView.animate().cancel()
        root.visibility = View.GONE
        val target = if (restoreFocus) previousFocusView else null
        previousFocusView = null
        onModalClosed(target)
    }

    fun onVoiceResult(spokenText: String) {
        val cleaned = spokenText.trim()
        if (cleaned.isEmpty()) return
        if (isOpen) {
            etInput.setText(cleaned)
            etInput.setSelection(cleaned.length)
        }
        submit(cleaned)
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isOpen) return false
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                dismiss(restoreFocus = true)
            }
            return true
        }
        return false
    }

    private fun ensureInflated() {
        if (rootView != null) return
        val inflated = viewStub.inflate()
        rootView = inflated
        scrimView = inflated.findViewById(R.id.tvSearchModalScrim)
        cardView = inflated.findViewById(R.id.tvSearchModalCard)
        inputRow = inflated.findViewById(R.id.tvSearchModalInputRow)
        etInput = inflated.findViewById(R.id.etSearchModalInput)
        btnClear = inflated.findViewById(R.id.btnSearchModalClear)
        btnVoice = inflated.findViewById(R.id.btnSearchModalVoice)
        btnGo = inflated.findViewById(R.id.btnSearchModalGo)
        chipDotCom = inflated.findViewById(R.id.chipSearchDotCom)
        chipDotTv = inflated.findViewById(R.id.chipSearchDotTv)
        chipDotIn = inflated.findViewById(R.id.chipSearchDotIn)
        chipYoutube = inflated.findViewById(R.id.chipSearchYoutube)
        recentsSection = inflated.findViewById(R.id.tvSearchModalRecentsSection)
        recentsContainer = inflated.findViewById(R.id.tvSearchModalRecentsContainer)

        scrimView.setOnClickListener { dismiss(restoreFocus = true) }

        etInput.setOnFocusChangeListener { _, hasFocus ->
            inputRow.isActivated = hasFocus || btnClear.hasFocus() || btnVoice.hasFocus() || btnGo.hasFocus()
        }
        listOf(btnClear, btnVoice, btnGo).forEach { btn ->
            btn.setOnFocusChangeListener { _, hasFocus ->
                inputRow.isActivated = hasFocus || etInput.hasFocus()
            }
            TvMotionHelper.attachTvFocusAnimation(btn, scaleFactor = 1.06f, elevationDp = 0f)
        }
        listOf(chipDotCom, chipDotTv, chipDotIn, chipYoutube).forEach { chip ->
            TvMotionHelper.attachTvFocusAnimation(chip, scaleFactor = 1.05f, elevationDp = 0f)
        }

        etInput.setOnClickListener {
            openSoftKeyboard()
        }
        etInput.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                openSoftKeyboard()
                true
            } else {
                false
            }
        }
        etInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                val query = etInput.text?.toString()?.trim().orEmpty()
                if (query.isNotEmpty()) {
                    submit(query)
                }
                true
            } else {
                false
            }
        }
        etInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val hasText = !s.isNullOrEmpty()
                btnClear.visibility = if (hasText) View.VISIBLE else View.GONE
                updateFocusGraph()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnClear.setOnClickListener {
            etInput.text?.clear()
            etInput.requestFocus()
        }
        btnVoice.setOnClickListener {
            voiceIntent?.let { onLaunchVoiceSearch(it) }
        }
        btnGo.setOnClickListener {
            val query = etInput.text?.toString()?.trim().orEmpty()
            if (query.isNotEmpty()) {
                submit(query)
            } else {
                etInput.requestFocus()
                openSoftKeyboard()
            }
        }

        chipDotCom.setOnClickListener { appendTld(".com") }
        chipDotTv.setOnClickListener { appendTld(".tv") }
        chipDotIn.setOnClickListener { appendTld(".in") }
        chipYoutube.setOnClickListener { submit("https://www.youtube.com/tv") }
    }

    private fun appendTld(tld: String) {
        val current = etInput.text?.toString()?.trim().orEmpty()
        val updated = when {
            current.isEmpty() -> tld
            current.endsWith(tld, ignoreCase = true) -> current
            else -> current.trimEnd('.') + tld
        }
        etInput.setText(updated)
        etInput.setSelection(updated.length)
        etInput.requestFocus()
    }

    private fun submit(query: String) {
        dismiss(restoreFocus = false)
        onSubmitQuery(query)
    }

    private fun openSoftKeyboard() {
        etInput.showSoftInputOnFocus = true
        etInput.requestFocus()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(etInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideSoftKeyboard() {
        if (!::etInput.isInitialized) return
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(etInput.windowToken, 0)
    }

    private data class QuickEntry(
        val title: String,
        val url: String,
        val badge: String
    )

    private fun populateRecents() {
        recentsContainer.removeAllViews()
        val entries = mutableListOf<QuickEntry>()
        val seenUrls = HashSet<String>()

        BrowserPreferences.getHistory(activity).forEach { item ->
            if (entries.size < 5 && seenUrls.add(item.url)) {
                val label = item.title.takeIf { it.isNotBlank() }
                    ?: UrlHandler.extractDomain(item.url).ifEmpty { item.url }
                entries.add(QuickEntry(label, item.url, "Recent"))
            }
        }
        BrowserPreferences.getBookmarks(activity).forEach { bm ->
            if (entries.size < 5 && seenUrls.add(bm.url)) {
                val label = bm.title.takeIf { it.isNotBlank() }
                    ?: UrlHandler.extractDomain(bm.url).ifEmpty { bm.url }
                entries.add(QuickEntry(label, bm.url, "Bookmark"))
            }
        }

        if (entries.isEmpty()) {
            recentsSection.visibility = View.GONE
            return
        }

        recentsSection.visibility = View.VISIBLE
        val density = activity.resources.displayMetrics.density
        val rowHeight = (44 * density).toInt()
        val rowMarginBottom = (4 * density).toInt()
        val padH = (12 * density).toInt()

        entries.forEachIndexed { index, entry ->
            val row = LinearLayout(activity).apply {
                id = View.generateViewId()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    rowHeight
                ).apply {
                    if (index < entries.lastIndex) bottomMargin = rowMarginBottom
                }
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(padH, 0, padH, 0)
                background = ContextCompat.getDrawable(activity, R.drawable.bg_drawer_row_selector)
                isFocusable = true
                isClickable = true
            }

            val titleView = TextView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = entry.title
                textSize = 15f
                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }

            val domainView = TextView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = (12 * density).toInt()
                }
                text = entry.badge
                textSize = 14f
                setTextColor(ContextCompat.getColor(activity, R.color.text_muted))
            }

            row.addView(titleView)
            row.addView(domainView)
            row.setOnClickListener { submit(entry.url) }
            TvMotionHelper.attachTvFocusAnimation(row, scaleFactor = 1.02f, elevationDp = 0f)
            recentsContainer.addView(row)
        }
    }

    private fun updateFocusGraph() {
        val clearVisible = btnClear.visibility == View.VISIBLE
        val voiceVisible = btnVoice.visibility == View.VISIBLE

        val inputRightTarget = when {
            clearVisible -> R.id.btnSearchModalClear
            voiceVisible -> R.id.btnSearchModalVoice
            else -> R.id.btnSearchModalGo
        }
        etInput.nextFocusLeftId = R.id.etSearchModalInput
        etInput.nextFocusRightId = inputRightTarget
        etInput.nextFocusUpId = R.id.etSearchModalInput
        etInput.nextFocusDownId = R.id.chipSearchDotCom

        btnClear.nextFocusLeftId = R.id.etSearchModalInput
        btnClear.nextFocusRightId = if (voiceVisible) R.id.btnSearchModalVoice else R.id.btnSearchModalGo
        btnClear.nextFocusUpId = R.id.btnSearchModalClear
        btnClear.nextFocusDownId = R.id.chipSearchDotCom

        btnVoice.nextFocusLeftId = if (clearVisible) R.id.btnSearchModalClear else R.id.etSearchModalInput
        btnVoice.nextFocusRightId = R.id.btnSearchModalGo
        btnVoice.nextFocusUpId = R.id.btnSearchModalVoice
        btnVoice.nextFocusDownId = R.id.chipSearchDotCom

        btnGo.nextFocusLeftId = when {
            voiceVisible -> R.id.btnSearchModalVoice
            clearVisible -> R.id.btnSearchModalClear
            else -> R.id.etSearchModalInput
        }
        btnGo.nextFocusRightId = R.id.btnSearchModalGo
        btnGo.nextFocusUpId = R.id.btnSearchModalGo
        btnGo.nextFocusDownId = R.id.chipSearchDotCom

        val firstRecentId = recentsContainer.getChildAt(0)?.id ?: View.NO_ID
        val chips = listOf(chipDotCom, chipDotTv, chipDotIn, chipYoutube)
        chips.forEachIndexed { idx, chip ->
            chip.nextFocusLeftId = if (idx > 0) chips[idx - 1].id else chip.id
            chip.nextFocusRightId = if (idx < chips.lastIndex) chips[idx + 1].id else chip.id
            chip.nextFocusUpId = R.id.etSearchModalInput
            chip.nextFocusDownId = if (firstRecentId != View.NO_ID) firstRecentId else chip.id
        }

        val count = recentsContainer.childCount
        for (i in 0 until count) {
            val row = recentsContainer.getChildAt(i)
            row.nextFocusLeftId = row.id
            row.nextFocusRightId = row.id
            row.nextFocusUpId = if (i == 0) R.id.chipSearchDotCom else recentsContainer.getChildAt(i - 1).id
            row.nextFocusDownId = if (i < count - 1) recentsContainer.getChildAt(i + 1).id else row.id
        }
    }
}
