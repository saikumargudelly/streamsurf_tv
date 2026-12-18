package dev.veyra.tv.browser.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.webkit.WebView
import dev.veyra.tv.browser.filter.ContentBlocker
import dev.veyra.tv.browser.filter.FilterListAdBlockingEngine
import dev.veyra.tv.browser.storage.BrowserPreferences
import org.json.JSONTokener
import java.util.Locale

/**
 * Lightweight D-pad TV Element Zapper reusing [VirtualPointerController] (zero duplicate cursor).
 *
 * When active:
 * - Arrow keys move the virtual pointer normally and schedule a debounced DOM highlight overlay.
 * - D-pad Center / Enter generates a concise CSS selector, persists it per eTLD+1 in
 *   [BrowserPreferences], applies `<style id="veyra-zapper-cosmetic">` immediately, and exits.
 * - Back cancels cleanly and removes the highlight overlay.
 */
class ElementZapperController(
    private val context: Context,
    private val pointerController: VirtualPointerController,
    private val onToast: (String) -> Unit,
    private val onPointerStateChanged: (Boolean) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var activeWebView: WebView? = null
    private var activeSiteDomain: String = ""
    private var priorPointerActive: Boolean = false
    private var pendingConfirm = false

    var isActive: Boolean = false
        private set

    private val highlightRunnable = Runnable {
        updateHoverHighlight()
    }

    fun start(webView: WebView?, siteDomain: String) {
        if (webView == null || siteDomain.isBlank()) {
            onToast("Element zapper unavailable on this page")
            return
        }
        activeWebView = webView
        activeSiteDomain = siteDomain
        priorPointerActive = pointerController.isPointerModeActive
        pendingConfirm = false
        isActive = true

        if (!pointerController.isPointerModeActive) {
            pointerController.setPointerMode(true)
            onPointerStateChanged(true)
        }
        onToast("Zapper ON: OK hides element • Back cancels")
        scheduleHighlight(delayMs = 200L)
    }

    fun handleKeyEvent(rawEvent: KeyEvent): Boolean {
        if (!isActive) return false
        val event = TvKeyTranslator.translate(rawEvent)

        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    if (event.repeatCount == 0) {
                        cancel(showMessage = true)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.repeatCount == 0 && !pendingConfirm) {
                        captureAndHideElement()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    // Let VirtualPointerController move the cursor, then refresh highlight once settled
                    scheduleHighlight(delayMs = if (event.repeatCount == 0) 140L else 220L)
                    return false
                }
            }
        } else if (event.action == KeyEvent.ACTION_UP) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    scheduleHighlight(delayMs = 100L)
                    return false
                }
            }
        }
        return false
    }

    fun cancel(showMessage: Boolean = false) {
        if (!isActive) return
        isActive = false
        pendingConfirm = false
        handler.removeCallbacks(highlightRunnable)
        removeHighlightOverlay(activeWebView)
        activeWebView = null
        activeSiteDomain = ""
        if (!priorPointerActive && pointerController.isPointerModeActive) {
            pointerController.setPointerMode(false)
            onPointerStateChanged(false)
        }
        if (showMessage) {
            onToast("Element zapper cancelled")
        }
    }

    fun destroy() {
        handler.removeCallbacksAndMessages(null)
        isActive = false
        pendingConfirm = false
        activeWebView = null
        activeSiteDomain = ""
    }

    private fun scheduleHighlight(delayMs: Long) {
        handler.removeCallbacks(highlightRunnable)
        if (isActive) {
            handler.postDelayed(highlightRunnable, delayMs)
        }
    }

    private fun updateHoverHighlight() {
        val wv = activeWebView ?: return
        if (!isActive) return
        val coords = pointerController.getTipCssCoordinates(wv) ?: return
        val js = String.format(Locale.US, HIGHLIGHT_JS_TEMPLATE, coords.first, coords.second)
        wv.evaluateJavascript(js, null)
    }

    private fun captureAndHideElement() {
        val wv = activeWebView ?: return
        val site = activeSiteDomain
        val coords = pointerController.getTipCssCoordinates(wv) ?: return
        pendingConfirm = true

        val js = String.format(Locale.US, PICK_SELECTOR_JS_TEMPLATE, coords.first, coords.second)
        wv.evaluateJavascript(js) { rawResult ->
            pendingConfirm = false
            val rawSelector = unquoteJsString(rawResult)
            val safeSelector = BrowserPreferences.sanitizeCssSelector(rawSelector)
            if (safeSelector == null) {
                onToast("Cannot hide that element")
                return@evaluateJavascript
            }
            BrowserPreferences.addCustomCosmeticRule(context, site, safeSelector)
            val allSiteRules = BrowserPreferences.getCustomCosmeticRules(context, site)
            (ContentBlocker.engine as? FilterListAdBlockingEngine)
                ?.applyCustomCosmeticSelectors(wv, allSiteRules)
            cancel(showMessage = false)
            onToast("Element hidden on $site")
        }
    }

    private fun removeHighlightOverlay(webView: WebView?) {
        webView?.evaluateJavascript(
            "(function(){try{var h=document.getElementById('veyra-zapper-hl');if(h&&h.parentNode)h.parentNode.removeChild(h);}catch(e){}})();",
            null
        )
    }

    private fun unquoteJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val parsed = JSONTokener(raw).nextValue()
            parsed as? String
        } catch (_: Throwable) {
            raw.trim().removeSurrounding("\"")
        }
    }

    companion object {
        private const val HIGHLIGHT_JS_TEMPLATE = """
            (function(){
              try {
                var id = 'veyra-zapper-hl';
                var el = document.elementFromPoint(%1$.1f, %2$.1f);
                if (!el || el.id === id || el === document.body || el === document.documentElement) return;
                var r = el.getBoundingClientRect();
                var h = document.getElementById(id);
                if (!h) {
                  h = document.createElement('div');
                  h.id = id;
                  h.style.cssText = 'position:fixed;pointer-events:none;z-index:2147483647;border:2px solid #7C6BFF;background:rgba(124,107,255,0.22);box-sizing:border-box;border-radius:4px;';
                  (document.body || document.documentElement).appendChild(h);
                }
                h.style.left = r.left + 'px';
                h.style.top = r.top + 'px';
                h.style.width = r.width + 'px';
                h.style.height = r.height + 'px';
              } catch(e) {}
            })();
        """

        private const val PICK_SELECTOR_JS_TEMPLATE = """
            (function(){
              try {
                function esc(s){ return (window.CSS && CSS.escape) ? CSS.escape(s) : s.replace(/[^a-zA-Z0-9_-]/g,'\\$&'); }
                function goodClass(c){ return c && c.length > 2 && c.length < 40 && !/^(is-|has-|active|hover|focus|selected|open|css-|sc-|jsx-)/.test(c) && !/[0-9]{4,}/.test(c); }
                var hl = document.getElementById('veyra-zapper-hl');
                if (hl) hl.style.display = 'none';
                var el = document.elementFromPoint(%1$.1f, %2$.1f);
                if (hl) hl.style.display = '';
                if (!el || el === document.body || el === document.documentElement || el.tagName === 'VIDEO') return null;
                if (el.id && el.id.length < 64 && el.id !== 'veyra-zapper-hl') return '#' + esc(el.id);
                var parts = [];
                var cur = el;
                for (var d = 0; d < 4 && cur && cur !== document.body && cur !== document.documentElement; d++) {
                  if (cur.id && cur.id.length < 64 && d > 0) {
                    parts.unshift('#' + esc(cur.id));
                    break;
                  }
                  var tag = cur.tagName.toLowerCase();
                  var cls = [];
                  if (cur.classList) {
                    for (var i = 0; i < cur.classList.length && cls.length < 2; i++) {
                      if (goodClass(cur.classList[i])) cls.push('.' + esc(cur.classList[i]));
                    }
                  }
                  var seg = tag + cls.join('');
                  if (cur.parentElement) {
                    var sibs = cur.parentElement.children;
                    var same = 0, idx = 0;
                    for (var j = 0; j < sibs.length; j++) {
                      if (sibs[j].tagName === cur.tagName) {
                        same++;
                        if (sibs[j] === cur) idx = same;
                      }
                    }
                    if (same > 1 && idx > 0) seg += ':nth-of-type(' + idx + ')';
                  }
                  parts.unshift(seg);
                  var candidate = parts.join(' > ');
                  try { if (document.querySelectorAll(candidate).length === 1) return candidate; } catch(e) {}
                  cur = cur.parentElement;
                }
                return parts.join(' > ');
              } catch(e) { return null; }
            })();
        """
    }
}
