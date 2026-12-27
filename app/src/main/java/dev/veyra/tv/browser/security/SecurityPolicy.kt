package dev.veyra.tv.browser.security

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecList
import android.os.Build
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.veyra.tv.browser.filter.ContentBlocker

/**
 * Enforces security hardening and hardware acceleration on Android System WebView.
 * Complies with Veyra's privacy, performance, and TV display requirements:
 * - Restrict local file and universal content access
 * - Block mixed content
 * - Secure cookie persistence for OTT services
 * - Desktop and Leanback TV User-Agent profiles
 * - 60fps hardware acceleration, offscreen pre-rasterization, and high-performance caching
 * - Widevine DRM EME robustness fallback & HDCP policy shimming for OTT playback (Hotstar, etc.)
 * - Anti-popup & clickjacking neutralization
 */
object SecurityPolicy {

    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"

    const val TV_LEANBACK_USER_AGENT =
        "Mozilla/5.0 (Linux; GoogleTV 14; BRAVIA 4K UR2) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36 SmartTV/10.0"

    val PRIME_VIDEO_ALLOWED_ORIGINS: Set<String> = setOf(
        "https://*.primevideo.com",
        "https://primevideo.com",
        "https://*.amazon.in",
        "https://*.amazon.com"
    )

    const val PRIME_VIDEO_AD_SHIELD_SCRIPT = """
        (function() {
            try {
                if (window.__ssPvShield) return;
                window.__ssPvShield = true;

                var URL_RE = /\/(?:cdp\/)?getVideoAds(?:[?#]|$)/i;

                function pruneGetVideoAdsJson(rawText) {
                    try {
                        if (typeof rawText !== 'string' || !rawText) return null;
                        var data = JSON.parse(rawText);
                        if (!data || typeof data !== 'object' || !Array.isArray(data.playlist)) return null;
                        if (data.playlist.length === 0) return null;
                        data.playlist = [];
                        return JSON.stringify(data);
                    } catch (e) {
                        return null;
                    }
                }

                if (window.fetch) {
                    var origFetch = window.fetch;
                    window.fetch = function(input, init) {
                        var reqUrl = '';
                        try {
                            reqUrl = typeof input === 'string' ? input : ((input && input.url) || '');
                        } catch (e) {}
                        return origFetch.apply(this, arguments).then(function(response) {
                            try {
                                if (!response || !response.ok) return response;
                                var targetUrl = response.url || reqUrl;
                                if (!URL_RE.test(targetUrl)) return response;
                                var ct = (response.headers && response.headers.get('content-type')) || '';
                                if (ct && ct.toLowerCase().indexOf('json') === -1) return response;
                                return response.clone().text().then(function(text) {
                                    var rewritten = pruneGetVideoAdsJson(text);
                                    if (!rewritten) return response;
                                    var headers = new Headers(response.headers);
                                    headers.delete('content-length');
                                    headers.delete('content-encoding');
                                    var next = new Response(rewritten, {
                                        status: response.status,
                                        statusText: response.statusText,
                                        headers: headers
                                    });
                                    try { Object.defineProperty(next, 'url', { value: response.url }); } catch (e) {}
                                    return next;
                                }).catch(function() { return response; });
                            } catch (e) {
                                return response;
                            }
                        });
                    };
                }

                if (window.XMLHttpRequest && XMLHttpRequest.prototype) {
                    var proto = XMLHttpRequest.prototype;
                    var origOpen = proto.open;
                    proto.open = function(method, url) {
                        this.__ssPvAdReq = false;
                        this.__ssPvPruned = false;
                        this.__ssPvPrunedVal = undefined;
                        this.__ssPvPrunedText = undefined;
                        try {
                            this.__ssPvAdReq = URL_RE.test(String(url || ''));
                        } catch (e) {}
                        return origOpen.apply(this, arguments);
                    };

                    var respTextDesc = Object.getOwnPropertyDescriptor(proto, 'responseText');
                    if (respTextDesc && respTextDesc.get && respTextDesc.configurable) {
                        Object.defineProperty(proto, 'responseText', {
                            configurable: true,
                            enumerable: respTextDesc.enumerable,
                            get: function() {
                                try {
                                    var rt = this.responseType;
                                    if (rt !== '' && rt !== 'text') return respTextDesc.get.call(this);
                                    var val = respTextDesc.get.call(this);
                                    if (this.__ssPvAdReq && this.readyState === 4 && this.status >= 200 && this.status < 300) {
                                        if (this.__ssPvPrunedText !== undefined) return this.__ssPvPrunedText;
                                        var pruned = pruneGetVideoAdsJson(val);
                                        if (pruned !== null) {
                                            this.__ssPvPrunedText = pruned;
                                            return pruned;
                                        }
                                    }
                                    return val;
                                } catch (e) {
                                    return respTextDesc.get.call(this);
                                }
                            }
                        });
                    }

                    var respDesc = Object.getOwnPropertyDescriptor(proto, 'response');
                    if (respDesc && respDesc.get && respDesc.configurable) {
                        Object.defineProperty(proto, 'response', {
                            configurable: true,
                            enumerable: respDesc.enumerable,
                            get: function() {
                                try {
                                    var val = respDesc.get.call(this);
                                    if (this.__ssPvAdReq && this.readyState === 4 && this.status >= 200 && this.status < 300) {
                                        var rt = this.responseType;
                                        if (rt === 'json') {
                                            if (this.__ssPvPruned) return this.__ssPvPrunedVal;
                                            if (val && typeof val === 'object' && Array.isArray(val.playlist) && val.playlist.length > 0) {
                                                var cloned = Object.assign({}, val, { playlist: [] });
                                                this.__ssPvPruned = true;
                                                this.__ssPvPrunedVal = cloned;
                                                return cloned;
                                            }
                                        } else if (rt === '' || rt === 'text') {
                                            if (this.__ssPvPrunedText !== undefined) return this.__ssPvPrunedText;
                                            var pruned = pruneGetVideoAdsJson(val);
                                            if (pruned !== null) {
                                                this.__ssPvPrunedText = pruned;
                                                return pruned;
                                            }
                                        }
                                    }
                                    return val;
                                } catch (e) {
                                    return respDesc.get.call(this);
                                }
                            }
                        });
                    }
                }
            } catch (e) {}
        })();
    """

    const val YOUTUBE_AD_SHIELD_SCRIPT = """
        (function() {
            try {
                if (window.__veyra_yt_shield_active) return;
                window.__veyra_yt_shield_active = true;

                // 1. YouTube TV & Desktop Cosmetic Ad Hiding CSS
                var styleId = 'veyra-yt-tv-adblock-style';
                function injectYtAdStyle() {
                    var target = document.head || document.documentElement;
                    if (!target || document.getElementById(styleId)) return;
                    var st = document.createElement('style');
                    st.id = styleId;
                    st.textContent =
                        '[class*="companion"], [class*="ad-badge"], [class*="sponsored"], ' +
                        '[class*="action-companion"], [class*="qr-container"], ' +
                        '[aria-label*="advertisement" i], [aria-label*="sponsored" i], ' +
                        '.ytp-ad-overlay-container, ' +
                        '.ytp-ad-skip-button-container, .ytp-ad-text-overlay, .ytp-ad-image-overlay, ' +
                        'ytlr-survey-renderer, ytlr-ad-survey-renderer, ytlr-in-video-ad-survey-renderer, ' +
                        'ytd-ad-slot-renderer, .ytd-ad-slot-renderer, ' +
                        'ytd-banner-promo-renderer, .ytd-banner-promo-renderer, ' +
                        '#player-ads, #masthead-ad, .masthead-ad ' +
                        '{ opacity: 0 !important; pointer-events: none !important; } ' +
                        '#movie_player.ad-showing video, #movie_player.ad-interrupting video { opacity: 0 !important; } ' +
                        '@keyframes veyraSpin { from { transform: translate(-50%, -50%) rotate(0deg); } to { transform: translate(-50%, -50%) rotate(360deg); } } ' +
                        'html[data-veyra-skip-profile="1"] { background: #0B0B0B !important; } ' +
                        'html[data-veyra-skip-profile="1"] body { opacity: 0 !important; visibility: hidden !important; pointer-events: none !important; } ' +
                        'html[data-veyra-skip-profile="1"]::before { content: ""; position: fixed; top: calc(50% - 14px); left: 50%; width: 44px; height: 44px; border-radius: 50%; border: 3px solid rgba(255,255,255,0.14); border-top-color: #FFFFFF; box-sizing: border-box; transform: translate(-50%, -50%); animation: veyraSpin 0.78s linear infinite; z-index: 2147483647; pointer-events: none; will-change: transform; } ' +
                        'html[data-veyra-skip-profile="1"]::after { content: "LOADING"; position: fixed; top: calc(50% + 34px); left: 50%; transform: translateX(-50%); font-family: Roboto, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; font-size: 13px; font-weight: 600; letter-spacing: 0.24em; color: rgba(255,255,255,0.62); z-index: 2147483647; pointer-events: none; } ' +
                        'html[data-veyra-fade-in="1"] body { transition: opacity 240ms cubic-bezier(0.2, 0, 0, 1) !important; } ' +
                        'html[data-veyra-skip-profile="1"] ytlr-who-is-watching, html[data-veyra-skip-profile="1"] ytlr-who-is-watching-renderer, html[data-veyra-skip-profile="1"] ytlr-account-selector, html[data-veyra-skip-profile="1"] ytlr-account-selector-renderer, html[data-veyra-skip-profile="1"] [class*="who-is-watching"], html[data-veyra-skip-profile="1"] [id*="who-is-watching"] { opacity: 0 !important; visibility: hidden !important; pointer-events: none !important; } ' +
                        '.ytp-cued-thumbnail-overlay, .ytp-cued-thumbnail-overlay-image, .ytp-spinner, .ytp-spinner-container { opacity: 1 !important; visibility: visible !important; }';
                    target.appendChild(st);
                }
                injectYtAdStyle();
                if (!document.getElementById(styleId)) {
                    document.addEventListener('DOMContentLoaded', injectYtAdStyle, { once: true });
                }

                // 8b. Hide Chromium's native shadow-DOM video play/loader overlay on OTT players
                if (/(^|\.)((jio)?hotstar\.(com|in)|youtube\.com)$/i.test(location.hostname)) {
                    (function() {
                        function injectOverlayHideStyle() {
                            var target = document.head || document.documentElement;
                            if (!target || document.getElementById('veyra-hide-native-video-overlay')) return;
                            var s = document.createElement('style');
                            s.id = 'veyra-hide-native-video-overlay';
                            s.textContent = 'video::-webkit-media-controls-overlay-play-button, video::-webkit-media-controls-start-playback-button { display: none !important; opacity: 0 !important; pointer-events: none !important; -webkit-appearance: none !important; }';
                            target.appendChild(s);
                        }
                        injectOverlayHideStyle();
                        if (!document.getElementById('veyra-hide-native-video-overlay')) {
                            document.addEventListener('DOMContentLoaded', injectOverlayHideStyle, { once: true });
                        }
                    })();
                }

                // 2. Brave-Style Pre-Parse JSON Ad Pruning (fetch, XHR, and ytInitialPlayerResponse)
                if (!window.__veyra_json_prune_installed) {
                    window.__veyra_json_prune_installed = true;

                    var YOUTUBE_SURVEY_RENDERER_KEYS = {
                        surveyTriggerRenderer: 1,
                        inVideoAdSurveyRenderer: 1,
                        surveyRenderer: 1,
                        multiChoiceQuestionRenderer: 1
                    };
                    var SURVEY_RENDERER_KEY_RE = /survey.*renderer/i;
                    var YOUTUBE_SKIP_WALK_KEYS = {
                        streamingData: 1,
                        videoDetails: 1,
                        microformat: 1,
                        captions: 1
                    };

                    function isSurveyRendererKey(k) {
                        return !!(YOUTUBE_SURVEY_RENDERER_KEYS[k] || SURVEY_RENDERER_KEY_RE.test(k));
                    }

                    function stripNestedSurveys(node, depth) {
                        if (!node || typeof node !== 'object' || depth > 16) return false;
                        var modified = false;
                        if (Array.isArray(node)) {
                            for (var i = node.length - 1; i >= 0; i--) {
                                var item = node[i];
                                if (item && typeof item === 'object') {
                                    var dropItem = false;
                                    for (var sk in item) {
                                        if (Object.prototype.hasOwnProperty.call(item, sk) && isSurveyRendererKey(sk)) {
                                            dropItem = true;
                                            break;
                                        }
                                    }
                                    if (dropItem) {
                                        node.splice(i, 1);
                                        modified = true;
                                        continue;
                                    }
                                    if (stripNestedSurveys(item, depth + 1)) modified = true;
                                }
                            }
                            return modified;
                        }
                        for (var k in node) {
                            if (!Object.prototype.hasOwnProperty.call(node, k)) continue;
                            if (k === 'adPlacements' || k === 'playerAds' || k === 'adSlots') {
                                var adVal = node[k];
                                if (adVal && (!Array.isArray(adVal) || adVal.length)) {
                                    node[k] = [];
                                    modified = true;
                                }
                                continue;
                            }
                            if (k === 'adBreakParams' || k === 'adBreakHeartbeatParams' || k === 'adThrottles' || k === 'playerLegacyDesktopWatchAdsRenderer' || isSurveyRendererKey(k)) {
                                delete node[k];
                                modified = true;
                                continue;
                            }
                            if (k === 'playerConfig' && node[k] && typeof node[k] === 'object' && node[k].adConfig) {
                                delete node[k].adConfig;
                                modified = true;
                            }
                            if (YOUTUBE_SKIP_WALK_KEYS[k]) continue;
                            var val = node[k];
                            if (val && typeof val === 'object') {
                                if (stripNestedSurveys(val, depth + 1)) modified = true;
                            }
                        }
                        return modified;
                    }

                    var AD_OR_SURVEY_MARKER_RE = /adPlacements|playerAds|adSlots|adBreakParams|adBreakHeartbeatParams|adThrottles|playerLegacyDesktopWatchAdsRenderer|adConfig|survey/i;

                    function isYouTubeAdEndpoint(u) {
                        var s = typeof u === 'string' ? u : (u && u.url) || '';
                        return !!(s && (
                            s.indexOf('/youtubei/v1/player') !== -1 ||
                            s.indexOf('/youtubei/v1/next') !== -1 ||
                            s.indexOf('/youtubei/v1/ad_break') !== -1 ||
                            s.indexOf('/youtubei/v1/get_watch') !== -1 ||
                            s.indexOf('/youtubei/v1/reel/reel_item_watch') !== -1
                        ));
                    }

                    function cleanPlayerDataWithFlag(data) {
                        if (!data || typeof data !== 'object') return false;
                        var modified = false;
                        try {
                            if (data.adPlacements && (!Array.isArray(data.adPlacements) || data.adPlacements.length)) { data.adPlacements = []; modified = true; }
                            if (data.playerAds && (!Array.isArray(data.playerAds) || data.playerAds.length)) { data.playerAds = []; modified = true; }
                            if (data.adSlots && (!Array.isArray(data.adSlots) || data.adSlots.length)) { data.adSlots = []; modified = true; }
                            if (data.adBreakParams) { delete data.adBreakParams; modified = true; }
                            if (data.adBreakHeartbeatParams) { delete data.adBreakHeartbeatParams; modified = true; }
                            if (data.adThrottles) { delete data.adThrottles; modified = true; }
                            if (data.playerLegacyDesktopWatchAdsRenderer) { delete data.playerLegacyDesktopWatchAdsRenderer; modified = true; }
                            if (data.playerConfig && data.playerConfig.adConfig) { delete data.playerConfig.adConfig; modified = true; }
                            if (stripNestedSurveys(data, 0)) modified = true;
                        } catch(e) {}
                        return modified;
                    }

                    function cleanPlayerData(data) {
                        cleanPlayerDataWithFlag(data);
                        return data;
                    }

                    // 1b. Definitive Back/Exit, History Route Guard, Profile Auto-Bypass & Media Key Bridge
                    var userRequestedAccountSwitch = false;
                    var lastSeenHash = location.hash || '';

                    function markAccountSwitchIntent(target) {
                        try {
                            if (!target || !target.closest) return;
                            var item = target.closest('[role="button"], button, ytlr-guide-entry-renderer, ytlr-button-renderer');
                            if (!item) return;
                            var label = ((item.getAttribute('aria-label') || '') + ' ' + (item.textContent || '')).toLowerCase();
                            if (label.indexOf('switch account') !== -1 || (label.indexOf('accounts') !== -1 && !!item.closest('ytlr-guide, [id*="guide"]'))) {
                                userRequestedAccountSwitch = true;
                                window.__veyra_profile_auto_selected = false;
                                clearSkipProfileMask();
                            }
                        } catch(e) {}
                    }

                    document.addEventListener('click', function(e) {
                        markAccountSwitchIntent(e && e.target);
                    }, true);
                    document.addEventListener('keydown', function(e) {
                        if (e && (e.key === 'Enter' || e.keyCode === 13)) {
                            markAccountSwitchIntent(document.activeElement || e.target);
                        }
                    }, true);

                    function handleProfileRouteGuard(nextUrlOrHash) {
                        try {
                            var s = String(nextUrlOrHash || location.hash || '').toLowerCase();
                            if (!userRequestedAccountSwitch && s.indexOf('who-is-watching') !== -1) {
                                // Only intercept Back-triggered redirects back to who-is-watching after Home was already seen
                                if (window.__veyra_yt_home_seen && window.__veyraYtBridge && typeof window.__veyraYtBridge.postMessage === 'function') {
                                    window.__veyraYtBridge.postMessage(JSON.stringify({ type: 'exitToBrowserHome' }));
                                    return true;
                                }
                                if (typeof setSkipProfileMask === 'function') setSkipProfileMask();
                            }
                            var h = (location.hash || '').toLowerCase();
                            if (h === '#/' || h.indexOf('#/browse') === 0 || h.indexOf('c=fewhat_to_watch') !== -1) {
                                window.__veyra_yt_home_seen = true;
                            }
                        } catch(e) {}
                        return false;
                    }

                    try {
                        var origPushState = history.pushState;
                        history.pushState = function(state, title, url) {
                            if (handleProfileRouteGuard(url)) return;
                            return origPushState.apply(this, arguments);
                        };
                        var origReplaceState = history.replaceState;
                        history.replaceState = function(state, title, url) {
                            if (handleProfileRouteGuard(url)) return;
                            return origReplaceState.apply(this, arguments);
                        };
                    } catch(e) {}

                    function scrubProfileHistory() {
                        try {
                            var curHash = location.hash || '';
                            if (handleProfileRouteGuard(curHash)) return;
                            if (lastSeenHash.indexOf('who-is-watching') !== -1 && curHash.indexOf('who-is-watching') === -1) {
                                history.replaceState(null, '', location.pathname + (curHash || '#/'));
                            }
                            lastSeenHash = curHash;
                        } catch(e) {}
                    }
                    window.addEventListener('hashchange', scrubProfileHistory, true);
                    window.addEventListener('popstate', scrubProfileHistory, true);

                    var skipProfileMaskTimer = null;
                    var skipProfilePostClickAt = 0;
                    var bootWantsWatch = (location.hash || '').toLowerCase().indexOf('#/watch') === 0;
                    var PROFILE_PICKER_SEL = 'ytlr-who-is-watching, ytlr-who-is-watching-renderer, ytlr-account-selector, ytlr-account-selector-renderer, [class*="who-is-watching"], [id*="who-is-watching"]';
                    function isWatchVideoPlaying() {
                        try {
                            var v = document.querySelector('video');
                            return !!(v && !v.paused && v.readyState >= 2 && v.currentTime > 0);
                        } catch(e) {
                            return false;
                        }
                    }
                    function setSkipProfileMask() {
                        try {
                            if (location.pathname.indexOf('/tv') !== 0) return;
                            if (userRequestedAccountSwitch || window.__veyra_profile_auto_selected) return;
                            var root = document.documentElement;
                            if (!root) return;
                            root.setAttribute('data-veyra-skip-profile', '1');
                            if (skipProfileMaskTimer === null) {
                                skipProfileMaskTimer = setTimeout(clearSkipProfileMask, bootWantsWatch ? 22000 : 10000);
                            }
                        } catch(e) {}
                    }
                    function clearSkipProfileMask() {
                        try {
                            if (skipProfileMaskTimer !== null) {
                                clearTimeout(skipProfileMaskTimer);
                                skipProfileMaskTimer = null;
                            }
                            var root = document.documentElement;
                            if (root && root.getAttribute('data-veyra-skip-profile') === '1') {
                                root.setAttribute('data-veyra-fade-in', '1');
                                root.removeAttribute('data-veyra-skip-profile');
                                setTimeout(function() {
                                    try {
                                        if (document.documentElement) {
                                            document.documentElement.removeAttribute('data-veyra-fade-in');
                                        }
                                    } catch(e) {}
                                }, 300);
                            }
                        } catch(e) {}
                    }
                    function maybeClearAfterProfileClick() {
                        if (userRequestedAccountSwitch) {
                            clearSkipProfileMask();
                            return;
                        }
                        var pickerStillThere = !!document.querySelector(PROFILE_PICKER_SEL);
                        var elapsed = Date.now() - skipProfilePostClickAt;
                        if (bootWantsWatch && !isWatchVideoPlaying() && elapsed < 16000) {
                            setTimeout(maybeClearAfterProfileClick, 100);
                            return;
                        }
                        if (!pickerStillThere || elapsed >= 1800) {
                            clearSkipProfileMask();
                        } else {
                            setTimeout(maybeClearAfterProfileClick, 100);
                        }
                    }

                    function tryAutoBypassProfilePicker() {
                        try {
                            if (location.pathname.indexOf('/tv') !== 0) return false;
                            if (userRequestedAccountSwitch) {
                                clearSkipProfileMask();
                                return false;
                            }
                            if (window.__veyra_profile_auto_selected) {
                                // Keep the loader visible until picker unmounts (and video starts if resuming #/watch)
                                if (skipProfilePostClickAt > 0 &&
                                    document.documentElement &&
                                    document.documentElement.getAttribute('data-veyra-skip-profile') === '1') {
                                    var elapsed = Date.now() - skipProfilePostClickAt;
                                    var readyToReveal = bootWantsWatch
                                        ? (isWatchVideoPlaying() || elapsed >= 16000)
                                        : (!document.querySelector(PROFILE_PICKER_SEL) || elapsed >= 1800);
                                    if (readyToReveal) {
                                        clearSkipProfileMask();
                                    }
                                }
                                return false;
                            }
                            var h = (location.hash || '').toLowerCase();
                            var pickerRoot = document.querySelector(PROFILE_PICKER_SEL);
                            var hasHomeShell = !!document.querySelector('ytlr-pivot-bar-renderer, ytlr-guide, #movie_player');
                            var looseAvatarPicker = !hasHomeShell && !!document.querySelector('ytlr-avatar-lockup-renderer');
                            if (h.indexOf('who-is-watching') === -1 && !pickerRoot && !looseAvatarPicker) {
                                if (bootWantsWatch) {
                                    if (isWatchVideoPlaying()) clearSkipProfileMask();
                                } else if (hasHomeShell) {
                                    clearSkipProfileMask();
                                }
                                return false;
                            }
                            setSkipProfileMask();
                            var scope = pickerRoot || document;
                            var candidates = scope.querySelectorAll('ytlr-avatar-lockup-renderer, ytlr-button-renderer, [role="button"], button');
                            for (var i = 0; i < candidates.length; i++) {
                                var el = candidates[i];
                                if (!el || el.offsetWidth === 0 || el.offsetHeight === 0) continue;
                                var txt = ((el.getAttribute('aria-label') || '') + ' ' + (el.textContent || '')).toLowerCase().trim();
                                if (!txt) continue;
                                if (txt.indexOf('add account') !== -1 || txt.indexOf('guest') !== -1 ||
                                    txt.indexOf('signed out') !== -1 || txt.indexOf('sign in') !== -1) {
                                    continue;
                                }
                                window.__veyra_profile_auto_selected = true;
                                try { el.focus(); } catch(e) {}
                                try {
                                    el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
                                    el.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
                                } catch(e) {}
                                try { el.click(); } catch(e) {}
                                skipProfilePostClickAt = Date.now();
                                setTimeout(maybeClearAfterProfileClick, 150);
                                return true;
                            }
                        } catch(e) {}
                        return false;
                    }

                    // Continuous MutationObserver + 100ms retry up to 8s on initial boot for async profile picker
                    (function startProfileObserver() {
                        try {
                            setSkipProfileMask();
                            var obsStopAt = Date.now() + 8000;
                            var obsAttached = false;
                            var profileObs = new MutationObserver(function() {
                                setSkipProfileMask();
                                if (tryAutoBypassProfilePicker() || Date.now() > obsStopAt) {
                                    try { profileObs.disconnect(); } catch(e) {}
                                }
                            });
                            function attachObs() {
                                if (obsAttached) return;
                                var rootTarget = document.documentElement || document.body;
                                if (rootTarget) {
                                    obsAttached = true;
                                    setSkipProfileMask();
                                    profileObs.observe(rootTarget, { childList: true, subtree: true });
                                }
                            }
                            attachObs();
                            if (!obsAttached) {
                                document.addEventListener('DOMContentLoaded', attachObs, { once: true });
                            }
                            var retryTimer = setInterval(function() {
                                attachObs();
                                if (tryAutoBypassProfilePicker() || Date.now() > obsStopAt) {
                                    clearInterval(retryTimer);
                                    try { profileObs.disconnect(); } catch(e) {}
                                }
                            }, 100);
                        } catch(e) {}
                    })();

                    // Inverted Back Heuristic: ONLY dispatch Escape when unambiguously inside an active sub-view;
                    // in ALL other states (Home, browse, who-is-watching, left nav rail), exit directly to Browser Home.
                    window.__veyraHandleBackOrExit = function() {
                        try {
                            var h = (location.hash || '').toLowerCase();
                            var p = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
                            var v = p ? p.querySelector('video') : document.querySelector('video');
                            var isVideoVisible = !!(p && p.offsetWidth > 300 && v && v.getBoundingClientRect && v.getBoundingClientRect().width > 300);
                            var isActiveWatch = h.indexOf('#/watch') === 0 || isVideoVisible;

                            var activeEl = document.activeElement;
                            var activeTag = activeEl && activeEl.tagName ? activeEl.tagName.toUpperCase() : '';
                            var isSearch = h.indexOf('#/search') === 0 || h.indexOf('#/results') === 0 ||
                                activeTag === 'INPUT' || activeTag === 'TEXTAREA';

                            var isDeepSubPage = h.indexOf('#/channel') === 0 || h.indexOf('#/playlist') === 0 || h.indexOf('#/settings') === 0;
                            var dialog = document.querySelector('ytlr-dialog-renderer, [role="dialog"]');
                            var isModalOpen = !!(dialog && dialog.offsetWidth > 0 && dialog.offsetHeight > 0);

                            if (isActiveWatch || isSearch || isDeepSubPage || isModalOpen) {
                                var target = activeEl || document.body || document.documentElement;
                                if (target) {
                                    ['keydown', 'keyup'].forEach(function(type) {
                                        target.dispatchEvent(new KeyboardEvent(type, {
                                            key: 'Escape',
                                            code: 'Escape',
                                            keyCode: 27,
                                            which: 27,
                                            bubbles: true,
                                            cancelable: true
                                        }));
                                    });
                                }
                                return true;
                            }

                            if (window.__veyraYtBridge && typeof window.__veyraYtBridge.postMessage === 'function') {
                                window.__veyraYtBridge.postMessage(JSON.stringify({ type: 'exitToBrowserHome' }));
                            }
                            return true;
                        } catch(e) {
                            if (window.__veyraYtBridge && typeof window.__veyraYtBridge.postMessage === 'function') {
                                window.__veyraYtBridge.postMessage(JSON.stringify({ type: 'exitToBrowserHome' }));
                            }
                            return true;
                        }
                    };
                    window.__veyraDispatchEscape = window.__veyraHandleBackOrExit;

                    window.__veyraDispatchMediaKey = function(key, code, keyCode, shiftKey) {
                        try {
                            var target = document.activeElement || document.body || document.documentElement;
                            if (!target) return;
                            ['keydown', 'keyup'].forEach(function(type) {
                                target.dispatchEvent(new KeyboardEvent(type, {
                                    key: key,
                                    code: code,
                                    keyCode: keyCode,
                                    which: keyCode,
                                    shiftKey: !!shiftKey,
                                    bubbles: true,
                                    cancelable: true
                                }));
                            });
                        } catch(e) {}
                    };

                    // 2a. Intercept window.fetch for /youtubei/v1/player, /youtubei/v1/next, and /youtubei/v1/ad_break
                    var origFetch = window.fetch;
                    if (origFetch) {
                        window.fetch = function(input, init) {
                            var url = '';
                            if (typeof input === 'string') {
                                url = input;
                            } else if (input && typeof input === 'object') {
                                if (input.url) {
                                    url = input.url;
                                } else if (input.href) {
                                    url = input.href;
                                } else if (typeof input.toString === 'function') {
                                    url = input.toString();
                                }
                            }
                            return origFetch.apply(this, arguments).then(function(response) {
                                var respUrl = (response && response.url) ? response.url : '';
                                if (isYouTubeAdEndpoint(url) || isYouTubeAdEndpoint(respUrl)) {
                                    return response.clone().text().then(function(text) {
                                        try {
                                            if (text && AD_OR_SURVEY_MARKER_RE.test(text)) {
                                                var data = JSON.parse(text);
                                                if (data) {
                                                    var modified = cleanPlayerDataWithFlag(data);
                                                    if (modified) {
                                                        var newHeaders = new Headers(response.headers);
                                                        newHeaders.delete('content-length');
                                                        newHeaders.delete('content-encoding');
                                                        var modifiedResp = new Response(JSON.stringify(data), {
                                                            status: response.status,
                                                            statusText: response.statusText,
                                                            headers: newHeaders
                                                        });
                                                        try {
                                                            Object.defineProperty(modifiedResp, 'url', { value: response.url });
                                                        } catch(e) {}
                                                        return modifiedResp;
                                                    }
                                                }
                                            }
                                        } catch(e) {}
                                        return response;
                                    }).catch(function() { return response; });
                                }
                                return response;
                            });
                        };
                    }

                    // 2b. Intercept XMLHttpRequest.prototype getters so pruning is independent of listener order
                    if (window.XMLHttpRequest && XMLHttpRequest.prototype) {
                        var xhrProto = XMLHttpRequest.prototype;
                        var origXhrOpen = xhrProto.open;
                        xhrProto.open = function(method, url) {
                            this.__veyraYtAdReq = false;
                            this.__veyraYtPrunedText = undefined;
                            this.__veyraYtPrunedObj = false;
                            try {
                                this.__veyraYtAdReq = isYouTubeAdEndpoint(url && url.toString ? url.toString() : url);
                            } catch(e) {}
                            return origXhrOpen.apply(this, arguments);
                        };

                        function pruneXhrText(xhr, rawText) {
                            if (typeof rawText !== 'string' || !rawText) return rawText;
                            if (xhr.__veyraYtPrunedText !== undefined) return xhr.__veyraYtPrunedText;
                            if (AD_OR_SURVEY_MARKER_RE.test(rawText)) {
                                try {
                                    var data = JSON.parse(rawText);
                                    if (data && cleanPlayerDataWithFlag(data)) {
                                        xhr.__veyraYtPrunedText = JSON.stringify(data);
                                        return xhr.__veyraYtPrunedText;
                                    }
                                } catch(e) {}
                            }
                            xhr.__veyraYtPrunedText = rawText;
                            return rawText;
                        }

                        var xhrRespTextDesc = Object.getOwnPropertyDescriptor(xhrProto, 'responseText');
                        if (xhrRespTextDesc && xhrRespTextDesc.get && xhrRespTextDesc.configurable) {
                            Object.defineProperty(xhrProto, 'responseText', {
                                configurable: true,
                                enumerable: xhrRespTextDesc.enumerable,
                                get: function() {
                                    var xhr = this;
                                    var rt = xhr.responseType;
                                    if (rt !== '' && rt !== 'text') return xhrRespTextDesc.get.call(xhr);
                                    var val = xhrRespTextDesc.get.call(xhr);
                                    try {
                                        if (xhr.readyState === 4 && xhr.status === 200 &&
                                            (xhr.__veyraYtAdReq || isYouTubeAdEndpoint(xhr.responseURL))) {
                                            return pruneXhrText(xhr, val);
                                        }
                                    } catch(e) {}
                                    return val;
                                }
                            });
                        }

                        var xhrRespDesc = Object.getOwnPropertyDescriptor(xhrProto, 'response');
                        if (xhrRespDesc && xhrRespDesc.get && xhrRespDesc.configurable) {
                            Object.defineProperty(xhrProto, 'response', {
                                configurable: true,
                                enumerable: xhrRespDesc.enumerable,
                                get: function() {
                                    var xhr = this;
                                    var val = xhrRespDesc.get.call(xhr);
                                    try {
                                        if (xhr.readyState === 4 && xhr.status === 200 &&
                                            (xhr.__veyraYtAdReq || isYouTubeAdEndpoint(xhr.responseURL))) {
                                            if (xhr.responseType === 'json') {
                                                if (!xhr.__veyraYtPrunedObj && val && typeof val === 'object') {
                                                    xhr.__veyraYtPrunedObj = true;
                                                    cleanPlayerDataWithFlag(val);
                                                }
                                                return val;
                                            }
                                            if (!xhr.responseType || xhr.responseType === 'text') {
                                                return pruneXhrText(xhr, val);
                                            }
                                        }
                                    } catch(e) {}
                                    return val;
                                }
                            });
                        }
                    }

                    // 2c. Intercept ytInitialPlayerResponse & ytInitialData on window
                    var _ytInitialPlayerResponse = cleanPlayerData(window.ytInitialPlayerResponse);
                    try {
                        Object.defineProperty(window, 'ytInitialPlayerResponse', {
                            get: function() { return _ytInitialPlayerResponse; },
                            set: function(v) { _ytInitialPlayerResponse = cleanPlayerData(v); },
                            configurable: true,
                            enumerable: true
                        });
                    } catch(e) {}

                    var _ytInitialData = cleanPlayerData(window.ytInitialData);
                    try {
                        Object.defineProperty(window, 'ytInitialData', {
                            get: function() { return _ytInitialData; },
                            set: function(v) { _ytInitialData = cleanPlayerData(v); },
                            configurable: true,
                            enumerable: true
                        });
                    } catch(e) {}

                    try {
                        var origDefine = Object.defineProperty;
                        Object.defineProperty = function(obj, prop, desc) {
                            if (obj === window && desc) {
                                if (prop === 'ytInitialPlayerResponse' || prop === 'ytInitialData') {
                                    if ('value' in desc) {
                                        desc.value = cleanPlayerData(desc.value);
                                    }
                                    if (desc.set) {
                                        var origSet = desc.set;
                                        desc.set = function(v) { return origSet.call(this, cleanPlayerData(v)); };
                                    }
                                }
                            }
                            return origDefine.apply(this, arguments);
                        };
                    } catch(e) {}
                    // 2d. Fast-guarded JSON.parse hook on YouTube origins to catch embedded/worker-passed player payloads
                    try {
                        var origYtJsonParse = JSON.parse;
                        JSON.parse = function(text, reviver) {
                            var res = origYtJsonParse.call(this, text, reviver);
                            try {
                                if (typeof text === 'string' && res && typeof res === 'object' &&
                                    (text.indexOf('adPlacements') !== -1 ||
                                     text.indexOf('playerAds') !== -1 ||
                                     text.indexOf('adSlots') !== -1 ||
                                     text.indexOf('adBreakParams') !== -1 ||
                                     text.indexOf('adBreakHeartbeatParams') !== -1 ||
                                     text.indexOf('adThrottles') !== -1)) {
                                    cleanPlayerDataWithFlag(res);
                                }
                            } catch(e) {}
                            return res;
                        };
                    } catch(e) {}
                }
                var adWasPlaying = false;
                var adFastPollTimer = null;

                function scheduleAdFastPoll() {
                    if (adFastPollTimer !== null) return;
                    adFastPollTimer = setTimeout(function() {
                        adFastPollTimer = null;
                        scanAndSkipAds();
                    }, 80);
                }

                function scanAndSkipAds() {
                    try {
                        scrubProfileHistory();
                        tryAutoBypassProfilePicker();
                        var video = document.querySelector('video');
                        if (!video) return;
                        if (typeof bootWantsWatch !== 'undefined' && bootWantsWatch &&
                            document.documentElement &&
                            document.documentElement.getAttribute('data-veyra-skip-profile') === '1' &&
                            !video.paused && video.readyState >= 2 && video.currentTime > 0) {
                            clearSkipProfileMask();
                        }

                        attachVideoTriggers(video);
                        setupPlayerObserver();

                        var player = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
                        var hasAdClass = player ? (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting')) : false;
                        if (!hasAdClass) {
                            hasAdClass = document.querySelector('.ad-showing, .ad-interrupting, [class*="ytp-ad-player-overlay"]') !== null;
                        }

                        // Skip button check (targeted selectors only; no generic button/div scanning)
                        var skipBtn = document.querySelector(
                            'ytlr-skip-ad-button, .ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, ' +
                            '.videoAdUiSkipButton, [id*="skip-button"], button[class*="skipButton"]'
                        );
                        if (skipBtn) {
                            try { skipBtn.click(); } catch(e) {}
                        }

                        // Lightweight survey skip fallback for YouTube TV (preserves Leanback focus)
                        var hasActiveSurveyOverlay = false;
                        if (location.pathname.indexOf('/tv') === 0) {
                            var surveyEl = document.querySelector(
                                '.ytp-ad-survey-player-overlay, .ytp-ad-survey-questions, ' +
                                '.ytp-ad-survey-interstitial, ytlr-survey-renderer, ' +
                                'ytlr-ad-survey-renderer, ytlr-in-video-ad-survey-renderer, ' +
                                'ytlr-ad-overlay-renderer'
                            );
                            if (surveyEl && (surveyEl.offsetWidth > 0 || surveyEl.offsetHeight > 0 || (surveyEl.getClientRects && surveyEl.getClientRects().length > 0))) {
                                hasActiveSurveyOverlay = true;
                                var surveySkip = surveyEl.querySelector(
                                    'ytlr-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button, [aria-label*="Skip" i]'
                                );
                                if (!surveySkip) {
                                    var surveyBtns = surveyEl.querySelectorAll('button, [role="button"], ytlr-button-renderer');
                                    for (var bi = 0; bi < surveyBtns.length; bi++) {
                                        var sb = surveyBtns[bi];
                                        if (!sb || (sb.offsetWidth === 0 && sb.offsetHeight === 0)) continue;
                                        var stxt = (sb.textContent || '').trim();
                                        if (/^skip/i.test(stxt)) {
                                            surveySkip = sb;
                                            break;
                                        }
                                    }
                                }
                                if (surveySkip && (surveySkip.offsetWidth > 0 || surveySkip.offsetHeight > 0 || (surveySkip.getClientRects && surveySkip.getClientRects().length > 0))) {
                                    var prevFocus = document.activeElement;
                                    try { surveySkip.click(); } catch(e) {}
                                    if (prevFocus && prevFocus !== document.activeElement &&
                                        document.contains(prevFocus) && !surveyEl.contains(prevFocus) &&
                                        typeof prevFocus.focus === 'function') {
                                        try { prevFocus.focus({ preventScroll: true }); }
                                        catch(e) { try { prevFocus.focus(); } catch(e2) {} }
                                    }
                                }
                            }
                        }

                        if (player && typeof player.skipAd === 'function') {
                            try { player.skipAd(); } catch(e) {}
                        }

                        var adOrSurveyActive = hasAdClass || hasActiveSurveyOverlay;
                        if (adOrSurveyActive) {
                            if (!adWasPlaying) {
                                video.__veyraSavedAudio = {
                                    muted: !!video.muted,
                                    volume: Number.isFinite(video.volume) ? video.volume : 1.0,
                                    playbackRate: (Number.isFinite(video.playbackRate) && video.playbackRate > 0) ? video.playbackRate : 1.0
                                };
                            }
                            adWasPlaying = true;
                            scheduleAdFastPoll();
                            if (typeof video.__veyraCancelReveal === 'function') {
                                try { video.__veyraCancelReveal(); } catch(e) {}
                            }
                            video.style.setProperty('opacity', '0', 'important');
                            // Zero-blip mute immediately before skip/seek settles
                            video.muted = true;
                            // Safe fast-forward fallback as soon as metadata is ready (16x -> 4x)
                            if (video.readyState >= 1) {
                                try {
                                    video.playbackRate = 16;
                                } catch(e) {
                                    try { video.playbackRate = 4; } catch(e2) {}
                                }
                            }

                            // Clean ended event trigger (never override active SponsorBlock segment skips)
                            var sbSkipActive = Date.now() < (window.__veyra_sb_skip_until || 0);
                            if (hasAdClass && !sbSkipActive && !video.seeking && video.readyState >= 1 && Number.isFinite(video.duration) && video.duration > 0) {
                                var adSig = (video.currentSrc || '') + '|' + Math.round(video.duration * 100);
                                var targetTime = Math.max(0, video.duration - 0.05);
                                var now = Date.now();
                                if (video.__veyraLastAdSig !== adSig) {
                                    video.__veyraLastAdSig = adSig;
                                    video.__veyraAdSeekTries = 0;
                                    video.__veyraAdLastSeekAt = 0;
                                }
                                if (video.currentTime < targetTime - 0.25 &&
                                    (video.__veyraAdSeekTries || 0) < 4 &&
                                    (now - (video.__veyraAdLastSeekAt || 0)) >= 300) {
                                    video.__veyraAdSeekTries = (video.__veyraAdSeekTries || 0) + 1;
                                    video.__veyraAdLastSeekAt = now;
                                    try { video.currentTime = targetTime; } catch(e) {}
                                }
                            }
                        } else if (adWasPlaying) {
                            adWasPlaying = false;
                            if (adFastPollTimer !== null) {
                                clearTimeout(adFastPollTimer);
                                adFastPollTimer = null;
                            }
                            video.__veyraLastAdSig = null;
                            video.__veyraAdSeekTries = 0;
                            video.__veyraAdLastSeekAt = 0;
                            video.style.setProperty('opacity', '0', 'important');
                            var savedAudio = video.__veyraSavedAudio;
                            video.__veyraSavedAudio = null;
                            if (savedAudio) {
                                try { video.muted = savedAudio.muted; } catch(e) {}
                                try { video.volume = savedAudio.volume; } catch(e) {}
                                try { video.playbackRate = savedAudio.playbackRate; } catch(e) {}
                            } else {
                                video.muted = false;
                                video.playbackRate = 1.0;
                            }

                            var revealed = false;
                            var revealFallbackTimer = null;
                            var frameAdvanceTimer = null;
                            var rvfcId = null;
                            var initialPresented = null;

                            function isAdActiveNow() {
                                var p = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
                                return !!(p && (p.classList.contains('ad-showing') || p.classList.contains('ad-interrupting')));
                            }

                            function cleanupReveal(keepHidden) {
                                if (revealed) return;
                                revealed = true;
                                if (revealFallbackTimer) {
                                    clearTimeout(revealFallbackTimer);
                                    revealFallbackTimer = null;
                                }
                                if (frameAdvanceTimer) {
                                    clearTimeout(frameAdvanceTimer);
                                    frameAdvanceTimer = null;
                                }
                                if (rvfcId !== null && typeof video.cancelVideoFrameCallback === 'function') {
                                    try { video.cancelVideoFrameCallback(rvfcId); } catch(e) {}
                                    rvfcId = null;
                                }
                                video.removeEventListener('playing', onFreshMediaEvent, true);
                                video.removeEventListener('loadeddata', onFreshMediaEvent, true);
                                video.removeEventListener('canplay', onFreshMediaEvent, true);
                                video.__veyraCancelReveal = null;
                                if (!keepHidden) {
                                    video.style.removeProperty('opacity');
                                }
                            }

                            function revealVideo() {
                                cleanupReveal(isAdActiveNow());
                            }

                            video.__veyraCancelReveal = function() {
                                cleanupReveal(true);
                            };

                            function waitOneDecodedFrame() {
                                if (revealed || isAdActiveNow()) return;
                                if (typeof video.requestVideoFrameCallback === 'function') {
                                    if (!frameAdvanceTimer) {
                                        frameAdvanceTimer = setTimeout(revealVideo, 150);
                                    }
                                    rvfcId = video.requestVideoFrameCallback(function() {
                                        revealVideo();
                                    });
                                } else {
                                    requestAnimationFrame(revealVideo);
                                }
                            }

                            function onFreshMediaEvent() {
                                if (revealed || isAdActiveNow()) return;
                                if (video.readyState >= 3 && !video.paused) {
                                    waitOneDecodedFrame();
                                }
                            }

                            function watchFrameAdvance() {
                                if (revealed || isAdActiveNow()) return;
                                if (typeof video.requestVideoFrameCallback === 'function') {
                                    rvfcId = video.requestVideoFrameCallback(function(now, meta) {
                                        if (revealed || isAdActiveNow()) return;
                                        var pf = (meta && typeof meta.presentedFrames === 'number') ? meta.presentedFrames : null;
                                        if (initialPresented === null) {
                                            initialPresented = pf;
                                            watchFrameAdvance();
                                            return;
                                        }
                                        if ((pf === null || pf > initialPresented) && video.readyState >= 3 && !video.paused) {
                                            revealVideo();
                                        } else {
                                            watchFrameAdvance();
                                        }
                                    });
                                }
                            }

                            video.addEventListener('playing', onFreshMediaEvent, true);
                            video.addEventListener('loadeddata', onFreshMediaEvent, true);
                            video.addEventListener('canplay', onFreshMediaEvent, true);
                            revealFallbackTimer = setTimeout(revealVideo, 2500);
                            watchFrameAdvance();
                        }
                    } catch(e) {}
                }

                function attachVideoTriggers(v) {
                    if (!v || v.__veyra_triggers_attached) return;
                    v.__veyra_triggers_attached = true;
                    var events = ['durationchange', 'loadedmetadata', 'loadeddata', 'canplay', 'playing'];
                    for (var i = 0; i < events.length; i++) {
                        v.addEventListener(events[i], scanAndSkipAds, true);
                    }
                }

                function setupPlayerObserver() {
                    var player = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
                    if (player && !player.__veyra_obs_attached) {
                        player.__veyra_obs_attached = true;
                        try {
                            var obs = new MutationObserver(function(mutations) {
                                var p = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
                                var hasAd = !!(p && (p.classList.contains('ad-showing') || p.classList.contains('ad-interrupting')));
                                if (!hasAd && !adWasPlaying) return;
                                for (var i = 0; i < mutations.length; i++) {
                                    var m = mutations[i];
                                    if (m.attributeName === 'class' || (m.type === 'childList' && m.addedNodes && m.addedNodes.length > 0)) {
                                        scanAndSkipAds();
                                        break;
                                    }
                                }
                            });
                            obs.observe(player, { attributes: true, attributeFilter: ['class'], childList: true, subtree: true });
                        } catch(e) {}
                    }
                }

                setInterval(scanAndSkipAds, 250);

            } catch(e) {}
        })();
    """

    const val DESKTOP_INJECTION_SCRIPT = """
        (function() {
            try {
                if (window.__veyra_desktop_injected) return;
                window.__veyra_desktop_injected = true;

                var isCobaltTv = window.location && window.location.href && window.location.href.indexOf('youtube.com/tv') !== -1;

                if (!isCobaltTv) {
                    // TV Key Guard — ArrowDown/Up page-scroll interception:
                    // Only block ArrowDown/ArrowUp when the target is NOT inside a known video player
                    // control area. This lets Hotstar/Netflix/Prime volume sliders and seek bars keep
                    // receiving arrow keys while preventing accidental page scroll via D-pad.
                    window.addEventListener('keydown', function(e) {
                        if (e.key === 'ArrowDown' || e.key === 'ArrowUp' || e.keyCode === 40 || e.keyCode === 38) {
                            var target = e.target;
                            // Always let input fields handle arrows
                            var isInput = target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA' || target.isContentEditable);
                            if (isInput) return;
                            // Let player controls handle arrows (volume slider, seek bar, etc.)
                            var isInsidePlayer = target && target.closest && target.closest(
                                '[class*="player"], [class*="Player"], [data-testid*="player"], ' +
                                '[class*="controls"], [class*="Controls"], [class*="control-bar"], ' +
                                '[class*="volume"], [class*="Volume"], [aria-label*="volume" i], ' +
                                '[class*="seek"], [class*="progress"], .html5-video-player, ' +
                                '#movie_player, [id*="player"]'
                            );
                            if (isInsidePlayer) return;
                            e.stopImmediatePropagation();
                        }
                    }, true);
                    // 1. Touch points and desktop platform spoofing
                    Object.defineProperty(navigator, 'maxTouchPoints', { get: () => 0, configurable: true });
                    Object.defineProperty(navigator, 'platform', { get: () => 'Linux x86_64', configurable: true });

                    var brandsList = [
                        { brand: 'Google Chrome', version: '158' },
                        { brand: 'Chromium', version: '158' },
                        { brand: 'Not_A Brand', version: '24' }
                    ];
                    var fullVersions = [
                        { brand: 'Google Chrome', version: '158.0.0.0' },
                        { brand: 'Chromium', version: '158.0.0.0' },
                        { brand: 'Not_A Brand', version: '24.0.0.0' }
                    ];

                    var uaData = {
                        brands: brandsList,
                        mobile: false,
                        platform: 'Linux',
                        getHighEntropyValues: function(hints) {
                            return Promise.resolve({
                                architecture: 'x86',
                                bitness: '64',
                                brands: brandsList,
                                fullVersionList: fullVersions,
                                mobile: false,
                                model: '',
                                platform: 'Linux',
                                platformVersion: '6.6.0',
                                uaFullVersion: '158.0.0.0'
                            });
                        },
                        toJSON: function() {
                            return {
                                brands: brandsList,
                                mobile: false,
                                platform: 'Linux'
                            };
                        }
                    };

                    if (navigator.userAgentData) {
                        try {
                            Object.defineProperty(navigator.userAgentData, 'brands', { get: () => brandsList, configurable: true });
                            Object.defineProperty(navigator.userAgentData, 'mobile', { get: () => false, configurable: true });
                            Object.defineProperty(navigator.userAgentData, 'platform', { get: () => 'Linux', configurable: true });
                            navigator.userAgentData.getHighEntropyValues = uaData.getHighEntropyValues;
                        } catch (e) {
                            try {
                                Object.defineProperty(navigator.userAgentData, 'getHighEntropyValues', { value: uaData.getHighEntropyValues, configurable: true });
                            } catch (e2) {}
                        }
                    } else {
                        try {
                            Object.defineProperty(navigator, 'userAgentData', { get: () => uaData, configurable: true });
                        } catch (e) {}
                    }
                }

                // 2. Widevine EME Hardware Robustness Fallback & HDCP Policy Shim for Hotstar/OTT Playback
                if (navigator.requestMediaKeySystemAccess) {
                    var origRequestMediaKeySystemAccess = navigator.requestMediaKeySystemAccess.bind(navigator);
                    var emeFallbackAttempted = {};
                    navigator.requestMediaKeySystemAccess = function(keySystem, configs) {
                        return origRequestMediaKeySystemAccess(keySystem, configs).catch(function(err) {
                            // Only fall back once per unique keySystem when the request explicitly asked for
                            // strict hardware robustness (HW_SECURE_ALL / HW_SECURE_DECODE).
                            if (keySystem === 'com.widevine.alpha' && Array.isArray(configs) && !emeFallbackAttempted[keySystem]) {
                                var hasStrictHwRobustness = configs.some(function(c) {
                                    var caps = (c.videoCapabilities || []).concat(c.audioCapabilities || []);
                                    return caps.some(function(cap) {
                                        return cap && (cap.robustness === 'HW_SECURE_ALL' || cap.robustness === 'HW_SECURE_DECODE');
                                    });
                                });
                                if (!hasStrictHwRobustness) {
                                    return Promise.reject(err);
                                }
                                emeFallbackAttempted[keySystem] = true;
                                var relaxedConfigs = configs.map(function(c) {
                                    var clone = Object.assign({}, c);
                                    if (clone.videoCapabilities) {
                                        clone.videoCapabilities = clone.videoCapabilities.map(function(vc) {
                                            var vClone = Object.assign({}, vc);
                                            delete vClone.robustness;
                                            return vClone;
                                        });
                                    }
                                    if (clone.audioCapabilities) {
                                        clone.audioCapabilities = clone.audioCapabilities.map(function(ac) {
                                            var aClone = Object.assign({}, ac);
                                            delete aClone.robustness;
                                            return aClone;
                                        });
                                    }
                                    if (clone.persistentState === 'required') clone.persistentState = 'optional';
                                    if (clone.distinctiveIdentifier === 'required') clone.distinctiveIdentifier = 'optional';
                                    return clone;
                                });
                                return origRequestMediaKeySystemAccess(keySystem, relaxedConfigs);
                            }
                            return Promise.reject(err);
                        });
                    };
                }

                if (window.MediaKeys) {
                    if (!MediaKeys.prototype.getStatusForPolicy) {
                        MediaKeys.prototype.getStatusForPolicy = function(policy) {
                            return Promise.resolve('usable');
                        };
                    } else {
                        var origGetStatus = MediaKeys.prototype.getStatusForPolicy;
                        MediaKeys.prototype.getStatusForPolicy = function(policy) {
                            return origGetStatus.call(this, policy).catch(function() {
                                return 'usable';
                            });
                        };
                    }
                }

                // 2b. Hotstar / JioHotstar JSON Intervention Pruner & Shaka Player fast-start tuning
                if (/(^|\.)(jio)?hotstar\.(com|in)$/i.test(location.hostname)) {
                    (function() {
                        if (!window.__veyra_hs_json_prune_installed) {
                            window.__veyra_hs_json_prune_installed = true;

                            function isHotstarJsonUrl(rawUrl) {
                                try {
                                    var u = new URL(String(rawUrl || location.href), location.href);
                                    return /(^|\.)(jio)?hotstar\.(com|in)$/i.test(u.hostname);
                                } catch (e) {
                                    return false;
                                }
                            }

                            function pruneInterventions(node) {
                                if (!node || typeof node !== 'object') return false;
                                var changed = false;
                                if (Array.isArray(node)) {
                                    for (var i = 0; i < node.length; i++) {
                                        if (pruneInterventions(node[i])) changed = true;
                                    }
                                    return changed;
                                }
                                if (Object.prototype.hasOwnProperty.call(node, 'intervention_data')) {
                                    delete node.intervention_data;
                                    changed = true;
                                }
                                if (Object.prototype.hasOwnProperty.call(node, 'interventionData')) {
                                    delete node.interventionData;
                                    changed = true;
                                }
                                var keys = Object.keys(node);
                                for (var k = 0; k < keys.length; k++) {
                                    if (pruneInterventions(node[keys[k]])) changed = true;
                                }
                                return changed;
                            }

                            if (window.fetch) {
                                var origFetch = window.fetch;
                                window.fetch = function(input, init) {
                                    var reqUrl = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                                    return origFetch.apply(this, arguments).then(function(response) {
                                        try {
                                            if (!response || response.status === 204) return response;
                                            var targetUrl = response.url || reqUrl;
                                            if (!isHotstarJsonUrl(targetUrl)) return response;
                                            var ct = (response.headers && response.headers.get('content-type')) || '';
                                            if (ct.toLowerCase().indexOf('json') === -1) return response;
                                            return response.clone().text().then(function(text) {
                                                if (!text || (text.indexOf('intervention_data') === -1 && text.indexOf('interventionData') === -1)) {
                                                    return response;
                                                }
                                                try {
                                                    var data = JSON.parse(text);
                                                    if (pruneInterventions(data)) {
                                                        return new Response(JSON.stringify(data), {
                                                            status: response.status,
                                                            statusText: response.statusText,
                                                            headers: response.headers
                                                        });
                                                    }
                                                } catch (e) {}
                                                return response;
                                            }).catch(function() {
                                                return response;
                                            });
                                        } catch (e) {
                                            return response;
                                        }
                                    });
                                };
                            }

                            if (window.XMLHttpRequest && XMLHttpRequest.prototype) {
                                var origXhrOpen = XMLHttpRequest.prototype.open;
                                XMLHttpRequest.prototype.open = function(method, url) {
                                    this.__veyra_xhr_url = url;
                                    this.__veyra_pruned_text = undefined;
                                    this.__veyra_pruned_obj = false;
                                    return origXhrOpen.apply(this, arguments);
                                };

                                var respTextDesc = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, 'responseText');
                                if (respTextDesc && respTextDesc.get && respTextDesc.configurable) {
                                    Object.defineProperty(XMLHttpRequest.prototype, 'responseText', {
                                        configurable: true,
                                        enumerable: respTextDesc.enumerable,
                                        get: function() {
                                            var val = respTextDesc.get.call(this);
                                            try {
                                                if (this.readyState === 4 && isHotstarJsonUrl(this.__veyra_xhr_url) &&
                                                    typeof val === 'string' &&
                                                    (val.indexOf('intervention_data') !== -1 || val.indexOf('interventionData') !== -1)) {
                                                    if (this.__veyra_pruned_text !== undefined) return this.__veyra_pruned_text;
                                                    var parsed = JSON.parse(val);
                                                    if (pruneInterventions(parsed)) {
                                                        this.__veyra_pruned_text = JSON.stringify(parsed);
                                                        return this.__veyra_pruned_text;
                                                    }
                                                }
                                            } catch (e) {}
                                            return val;
                                        }
                                    });
                                }

                                var respDesc = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, 'response');
                                if (respDesc && respDesc.get && respDesc.configurable) {
                                    Object.defineProperty(XMLHttpRequest.prototype, 'response', {
                                        configurable: true,
                                        enumerable: respDesc.enumerable,
                                        get: function() {
                                            var val = respDesc.get.call(this);
                                            try {
                                                if (this.readyState === 4 && isHotstarJsonUrl(this.__veyra_xhr_url)) {
                                                    var rt = this.responseType;
                                                    if (rt === 'json' && val && typeof val === 'object') {
                                                        if (!this.__veyra_pruned_obj) {
                                                            this.__veyra_pruned_obj = true;
                                                            pruneInterventions(val);
                                                        }
                                                        return val;
                                                    } else if ((rt === '' || rt === 'text') && typeof val === 'string' &&
                                                        (val.indexOf('intervention_data') !== -1 || val.indexOf('interventionData') !== -1)) {
                                                        if (this.__veyra_pruned_text !== undefined) return this.__veyra_pruned_text;
                                                        var parsed = JSON.parse(val);
                                                        if (pruneInterventions(parsed)) {
                                                            this.__veyra_pruned_text = JSON.stringify(parsed);
                                                            return this.__veyra_pruned_text;
                                                        }
                                                    }
                                                }
                                            } catch (e) {}
                                            return val;
                                        }
                                    });
                                }
                            }
                        }
                    })();
                    (function() {
                        if (window.__veyra_hs_auto_fs_installed) return;
                        window.__veyra_hs_auto_fs_installed = true;

                        var autoFsVideos = typeof WeakSet === 'function' ? new WeakSet() : null;
                        var lastManualExitAt = 0;

                        document.addEventListener('fullscreenchange', function() {
                            if (!document.fullscreenElement) {
                                lastManualExitAt = Date.now();
                            }
                        }, true);

                        document.addEventListener('playing', function(event) {
                            try {
                                if (document.fullscreenElement) return;
                                var video = event && event.target;
                                if (!video || video.tagName !== 'VIDEO') return;
                                if (Date.now() - lastManualExitAt < 4000) return;
                                if (autoFsVideos) {
                                    if (autoFsVideos.has(video)) return;
                                    autoFsVideos.add(video);
                                }
                                var target = (video.closest && video.closest('[class*="player"], [id*="player"]')) || video.parentElement || video;
                                if (target && target.requestFullscreen) {
                                    Promise.resolve(target.requestFullscreen()).catch(function() {
                                        if (target !== video && video.requestFullscreen) {
                                            Promise.resolve(video.requestFullscreen()).catch(function() {});
                                        }
                                    });
                                } else if (video.requestFullscreen) {
                                    Promise.resolve(video.requestFullscreen()).catch(function() {});
                                }
                            } catch (e) {}
                        }, true);
                    })();
                    (function() {
                        function patchShakaPlayer(shakaObj) {
                            if (!shakaObj) return;
                            function wrapConfigure(PlayerCtor) {
                                if (!PlayerCtor || !PlayerCtor.prototype || !PlayerCtor.prototype.configure) return;
                                if (PlayerCtor.prototype.configure.__veyra_shaka_tuned) return;
                                var origConfigure = PlayerCtor.prototype.configure;
                                var wrappedConfigure = function(config) {
                                    if (config && typeof config === 'object' && !Array.isArray(config)) {
                                        var merged = Object.assign({}, config, {
                                            streaming: Object.assign({}, config.streaming || {}, {
                                                rebufferingGoal: 1.0,
                                                bufferingGoal: 8
                                            }),
                                            abr: Object.assign({}, config.abr || {}, {
                                                defaultBandwidthEstimate: 850000
                                            })
                                        });
                                        this.__veyra_shaka_tuned = true;
                                        return origConfigure.call(this, merged);
                                    }
                                    var res = origConfigure.apply(this, arguments);
                                    if (!this.__veyra_shaka_tuned) {
                                        this.__veyra_shaka_tuned = true;
                                        try {
                                            origConfigure.call(this, {
                                                streaming: { rebufferingGoal: 1.0, bufferingGoal: 8 },
                                                abr: { defaultBandwidthEstimate: 850000 }
                                            });
                                        } catch(e) {}
                                    }
                                    return res;
                                };
                                wrappedConfigure.__veyra_shaka_tuned = true;
                                PlayerCtor.prototype.configure = wrappedConfigure;
                            }

                            if (shakaObj.Player) {
                                wrapConfigure(shakaObj.Player);
                            } else {
                                try {
                                    var _playerVal = shakaObj.Player;
                                    Object.defineProperty(shakaObj, 'Player', {
                                        configurable: true,
                                        enumerable: true,
                                        get: function() { return _playerVal; },
                                        set: function(v) {
                                            _playerVal = v;
                                            wrapConfigure(v);
                                        }
                                    });
                                } catch(e) {}
                            }
                        }

                        if (window.shaka) {
                            patchShakaPlayer(window.shaka);
                        } else {
                            try {
                                var _shakaVal = window.shaka;
                                Object.defineProperty(window, 'shaka', {
                                    configurable: true,
                                    enumerable: true,
                                    get: function() { return _shakaVal; },
                                    set: function(v) {
                                        _shakaVal = v;
                                        patchShakaPlayer(v);
                                    }
                                });
                            } catch(e) {}
                        }
                    })();
                }

                // 3. Anti-Popup & Clickjack Neutralization (return harmless stub Window so anti-popup detectors pass without opening ads)
                var dummyPopup = {
                    closed: false,
                    close: function() { this.closed = true; },
                    focus: function() {},
                    blur: function() {},
                    postMessage: function() {},
                    addEventListener: function() {},
                    removeEventListener: function() {},
                    location: { href: '', assign: function() {}, replace: function() {} },
                    document: { open: function() {}, write: function() {}, writeln: function() {}, close: function() {} }
                };
                try { dummyPopup.opener = window; } catch (e) {}
                window.open = function(url, target, features) {
                    try {
                        dummyPopup.closed = false;
                        dummyPopup.location.href = (url ? (url + '') : 'about:blank');
                    } catch (e) {}
                    return dummyPopup;
                };

                document.addEventListener('click', function(e) {
                    var target = e.target;
                    while (target && target.tagName !== 'A') {
                        target = target.parentElement;
                    }
                    if (target && target.tagName === 'A') {
                        var href = target.getAttribute('href') || '';
                        var lowerHref = href.toLowerCase();
                        if (lowerHref.indexOf('popads') !== -1 ||
                            lowerHref.indexOf('propeller') !== -1 ||
                            lowerHref.indexOf('adcash') !== -1 ||
                            lowerHref.indexOf('exoclick') !== -1 ||
                            lowerHref.indexOf('bet365') !== -1 ||
                            lowerHref.indexOf('1xbet') !== -1 ||
                            lowerHref.indexOf('adsterra') !== -1 ||
                            lowerHref.indexOf('clickadu') !== -1 ||
                            lowerHref.indexOf('popcash') !== -1 ||
                            lowerHref.indexOf('onclickalgo') !== -1) {
                            e.preventDefault();
                            e.stopPropagation();
                            return false;
                        }
                        if (target.getAttribute('target') === '_blank') {
                            target.removeAttribute('target');
                        }
                    }
                }, true);

                window.alert = function() {};
                window.confirm = function() { return true; };
                window.prompt = function() { return null; };
                window.onbeforeunload = null;

                // 7. Viewport: Provide standard desktop fallback only if document does not specify one.
                if (document.head && !document.querySelector('meta[name="viewport"]')) {
                    var meta = document.createElement('meta');
                    meta.name = 'viewport';
                    meta.setAttribute('content', 'width=1280, initial-scale=1.0, maximum-scale=5.0, user-scalable=yes');
                    document.head.appendChild(meta);
                }

                // 8. Base Declarative Cosmetic Stylesheet (Instant Zero-Flicker Pre-Paint Ad Neutralization)
                if ((document.head || document.documentElement) && !document.getElementById('veyra-tv-desktop-style')) {
                    var st = document.createElement('style');
                    st.id = 'veyra-tv-desktop-style';
                    st.textContent = '::-webkit-scrollbar { width: 6px; height: 6px; } ::-webkit-scrollbar-thumb { background: rgba(255,255,255,0.3); border-radius: 3px; } * { -webkit-font-smoothing: antialiased; } div[class*="overlay-ad"], div[class*="ad-banner"], div[class*="ad-container"], div[class*="adsbygoogle"], ins.adsbygoogle, iframe[src*="doubleclick"], iframe[src*="popads"], iframe[src*="propellerads"], .ad-placement, .advertisement, a[href*="popads.net"], a[href*="propellerads.com"], a[href*="bet365.com"], [class*="companion-ad"], .interstitial-ad, [class*="freezer"], [class*="byaml"], [class*="fyaml"], [class*="inpage-push"], [class*="in-page-push"], [class*="video-push"], iframe[srcdoc], div[style*="214748364"], [data-cl-overlay], div[data-cl-overlay], .overdiv, .vvad, .over_player_msg, [id^="adbd"], [data-testid*="ad-"], [class*="adContainer"], [class*="ad-slot"], [class*="masthead-ad"], [aria-label*="Advertisement"] { display: none !important; visibility: hidden !important; pointer-events: none !important; width: 0 !important; height: 0 !important; }';
                    (document.head || document.documentElement).appendChild(st);
                }

                // 8b. Hide Chromium's native shadow-DOM video play/loader overlay on OTT players
                if (/(^|\.)((jio)?hotstar\.(com|in)|youtube\.com)$/i.test(location.hostname)) {
                    (function() {
                        function injectOverlayHideStyle() {
                            var target = document.head || document.documentElement;
                            if (!target || document.getElementById('veyra-hide-native-video-overlay')) return;
                            var s = document.createElement('style');
                            s.id = 'veyra-hide-native-video-overlay';
                            s.textContent = 'video::-webkit-media-controls-overlay-play-button, video::-webkit-media-controls-start-playback-button { display: none !important; opacity: 0 !important; pointer-events: none !important; -webkit-appearance: none !important; }';
                            target.appendChild(s);
                        }
                        injectOverlayHideStyle();
                        if (!document.getElementById('veyra-hide-native-video-overlay')) {
                            document.addEventListener('DOMContentLoaded', injectOverlayHideStyle, { once: true });
                        }
                    })();
                }

                // 9. Diagnostic Logger for Video Lifecycle (skip Hotstar/JioHotstar to avoid DOM observer overhead during hydration)
                var DEBUG_AD_SKIP = false;
                if (DEBUG_AD_SKIP && !/(^|\.)(jio)?hotstar\.(com|in)$/i.test(location.hostname) && !window.__veyra_video_logger_installed) {
                    window.__veyra_video_logger_installed = true;
                    var loggedEvents = ['emptied', 'waiting', 'stalled', 'seeking', 'seeked', 'playing', 'pause', 'error'];
                    function attachVideoLogger(v) {
                        if (!v || v.__veyra_logged) return;
                        v.__veyra_logged = true;
                        for (var k = 0; k < loggedEvents.length; k++) {
                            (function(evName) {
                                v.addEventListener(evName, function() {
                                    var isAdActive = !!document.querySelector('.ad-showing, .ad-interrupting, .video-ads, [class*="ytp-ad"], [class*="ad-badge"], [class*="ad-container"]');
                                    console.log('[ADSKIP-JS] Event:' + evName + ' | readyState:' + v.readyState + ' | currentTime:' + v.currentTime + ' | duration:' + v.duration + ' | adActive:' + isAdActive + ' | paused:' + v.paused + ' | seeking:' + v.seeking + ' | rate:' + v.playbackRate);
                                }, true);
                            })(loggedEvents[k]);
                        }
                    }
                    var vids = document.getElementsByTagName('video');
                    for (var i = 0; i < vids.length; i++) attachVideoLogger(vids[i]);
                    try {
                        var videoObserver = new MutationObserver(function() {
                            var vs = document.getElementsByTagName('video');
                            for (var j = 0; j < vs.length; j++) attachVideoLogger(vs[j]);
                        });
                        if (document.body) {
                            videoObserver.observe(document.body, { childList: true, subtree: true });
                        } else {
                            document.addEventListener('DOMContentLoaded', function() {
                                if (document.body) videoObserver.observe(document.body, { childList: true, subtree: true });
                            });
                        }
                    } catch(e) {}
                }
            } catch(e) {}
        })();
    """

    fun applySecurityDefaults(webView: WebView, isDesktopMode: Boolean = true) {
        val settings = webView.settings

        // 0. WebContents Debugging only in debuggable builds for production release security
        val isDebuggable = (webView.context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        try {
            WebView.setWebContentsDebuggingEnabled(isDebuggable)
        } catch (_: Throwable) {}

        // 1. Rely on Activity-level hardware acceleration (View.LAYER_TYPE_NONE default)
        // to avoid extra offscreen GPU FBO composition over video SurfaceView/TextureView.

        // 2. Offscreen pre-rasterization disabled (default false) to conserve graphics memory on TV devices
        settings.setOffscreenPreRaster(false)

        // 3. User-Agent
        settings.userAgentString = if (isDesktopMode) DESKTOP_USER_AGENT else null

        // 4. Disable dangerous local file access
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.allowFileAccessFromFileURLs = false
        settings.allowUniversalAccessFromFileURLs = false

        // 5. Mixed content compatibility mode (allows modern web standards while preventing cleartext vulnerabilities)
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

        // 6. Early document-start injection for desktop spoofing, OTT DRM capability hints & popup shield
        documentStartScriptsRegistered = false
        syncVideoQualityScripts(webView)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    DESKTOP_INJECTION_SCRIPT.trimIndent(),
                    setOf("*")
                )
            } catch (t: Throwable) {
                android.util.Log.w("SecurityPolicy", "Failed to register desktop script: ${t.message}")
            }
            try {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    PRIME_VIDEO_AD_SHIELD_SCRIPT.trimIndent(),
                    PRIME_VIDEO_ALLOWED_ORIGINS
                )
            } catch (t: Throwable) {
                android.util.Log.w("SecurityPolicy", "Failed to register Prime Video ad-shield script: ${t.message}")
            }
            try {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    YOUTUBE_AD_SHIELD_SCRIPT.trimIndent(),
                    setOf("https://*.youtube.com", "https://youtube.com")
                )
                documentStartScriptsRegistered = true
            } catch (t: Throwable) {
                android.util.Log.w("SecurityPolicy", "Failed to register YouTube ad-shield script: ${t.message}")
            }
        }
        val shieldLevel = dev.veyra.tv.browser.storage.BrowserPreferences.getShieldLevel(webView.context)
        syncShieldDocumentStartScript(webView, ContentBlocker.isEnabled, shieldLevel)
        dev.veyra.tv.browser.filter.OttScriptletEngine.register(webView)

        // 6b. Service Worker request interception through ContentBlocker
        configureServiceWorkerBlocker()

        // 7. JavaScript and DOM storage for OTT web apps
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true

        // 8. Popups and windows: enable multiple-window callback so onCreateWindow() can drop cross-origin popunders
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(true)

        // 9. Remote playback: allow autoplay without requiring touch gesture
        settings.mediaPlaybackRequiresUserGesture = false

        // 10. Desktop viewport layout & scaling for TV displays
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
        settings.textZoom = dev.veyra.tv.browser.storage.BrowserPreferences.DEFAULT_ZOOM_LEVEL
        settings.builtInZoomControls = true
        settings.displayZoomControls = false

        // 11. Cache mode for instant navigation and minimal re-fetching
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        // 12. Geolocation disabled by default
        settings.setGeolocationEnabled(false)

        // 13. Configure CookieManager for persistent OTT sessions (3P cookies disabled in AGGRESSIVE Shield mode)
        try {
            CookieManager.getInstance().setAcceptCookie(true)
            syncThirdPartyCookiePolicy(webView, shieldLevel)
        } catch (_: Throwable) {}
    }

    /**
     * Flushes in-memory cookies to disk so that user sessions survive process restarts.
     * Note: Android's CookieManager.flush() executes synchronously on the calling thread
     * and performs disk I/O. It should only be invoked on lifecycle transitions (such as onPause),
     * never on high-frequency rendering or navigation callbacks.
     */
    /**
     * Builds a single idempotent document-start script combining profile-aware codec gating
     * (8-bit vs 10-bit, 8K clamp, HW max 4K fps, bitrate ceiling, H.264 Hi10P, HDR queries),
     * single-decoder-slot cleanup, fullscreen auto-resume, and Continue Watching tracking.
     *
     * Note (Web Worker limitation): `WebViewCompat.addDocumentStartJavaScript` injects only into
     * `page` and `iframe` documents — it does NOT inject into dedicated `Worker`, `SharedWorker`,
     * or `ServiceWorker` contexts. Players running MSE/ABR logic inside a worker may bypass these
     * JS `decodingInfo` / `isTypeSupported` checks.
     */
    internal fun buildCodecPolicyJson(
        mode: dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode,
        cap: dev.veyra.tv.browser.media.DeviceMediaCapability
    ): String {
        val avc = cap.videoProfile(dev.veyra.tv.browser.media.MediaCapabilityProbe.MIME_AVC)
        val hevc = cap.videoProfile(dev.veyra.tv.browser.media.MediaCapabilityProbe.MIME_HEVC)
        val vp9 = cap.videoProfile(dev.veyra.tv.browser.media.MediaCapabilityProbe.MIME_VP9)
        val av1 = cap.videoProfile(dev.veyra.tv.browser.media.MediaCapabilityProbe.MIME_AV1)
        val blockAv1All = shouldBlockAv1(mode, cap)
        val blockAv1_10Bit = blockAv1All || (av1?.supports10Bit != true)
        val hwMaxW = if (cap.isPhysical8k) 7680 else 3840
        val hwMaxH = if (cap.isPhysical8k) 4320 else 2160
        val avcMax4kFps = avc?.maxFpsAt4k ?: 30
        val avcHi10p = avc?.supportsHi10p == true
        val hevc10 = hevc?.supports10Bit == true
        val vp9_10 = vp9?.supports10Bit == true
        val maxBitrate = listOfNotNull(
            avc?.maxBitrateBps,
            hevc?.maxBitrateBps,
            vp9?.maxBitrateBps,
            av1?.maxBitrateBps
        ).maxOrNull() ?: 0L
        val hdr10Supported = (hevc?.supportsHdr10 == true) || (vp9?.supportsHdr10 == true) || (av1?.supportsHdr10 == true)
        val hdr10PlusSupported = (hevc?.supportsHdr10Plus == true) || (vp9?.supportsHdr10Plus == true) || (av1?.supportsHdr10Plus == true)
        val hlgSupported = hdr10Supported || (hevc?.supports10Bit == true) || (vp9?.supports10Bit == true)
        val cap1080p = shouldCapDisplayTo1080p(mode, cap)
        val spoofScreen = mode == dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode.FORCE_4K_EXPERIMENTAL &&
            cap.isPhysical4k && cap.physicalWidth > 0 && cap.physicalHeight > 0
        val physW = cap.physicalWidth
        val physH = cap.physicalHeight
        val av1P2 = false
        return """{"cap1080p":$cap1080p,"blockAv1":$blockAv1All,"blockAv1_10":$blockAv1_10Bit,"av1P2":$av1P2,"hwMaxW":$hwMaxW,"hwMaxH":$hwMaxH,"avcMax4kFps":$avcMax4kFps,"avcHi10p":$avcHi10p,"hevc10":$hevc10,"vp9_10":$vp9_10,"maxBitrate":$maxBitrate,"hdr10":$hdr10Supported,"hdr10Plus":$hdr10PlusSupported,"hlg":$hlgSupported,"spoofScreen":$spoofScreen,"physW":$physW,"physH":$physH}"""
    }

    private fun buildMediaPlaybackScript(policyJson: String): String = """
        (function() {
            try {
                if (window.__veyraMediaPlaybackInit) return;
                window.__veyraMediaPlaybackInit = true;

                // 1. Profile-aware codec guard driven by MediaCapabilityProbe (page/iframe only; not workers)
                var P = $policyJson;
                var isAv1 = function(type) { return typeof type === 'string' && /av01|av1/i.test(type); };
                var isAv1_10 = function(type) { return typeof type === 'string' && /av01\.[012]\.\d+[MH]\.(10|12)(?:\.[0-9.]+)?/i.test(type); };
                var isAv1_p2 = function(type) { return typeof type === 'string' && /av01\.2\./i.test(type); };
                var isHi10p = function(type) { return typeof type === 'string' && /avc1\.6e/i.test(type); };
                if (P.spoofScreen && P.physW > 0 && P.physH > 0) {
                    try {
                        var dpr = window.devicePixelRatio || 1;
                        var effW = Math.round(P.physW / dpr);
                        var effH = Math.round(P.physH / dpr);
                        Object.defineProperty(window.screen, 'width', { get: function() { return effW; }, configurable: true });
                        Object.defineProperty(window.screen, 'height', { get: function() { return effH; }, configurable: true });
                    } catch (e) {}
                }
                if (window.MediaSource && typeof MediaSource.isTypeSupported === 'function') {
                    var origIsTypeSupported = MediaSource.isTypeSupported.bind(MediaSource);
                    MediaSource.isTypeSupported = function(type) {
                        if (P.blockAv1 && isAv1(type)) return false;
                        if (P.blockAv1_10 && (isAv1_10(type) || isAv1_p2(type))) return false;
                        return origIsTypeSupported(type);
                    };
                }
                if (navigator.mediaCapabilities && typeof navigator.mediaCapabilities.decodingInfo === 'function') {
                    var origDecodingInfo = navigator.mediaCapabilities.decodingInfo.bind(navigator.mediaCapabilities);
                    navigator.mediaCapabilities.decodingInfo = function(config) {
                        var v = config && config.video;
                        var ct = v && v.contentType ? String(v.contentType) : '';
                        if ((P.blockAv1 && isAv1(ct)) || (P.blockAv1_10 && (isAv1_10(ct) || isAv1_p2(ct)))) {
                            return Promise.resolve({ supported: false, smooth: false, powerEfficient: false });
                        }
                        var clamp = false;
                        if (v) {
                            if (P.cap1080p && ((v.width && v.width > 1920) || (v.height && v.height > 1080))) clamp = true;
                            if (v.width && v.height && (v.width > P.hwMaxW || v.height > P.hwMaxH)) clamp = true;
                            if (/avc1\./i.test(ct) && v.width >= 3840 && v.height >= 2160 && v.framerate && P.avcMax4kFps > 0 && v.framerate > P.avcMax4kFps) clamp = true;
                            if (P.maxBitrate > 0 && v.bitrate && v.bitrate > P.maxBitrate) clamp = true;
                            if (!P.avcHi10p && isHi10p(ct)) clamp = true;
                            if (!P.av1P2 && isAv1_p2(ct)) clamp = true;
                            if (v.hdrMetadataType === 'smpteSt2094-40' && !P.hdr10Plus) clamp = true;
                            if (v.transferFunction === 'hlg' && !P.hlg) clamp = true;
                            if ((v.transferFunction === 'pq' || v.hdrMetadataType === 'smpteSt2086') && !P.hdr10) clamp = true;
                        }
                        return origDecodingInfo(config).then(function(res) {
                            if (!res) return res;
                            if (!res.supported) {
                                return Object.assign({}, res, { smooth: false, powerEfficient: false });
                            }
                            if (clamp) {
                                return Object.assign({}, res, { smooth: false, powerEfficient: false });
                            }
                            return res;
                        });
                    };
                }

                // 2. Continue Watching state + Single-Decoder-Slot + Fullscreen Auto-Resume
                var activeVideo = null;
                var accumulatedSec = 0;
                var lastTickMs = 0;
                var lastReportedMs = 0;
                var qualified = false;

                function bestTitle() {
                    var t = (document.title || '').trim();
                    if (!t) {
                        var h1 = document.querySelector('h1');
                        if (h1 && h1.textContent) t = h1.textContent.trim();
                    }
                    return t;
                }

                function bestPoster() {
                    var v = activeVideo || document.querySelector('video');
                    if (v && v.poster && v.poster.trim().indexOf('http') === 0) {
                        return v.poster.trim();
                    }
                    var og = document.querySelector('meta[property="og:image"]');
                    if (og && og.content && og.content.trim().indexOf('http') === 0) {
                        return og.content.trim();
                    }
                    var tw = document.querySelector('meta[name="twitter:image"]');
                    if (tw && tw.content && tw.content.trim().indexOf('http') === 0) {
                        return tw.content.trim();
                    }
                    return '';
                }

                function report(force) {
                    var bridge = window.__veyraContinueWatching;
                    if (!bridge || typeof bridge.reportPlayback !== 'function') return;
                    var v = activeVideo || document.querySelector('video');
                    if (!v) return;
                    var cur = isFinite(v.currentTime) ? Math.floor(v.currentTime) : 0;
                    var dur = (isFinite(v.duration) && v.duration > 0) ? Math.floor(v.duration) : 0;
                    if (cur >= 5 || accumulatedSec >= 5) qualified = true;
                    if (!qualified) return;
                    var effectiveCur = Math.max(cur, Math.floor(accumulatedSec));
                    var now = Date.now();
                    if (!force && (now - lastReportedMs) < 15000) return;
                    lastReportedMs = now;
                    var rx = 0, ry = 0, rw = 0, rh = 0;
                    try {
                        var rect = v.getBoundingClientRect();
                        var vw = window.innerWidth || document.documentElement.clientWidth || 1;
                        var vh = window.innerHeight || document.documentElement.clientHeight || 1;
                        if (rect && rect.width > 40 && rect.height > 40) {
                            rx = Math.max(0, Math.min(1, rect.left / vw));
                            ry = Math.max(0, Math.min(1, rect.top / vh));
                            rw = Math.max(0, Math.min(1 - rx, rect.width / vw));
                            rh = Math.max(0, Math.min(1 - ry, rect.height / vh));
                        }
                    } catch (e) {}
                    try {
                        bridge.reportPlayback(bestTitle(), effectiveCur, dur, bestPoster(), rx, ry, rw, rh);
                    } catch (e) {}
                }

                window.__veyraFlushContinueWatching = function() {
                    report(true);
                    try {
                        var frames = document.querySelectorAll('iframe');
                        for (var i = 0; i < frames.length; i++) {
                            if (frames[i].contentWindow) {
                                frames[i].contentWindow.postMessage('__veyra_flush_cw', '*');
                            }
                        }
                    } catch (e) {}
                };

                window.addEventListener('message', function(e) {
                    if (e && e.data === '__veyra_flush_cw') {
                        report(true);
                    }
                }, false);

                document.addEventListener('play', function(e) {
                    var target = e && e.target;
                    if (!target || target.tagName !== 'VIDEO') return;
                    // Single decoder slot: release any other <video> element
                    var videos = document.querySelectorAll('video');
                    for (var i = 0; i < videos.length; i++) {
                        var other = videos[i];
                        if (other !== target) {
                            try {
                                other.pause();
                                other.removeAttribute('src');
                                other.load();
                            } catch (err) {}
                        }
                    }
                    if (activeVideo !== target) {
                        activeVideo = target;
                        accumulatedSec = 0;
                        lastTickMs = Date.now();
                        qualified = false;
                    } else {
                        lastTickMs = Date.now();
                    }
                }, true);

                document.addEventListener('playing', function(e) {
                    var v = e && e.target;
                    if (v && v.tagName === 'VIDEO') {
                        v.__veyraLastActiveAt = Date.now();
                    }
                }, true);

                document.addEventListener('timeupdate', function(e) {
                    var v = e && e.target;
                    if (!v || v.tagName !== 'VIDEO') return;
                    var now = Date.now();
                    v.__veyraLastActiveAt = now;
                    activeVideo = v;
                    if (v.paused || v.ended || v.readyState < 2) {
                        lastTickMs = 0;
                        return;
                    }
                    if (lastTickMs > 0) {
                        var delta = (now - lastTickMs) / 1000;
                        if (delta > 0 && delta < 5) accumulatedSec += delta;
                    }
                    lastTickMs = now;
                    if (!qualified && (v.currentTime >= 5 || accumulatedSec >= 5)) {
                        qualified = true;
                        report(true);
                    } else if (qualified) {
                        report(false);
                    }
                }, true);

                document.addEventListener('pause', function(e) {
                    if (e && e.target && e.target.tagName === 'VIDEO') {
                        lastTickMs = 0;
                        report(true);
                    }
                }, true);

                document.addEventListener('ended', function(e) {
                    if (e && e.target && e.target.tagName === 'VIDEO') {
                        lastTickMs = 0;
                        report(true);
                    }
                }, true);

                function onFsChange() {
                    var fsEl = document.fullscreenElement || document.webkitFullscreenElement;
                    if (!fsEl) {
                        report(true);
                        return;
                    }
                    var resumeCheck = function() {
                        if (!(document.fullscreenElement || document.webkitFullscreenElement)) return;
                        var videos = document.querySelectorAll('video');
                        var now = Date.now();
                        for (var i = 0; i < videos.length; i++) {
                            var v = videos[i];
                            var recentlyActive = v.__veyraLastActiveAt && (now - v.__veyraLastActiveAt < 5000);
                            if ((v.currentTime > 0 || recentlyActive) && v.paused && !v.ended) {
                                try {
                                    var p = v.play();
                                    if (p && typeof p.catch === 'function') p.catch(function() {});
                                } catch (err) {}
                            }
                        }
                    };
                    setTimeout(resumeCheck, 150);
                    setTimeout(resumeCheck, 400);
                }
                document.addEventListener('fullscreenchange', onFsChange, true);
                document.addEventListener('webkitfullscreenchange', onFsChange, true);
                window.addEventListener('pagehide', function() { report(true); }, true);
            } catch (e) {}
        })();
    """.trimIndent()

    private const val CAP_1080P_DPR_SCRIPT = """
        (function() {
            try {
                if (window.__veyra_dpr_capped) return;
                window.__veyra_dpr_capped = true;
                Object.defineProperty(window, 'devicePixelRatio', {
                    get: function() { return 1; },
                    configurable: true
                });
            } catch(e) {}
        })();
    """

    @Volatile
    var documentStartScriptsRegistered: Boolean = false
        private set

    private var shieldScriptHandler: androidx.webkit.ScriptHandler? = null
    @Volatile private var lastShieldScriptWebViewHash: Int = 0
    @Volatile private var lastShieldScriptEnabled: Boolean? = null
    @Volatile private var lastShieldScriptLevel: dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel? = null

    private var dprScriptHandler: androidx.webkit.ScriptHandler? = null
    private var mediaPlaybackScriptHandler: androidx.webkit.ScriptHandler? = null
    private var blurGuardScriptHandler: androidx.webkit.ScriptHandler? = null
    @Volatile private var lastQualityWebViewHash: Int = 0
    @Volatile private var lastQualityCap1080p: Boolean? = null
    @Volatile private var lastQualityBlockAv1: Boolean? = null
    @Volatile private var lastQualityBlurGuard: Boolean? = null
    @Volatile private var lastQualityMode: dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode? = null

    private const val TWO_HALF_GIB_BYTES = 2684354560L

    fun shouldEnableVideoActiveBlurGuard(
        mode: dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode,
        cap: dev.veyra.tv.browser.media.DeviceMediaCapability
    ): Boolean {
        return mode != dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode.CAP_1080P &&
            cap.totalMemBytes > 0L && cap.totalMemBytes <= TWO_HALF_GIB_BYTES
    }

    private const val VIDEO_ACTIVE_BLUR_GUARD_SCRIPT = """
        (function() {
            try {
                if (window.__veyraBlurGuardInit) return;
                window.__veyraBlurGuardInit = true;
                var styleId = 'veyra-video-active-noblur';
                function ensureStyle() {
                    if (document.getElementById(styleId)) return;
                    var root = document.head || document.documentElement;
                    if (!root) return;
                    var s = document.createElement('style');
                    s.id = styleId;
                    s.textContent = 'html[data-veyra-video-active="1"] *:not(video) { backdrop-filter: none !important; -webkit-backdrop-filter: none !important; }';
                    root.appendChild(s);
                }
                var pending = false;
                function update() {
                    pending = false;
                    ensureStyle();
                    var vw = window.innerWidth || 1;
                    var vh = window.innerHeight || 1;
                    var vpArea = vw * vh;
                    var fs = !!(document.fullscreenElement || document.webkitFullscreenElement);
                    var active = false;
                    var vids = document.querySelectorAll('video');
                    for (var i = 0; i < vids.length; i++) {
                        var v = vids[i];
                        if (v.paused || v.ended) continue;
                        var r = v.getBoundingClientRect();
                        if (fs || (r.width * r.height) >= vpArea * 0.4) {
                            active = true;
                            break;
                        }
                    }
                    if (active) {
                        document.documentElement.setAttribute('data-veyra-video-active', '1');
                    } else {
                        document.documentElement.removeAttribute('data-veyra-video-active');
                    }
                }
                function schedule() {
                    if (pending) return;
                    pending = true;
                    setTimeout(update, 150);
                }
                ['play', 'pause', 'ended'].forEach(function(ev) {
                    document.addEventListener(ev, schedule, true);
                });
                ['fullscreenchange', 'webkitfullscreenchange', 'resize'].forEach(function(ev) {
                    window.addEventListener(ev, schedule, true);
                });
                if (window.ResizeObserver) {
                    var ro = new ResizeObserver(schedule);
                    ro.observe(document.documentElement);
                }
                if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', schedule, { once: true });
                } else {
                    schedule();
                }
            } catch (e) {}
        })();
    """

    private fun removeScriptHandler(handler: androidx.webkit.ScriptHandler?) {
        if (handler == null) return
        try { handler.remove() } catch (_: Throwable) {}
    }

    /**
     * Releases static [androidx.webkit.ScriptHandler] references tied to a destroyed [webView]
     * so Chromium proxies and Activity context cannot leak across tear-downs.
     */
    fun clearScriptHandlers(webView: WebView?) {
        val wvHash = if (webView != null) System.identityHashCode(webView) else 0
        if (wvHash == 0 || lastShieldScriptWebViewHash == wvHash) {
            removeScriptHandler(shieldScriptHandler)
            shieldScriptHandler = null
            lastShieldScriptWebViewHash = 0
        }
        if (wvHash == 0 || lastQualityWebViewHash == wvHash) {
            removeScriptHandler(dprScriptHandler)
            dprScriptHandler = null
            removeScriptHandler(mediaPlaybackScriptHandler)
            mediaPlaybackScriptHandler = null
            removeScriptHandler(blurGuardScriptHandler)
            blurGuardScriptHandler = null
            lastQualityWebViewHash = 0
        }
    }

    private fun registerDocStartScript(
        webView: WebView,
        script: String,
        allowedOriginRules: Set<String>,
        label: String
    ): androidx.webkit.ScriptHandler? {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return null
        return try {
            WebViewCompat.addDocumentStartJavaScript(webView, script, allowedOriginRules)
        } catch (t: Throwable) {
            android.util.Log.w("SecurityPolicy", "Failed to register $label script: ${t.message}")
            null
        }
    }

    fun syncVideoQualityScripts(webView: WebView?) {
        if (webView == null) return
        val mode = dev.veyra.tv.browser.storage.BrowserPreferences.getVideoQualityMode(webView.context)
        val cap = dev.veyra.tv.browser.media.MediaCapabilityProbe.getCapability(webView.context)
        val cap1080p = shouldCapDisplayTo1080p(mode, cap)
        val blockAv1 = shouldBlockAv1(mode, cap)
        val blurGuard = shouldEnableVideoActiveBlurGuard(mode, cap)
        val wvHash = System.identityHashCode(webView)
        if (lastQualityWebViewHash == wvHash &&
            lastQualityCap1080p == cap1080p &&
            lastQualityBlockAv1 == blockAv1 &&
            lastQualityBlurGuard == blurGuard &&
            lastQualityMode == mode
        ) {
            return
        }
        removeScriptHandler(dprScriptHandler)
        dprScriptHandler = null
        removeScriptHandler(mediaPlaybackScriptHandler)
        mediaPlaybackScriptHandler = null
        removeScriptHandler(blurGuardScriptHandler)
        blurGuardScriptHandler = null
        lastQualityWebViewHash = wvHash
        lastQualityCap1080p = cap1080p
        lastQualityBlockAv1 = blockAv1
        lastQualityBlurGuard = blurGuard
        lastQualityMode = mode

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        if (blurGuard) {
            blurGuardScriptHandler = registerDocStartScript(
                webView,
                VIDEO_ACTIVE_BLUR_GUARD_SCRIPT.trimIndent(),
                setOf("*"),
                "blur guard"
            )
        }
        if (cap1080p) {
            dprScriptHandler = registerDocStartScript(
                webView,
                CAP_1080P_DPR_SCRIPT.trimIndent(),
                setOf("https://*.youtube.com", "https://youtube.com"),
                "1080p DPR"
            )
        }
        val policyJson = buildCodecPolicyJson(mode, cap)
        mediaPlaybackScriptHandler = registerDocStartScript(
            webView,
            buildMediaPlaybackScript(policyJson = policyJson),
            setOf("*"),
            "media playback"
        )
    }

    fun shouldAcceptThirdPartyCookies(level: dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel): Boolean {
        return level != dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.AGGRESSIVE
    }

    fun syncThirdPartyCookiePolicy(
        webView: WebView?,
        level: dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel
    ) {
        if (webView == null) return
        try {
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, shouldAcceptThirdPartyCookies(level))
        } catch (_: Throwable) {}
    }

    fun syncShieldDocumentStartScript(
        webView: WebView?,
        enabled: Boolean,
        level: dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel =
            lastShieldScriptLevel ?: dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.STANDARD
    ) {
        val wvHash = webView?.let { System.identityHashCode(it) } ?: 0
        if (webView != null &&
            lastShieldScriptWebViewHash == wvHash &&
            lastShieldScriptEnabled == enabled &&
            lastShieldScriptLevel == level
        ) {
            return
        }
        try {
            shieldScriptHandler?.remove()
        } catch (_: Throwable) {}
        shieldScriptHandler = null
        lastShieldScriptWebViewHash = wvHash
        lastShieldScriptEnabled = enabled
        lastShieldScriptLevel = level
        if (!enabled || webView == null) return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                shieldScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    buildShieldDocumentStartScript(level),
                    setOf("*")
                )
            } catch (t: Throwable) {
                android.util.Log.w("SecurityPolicy", "Failed to register shield script: ${t.message}")
            }
        }
    }

    fun buildShieldDocumentStartScript(
        level: dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel =
            dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.STANDARD
    ): String {
        val base = SHIELD_DOCUMENT_START_SCRIPT.trimIndent().trim()
        return if (level == dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.AGGRESSIVE) {
            base.replace("/*AG*/0", "1")
        } else {
            base.replace("/*AG*/0", "0")
        }
    }

    @Volatile
    var activeDocumentUrl: String? = null

    internal fun resolveServiceWorkerDocumentUrl(
        headers: Map<String, String>?,
        fallbackDocUrl: String?
    ): String? {
        return dev.veyra.tv.browser.filter.ResourceType.findHeaderIgnoreCase(headers, "Referer")
            ?.takeIf { it.isNotBlank() }
            ?: dev.veyra.tv.browser.filter.ResourceType.findHeaderIgnoreCase(headers, "Origin")
                ?.takeIf { it.isNotBlank() }
            ?: fallbackDocUrl?.takeIf { it.isNotBlank() }
    }

    const val SHIELD_DOCUMENT_START_SCRIPT = """(function(){try{var w=window,d=document,L=location,N=navigator,ag=/*AG*/0,nf=()=>{},O=Object.defineProperty,S=String,Q=q=>d.querySelector(q),F=(o,p,x)=>{try{O(o,p,x)}catch(e){}},AL='addEventListener',GS=getComputedStyle,ott=/(^|\.)((youtube|netflix|primevideo|sonyliv|zee5|jiocinema|tv\.apple)\.com|(jio)?hotstar\.(com|in))$/i.test(L.hostname);if(w.__vSD)return;w.__vSD=1;var mw={closed:0,focus:nf,blur:nf,close(){mw.closed=1},postMessage:nf,location:{href:''}},oO=w.open,ar=/accounts\.google\.|\/signin/i,isB=a=>{var h=a.getAttribute('href')||'';try{var p=new URL(h,L.href);return(a.target=='_blank'||/^https?:$/.test(p.protocol)&&p.host!=L.host)&&!ar.test(h)}catch(e){return 0}},adR=/doubleclick|googlesyndication|google-analytics|scorecardresearch|taboola|outbrain|criteo|adnxs|popads|exoclick|conviva|\/pagead|\/ptracking|ad-config|adblock|fundingchoices/i,fp=ag?adR:/pagead|ad-config|adblock|fundingchoices/i;w.open=function(u){return u&&ar.test(S(u))&&oO?oO.apply(this,arguments):mw};var oC=HTMLAnchorElement.prototype.click;HTMLAnchorElement.prototype.click=function(){return isB(this)?0:oC.apply(this,arguments)};var oE=EventTarget.prototype.dispatchEvent;EventTarget.prototype.dispatchEvent=function(e){return e&&e.type=='click'&&this.tagName=='A'&&!e.isTrusted&&isB(this)?!1:oE.apply(this,arguments)};[['canRunAds',!0],['isAdBlockActive',!1],['adblock',!1],['google_ad_status',1]].map(p=>F(w,p[0],{configurable:1,get:()=>p[1],set:nf}));var n={onDetected:()=>n,onNotDetected:c=>{c&&c();return n},check:()=>!1,emitEvent:nf,setOption:()=>n};w.fuckAdBlock=w.fuckAdBlock||n;w.blockAdBlock=w.blockAdBlock||n;if(!ott){(ag?'_pop,popunder,pu_loaded,exo_pop,popmagic,aclib':'_pop,popunder,exo_pop').split(',').map(k=>F(w,k,{configurable:1,get:()=>{throw new ReferenceError}}));var ti=/adblock|adbdetect|adsbygoogle/i,FE=w.fetch;['setInterval','setTimeout'].map(k=>{var o=w[k];o&&(w[k]=function(f){return ti.test(S(f))?0:o.apply(this,arguments)})});FE&&(w.fetch=function(i){return fp.test(i&&i.url||S(i))?Promise.resolve(new Response('{}',{headers:{'content-type':'application/json'}})):FE.apply(this,arguments)});var X=XMLHttpRequest.prototype,xO=X.open,xS=X.send;X.open=function(m,u){this._v=S(u);return xO.apply(this,arguments)};X.send=function(){if(this._v&&fp.test(this._v)){[['readyState',4],['status',200],['responseText','{}'],['response','{}']].map(p=>O(this,p[0],{value:p[1]}));return this.onload&&this.onload()}return xS.apply(this,arguments)}}var oB=N.sendBeacon&&N.sendBeacon.bind(N);oB&&(N.sendBeacon=(u,t)=>adR.test(S(u))?!0:oB(u,t));var OW=w.WebSocket;if(OW){var WS=function(u,p){var z=S(u);return /^wss?:/i.test(z)&&adR.test(z)?{url:z,readyState:3,send:nf,close:nf,[AL]:nf,removeEventListener:nf}:p?new OW(u,p):new OW(u)};WS.prototype=OW.prototype;WS.CONNECTING=0;WS.OPEN=1;WS.CLOSING=2;WS.CLOSED=3;w.WebSocket=WS}var br=/(^|[\s_-])(ads?box|ad[-_]?(banner|slot)|pub_300x250|banner[-_]?ad)([\s_-]|$)/i,HP=HTMLElement.prototype;['offsetHeight','offsetWidth','clientHeight'].map(k=>{var g=(Object.getOwnPropertyDescriptor(HP,k)||{}).get;g&&F(HP,k,{configurable:1,get(){var v=g.call(this);return v>0?v:br.test(this.className+' '+this.id)?(k[6]=='W'?300:1):0}})});var ul=()=>!ott&&!d.fullscreenElement&&!Q('[role=dialog]:not([aria-hidden=true])')&&Q('[id*=onetrust],.fc-consent-root,.qc-cmp2-container,.cc-window')&&[d.documentElement,d.body].map(e=>e&&GS(e).overflow=='hidden'&&e.style.setProperty('overflow','auto','important'));d[AL]('DOMContentLoaded',ul,{once:1});setTimeout(ul,1200);d[AL]('click',e=>{var t=e.target,a=t&&t.closest&&t.closest('a[href]'),K=()=>{e.preventDefault();e.stopImmediatePropagation()};if(a&&!e.isTrusted&&isB(a))return K();if(!t||/VIDEO|BUTTON/.test(t.tagName)||!Q('video'))return;var c=GS(t),r=t.getBoundingClientRect();if(/fixed|absolute/.test(c.position)&&r.width>w.innerWidth/2&&r.height>w.innerHeight/2&&(!+c.opacity||/0, 0, 0, 0|transparent/.test(c.backgroundColor))&&!t.querySelector('video')){t.style.pointerEvents='none';K();var u=d.elementFromPoint(e.clientX,e.clientY);u&&u!=t&&u.click&&u.click()}},1)}catch(e){}})();"""

    @Volatile
    private var serviceWorkerConfigured = false

    fun shouldCapDisplayTo1080p(
        mode: dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode,
        capability: dev.veyra.tv.browser.media.DeviceMediaCapability
    ): Boolean {
        return when (mode) {
            dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode.CAP_1080P -> true
            dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode.FORCE_4K_EXPERIMENTAL -> false
            dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode.AUTO ->
                capability.isLowRamDevice ||
                    (capability.totalMemBytes > 0L && capability.totalMemBytes <= TWO_HALF_GIB_BYTES) ||
                    !capability.isPhysical4k ||
                    !capability.hasAnyHw4kCodec
        }
    }

    fun shouldBlockAv1(
        mode: dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode,
        capability: dev.veyra.tv.browser.media.DeviceMediaCapability
    ): Boolean {
        if (!capability.hwAv14k) return true
        return capability.isLowRamDevice &&
            mode != dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode.FORCE_4K_EXPERIMENTAL
    }

    fun shouldCapDisplayTo1080p(context: Context): Boolean {
        val mode = dev.veyra.tv.browser.storage.BrowserPreferences.getVideoQualityMode(context)
        val cap = dev.veyra.tv.browser.media.MediaCapabilityProbe.getCapability(context)
        return shouldCapDisplayTo1080p(mode, cap)
    }

    private fun configureServiceWorkerBlocker() {
        if (serviceWorkerConfigured) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
        ) {
            return
        }
        try {
            serviceWorkerConfigured = true
            ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(
                object : ServiceWorkerClientCompat() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url?.toString() ?: return null
                        val host = request.url?.host?.lowercase() ?: ""
                        if (host == "ytimg.com" || host.endsWith(".ytimg.com") ||
                            host == "ggpht.com" || host.endsWith(".ggpht.com")
                        ) {
                            return null
                        }
                        if ((host == "googlevideo.com" || host.endsWith(".googlevideo.com")) &&
                            dev.veyra.tv.browser.filter.FilterListAdBlockingEngine.isMediaOrStreamingResource(url, host, request)
                        ) {
                            return null
                        }
                        val effectiveDocUrl = resolveServiceWorkerDocumentUrl(
                            request.requestHeaders,
                            activeDocumentUrl
                        )
                        return ContentBlocker.shouldIntercept(null, request, effectiveDocUrl)
                    }
                }
            )
        } catch (t: Throwable) {
            android.util.Log.w("SecurityPolicy", "ServiceWorkerClient setup skipped: ${t.message}")
        }
    }

    private val cookieFlushExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VeyraCookieFlush").apply { isDaemon = true }
    }

    fun flushCookies() {
        cookieFlushExecutor.execute {
            try {
                CookieManager.getInstance().flush()
            } catch (_: Exception) {
            }
        }
    }
}
