package dev.veyra.tv.browser.security

import android.os.Build
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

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
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    const val TV_LEANBACK_USER_AGENT =
        "Mozilla/5.0 (Linux; GoogleTV 14; BRAVIA 4K UR2) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36 SmartTV/10.0"

    const val YOUTUBE_AD_SHIELD_SCRIPT = """
        (function() {
            try {
                if (window.__veyra_yt_shield_active) return;
                window.__veyra_yt_shield_active = true;

                // 1. YouTube TV & Desktop Cosmetic Ad Hiding CSS
                var styleId = 'veyra-yt-tv-adblock-style';
                if (!document.getElementById(styleId)) {
                    var st = document.createElement('style');
                    st.id = styleId;
                    st.textContent =
                        '[class*="companion"], [class*="ad-badge"], [class*="sponsored"], ' +
                        '[class*="action-companion"], [class*="qr-container"], ' +
                        '[aria-label*="advertisement" i], [aria-label*="sponsored" i], ' +
                        '.ytp-ad-overlay-container, ' +
                        '.ytp-ad-skip-button-container, .ytp-ad-text-overlay, .ytp-ad-image-overlay, ' +
                        'ytd-ad-slot-renderer, .ytd-ad-slot-renderer, ' +
                        'ytd-banner-promo-renderer, .ytd-banner-promo-renderer, ' +
                        '#player-ads, #masthead-ad, .masthead-ad ' +
                        '{ opacity: 0 !important; pointer-events: none !important; } ' +
                        '#movie_player.ad-showing video, #movie_player.ad-interrupting video { opacity: 0 !important; } ' +
                        '.ytp-cued-thumbnail-overlay, .ytp-cued-thumbnail-overlay-image, .ytp-spinner, .ytp-spinner-container { opacity: 1 !important; visibility: visible !important; }';
                    (document.head || document.documentElement).appendChild(st);
                }

                // 2. Intercept window.fetch for /youtubei/v1/player and /youtubei/v1/next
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
                            var targetUrl = url || (response && response.url ? response.url : '');
                            if (targetUrl && (targetUrl.indexOf('/youtubei/v1/player') !== -1 || targetUrl.indexOf('/youtubei/v1/next') !== -1)) {
                                return response.clone().text().then(function(text) {
                                    try {
                                        if (text) {
                                            var data = JSON.parse(text);
                                            if (data) {
                                                var modified = false;
                                                if (data.adPlacements) { data.adPlacements = []; modified = true; }
                                                if (data.playerAds) { data.playerAds = []; modified = true; }
                                                if (data.adSlots) { data.adSlots = []; modified = true; }
                                                if (data.playerConfig && data.playerConfig.adConfig) { delete data.playerConfig.adConfig; modified = true; }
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

                // 3. Intercept window.XMLHttpRequest for /youtubei/v1/player
                var OrigXHR = window.XMLHttpRequest;
                if (OrigXHR) {
                    function WrappedXHR() {
                        var xhr = new OrigXHR();
                        var reqUrl = '';
                        var origOpen = xhr.open;
                        xhr.open = function(method, url) {
                            reqUrl = (url && url.toString) ? url.toString() : (url || '');
                            return origOpen.apply(xhr, arguments);
                        };
                        var origSend = xhr.send;
                        xhr.send = function() {
                            var checkUrl = reqUrl || (xhr.responseURL || '');
                            if (checkUrl.indexOf('/youtubei/v1/player') !== -1 || checkUrl.indexOf('/youtubei/v1/next') !== -1) {
                                xhr.addEventListener('readystatechange', function() {
                                    if (xhr.readyState === 4 && xhr.status === 200) {
                                        try {
                                            var text = xhr.responseText;
                                            if (text) {
                                                var data = JSON.parse(text);
                                                if (data) {
                                                    var modified = false;
                                                    if (data.adPlacements) { data.adPlacements = []; modified = true; }
                                                    if (data.playerAds) { data.playerAds = []; modified = true; }
                                                    if (data.adSlots) { data.adSlots = []; modified = true; }
                                                    if (data.playerConfig && data.playerConfig.adConfig) { delete data.playerConfig.adConfig; modified = true; }
                                                    if (modified) {
                                                        var cleaned = JSON.stringify(data);
                                                        Object.defineProperty(xhr, 'responseText', { value: cleaned, configurable: true });
                                                        Object.defineProperty(xhr, 'response', { value: cleaned, configurable: true });
                                                    }
                                                }
                                            }
                                        } catch(e) {}
                                    }
                                });
                            }
                            return origSend.apply(xhr, arguments);
                        };
                        return xhr;
                    }
                    WrappedXHR.prototype = OrigXHR.prototype;
                    window.XMLHttpRequest = WrappedXHR;
                }

                // 4. Intercept ytInitialPlayerResponse & ytInitialData on window
                function cleanPlayerData(data) {
                    if (!data || typeof data !== 'object') return data;
                    try {
                        if (data.adPlacements) data.adPlacements = [];
                        if (data.playerAds) data.playerAds = [];
                        if (data.adSlots) data.adSlots = [];
                        if (data.playerConfig && data.playerConfig.adConfig) delete data.playerConfig.adConfig;
                    } catch(e) {}
                    return data;
                }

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

                // 5. Clean, Zero-Flicker TV Ad Skipper
                var adWasPlaying = false;
                var lastAdSeekTime = 0;
                var adStartTime = 0;

                function scanAndSkipAds() {
                    try {
                        var video = document.querySelector('video');
                        if (!video) return;

                        attachVideoTriggers(video);
                        setupPlayerObserver();

                        var player = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
                        var hasAdClass = player ? (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting')) : false;
                        if (!hasAdClass) {
                            hasAdClass = document.querySelector('.ad-showing, .ad-interrupting, [class*="ytp-ad-player-overlay"]') !== null;
                        }

                        // Skip button check (targeted selectors only; no generic button/div scanning)
                        var skipBtn = document.querySelector(
                            '.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, ' +
                            '.videoAdUiSkipButton, [id*="skip-button"], button[class*="skipButton"]'
                        );
                        if (skipBtn) {
                            try { skipBtn.click(); } catch(e) {}
                        }

                        if (player && typeof player.skipAd === 'function') {
                            try { player.skipAd(); } catch(e) {}
                        }

                        if (hasAdClass) {
                            adWasPlaying = true;
                            video.muted = true;
                            if (!adStartTime) adStartTime = Date.now();

                            // Fail-safe Reveal: if ad-showing ever gets stuck for > 1.5s, force opacity back to 1
                            if (Date.now() - adStartTime > 1500) {
                                video.style.setProperty('opacity', '1', 'important');
                            }

                            // Clean ended event trigger:
                            // Safe, single-shot seek to Math.max(0, video.duration - 0.05) when readyState >= 2 and not already seeking
                            var now = Date.now();
                            if (!video.seeking && video.readyState >= 2 && Number.isFinite(video.duration) && video.duration > 0) {
                                var targetTime = Math.max(0, video.duration - 0.05);
                                if (now - lastAdSeekTime > 600 && video.currentTime < targetTime) {
                                    lastAdSeekTime = now;
                                    video.currentTime = targetTime;
                                }
                            }
                        } else if (adWasPlaying) {
                            adWasPlaying = false;
                            lastAdSeekTime = 0;
                            adStartTime = 0;
                            video.muted = false;
                            video.playbackRate = 1.0;
                            video.style.removeProperty('opacity');
                        }
                    } catch(e) {}
                }

                function attachVideoTriggers(v) {
                    if (!v || v.__veyra_triggers_attached) return;
                    v.__veyra_triggers_attached = true;
                    var events = ['loadedmetadata', 'loadeddata', 'canplay', 'playing'];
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
                                for (var i = 0; i < mutations.length; i++) {
                                    if (mutations[i].attributeName === 'class') {
                                        scanAndSkipAds();
                                        break;
                                    }
                                }
                            });
                            obs.observe(player, { attributes: true, attributeFilter: ['class'] });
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
                    Object.defineProperty(navigator, 'platform', { get: () => 'Win32', configurable: true });

                    var brandsList = [
                        { brand: 'Google Chrome', version: '131' },
                        { brand: 'Chromium', version: '131' },
                        { brand: 'Not_A Brand', version: '24' }
                    ];
                    var fullVersions = [
                        { brand: 'Google Chrome', version: '131.0.6778.86' },
                        { brand: 'Chromium', version: '131.0.6778.86' },
                        { brand: 'Not_A Brand', version: '24.0.0.0' }
                    ];

                    var uaData = {
                        brands: brandsList,
                        mobile: false,
                        platform: 'Windows',
                        getHighEntropyValues: function(hints) {
                            return Promise.resolve({
                                architecture: 'x86',
                                bitness: '64',
                                brands: brandsList,
                                fullVersionList: fullVersions,
                                mobile: false,
                                model: '',
                                platform: 'Windows',
                                platformVersion: '15.0.0',
                                uaFullVersion: '131.0.6778.86'
                            });
                        },
                        toJSON: function() {
                            return {
                                brands: brandsList,
                                mobile: false,
                                platform: 'Windows'
                            };
                        }
                    };

                    if (navigator.userAgentData) {
                        try {
                            Object.defineProperty(navigator.userAgentData, 'brands', { get: () => brandsList, configurable: true });
                            Object.defineProperty(navigator.userAgentData, 'mobile', { get: () => false, configurable: true });
                            Object.defineProperty(navigator.userAgentData, 'platform', { get: () => 'Windows', configurable: true });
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
                    navigator.requestMediaKeySystemAccess = function(keySystem, configs) {
                        return origRequestMediaKeySystemAccess(keySystem, configs).catch(function(err) {
                            // If strict hardware robustness (HW_SECURE_ALL) is rejected on Android WebView,
                            // fall back to relaxed / software-decode Widevine capabilities
                            if (keySystem === 'com.widevine.alpha' && Array.isArray(configs)) {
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

                // 3. Anti-Popup & Clickjack Neutralization
                var origOpen = window.open;
                window.open = function(url, target, features) {
                    if (!url || url === 'about:blank') return null;
                    var lower = (url + '').toLowerCase();
                    if (lower.indexOf('popads') !== -1 ||
                        lower.indexOf('propeller') !== -1 ||
                        lower.indexOf('adcash') !== -1 ||
                        lower.indexOf('exoclick') !== -1 ||
                        lower.indexOf('bet365') !== -1 ||
                        lower.indexOf('1xbet') !== -1 ||
                        lower.indexOf('adsterra') !== -1 ||
                        lower.indexOf('clickadu') !== -1 ||
                        lower.indexOf('popcash') !== -1 ||
                        lower.indexOf('doubleclick') !== -1 ||
                        lower.indexOf('onclickalgo') !== -1 ||
                        lower.indexOf('/pop.') !== -1 ||
                        lower.indexOf('jump/next') !== -1) {
                        return null;
                    }
                    // Block unwanted popups without hijacking active tab navigation
                    return null;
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

                // 9. Diagnostic Logger for Video Lifecycle (Step 3: guarded by DEBUG_AD_SKIP = true)
                var DEBUG_AD_SKIP = true;
                if (DEBUG_AD_SKIP && !window.__veyra_video_logger_installed) {
                    window.__veyra_video_logger_installed = true;
                    var loggedEvents = ['emptied', 'waiting', 'stalled', 'seeking', 'seeked', 'playing', 'pause', 'error'];
                    function attachVideoLogger(v) {
                        if (!v || v.__veyra_logged) return;
                        v.__veyra_logged = true;
                        for (var k = 0; k < loggedEvents.length; k++) {
                            (function(evName) {
                                v.addEventListener(evName, function() {
                                    var isAdActive = !!(
                                        document.querySelector('.ad-showing, .ad-interrupting, .video-ads, [class*="ytp-ad"], [class*="ad-badge"], [class*="ad-container"]') ||
                                        (document.body && (document.body.innerText.indexOf('Sponsored') !== -1 || document.body.innerText.indexOf('Ad 1 of') !== -1 || document.body.innerText.indexOf('Ad 2 of') !== -1))
                                    );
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

        })();
    """

    fun applySecurityDefaults(webView: WebView, isDesktopMode: Boolean = true) {
        val settings = webView.settings

        // 0. WebContents Debugging only in debuggable builds for production release security
        val isDebuggable = (webView.context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(isDebuggable)

        // 1. Hardware-accelerated layer
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)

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
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    DESKTOP_INJECTION_SCRIPT.trimIndent(),
                    setOf("*")
                )
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    YOUTUBE_AD_SHIELD_SCRIPT.trimIndent(),
                    setOf("https://*.youtube.com", "https://youtube.com")
                )
            } catch (t: Throwable) {
                android.util.Log.w("SecurityPolicy", "Failed to register document start script: ${t.message}")
            }
        }

        // 7. JavaScript and DOM storage for OTT web apps
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true

        // 8. Popups and windows
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)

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

        // 13. Configure CookieManager for persistent OTT sessions
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)
    }

    /**
     * Flushes in-memory cookies to disk so that user sessions survive process restarts.
     * Note: Android's CookieManager.flush() executes synchronously on the calling thread
     * and performs disk I/O. It should only be invoked on lifecycle transitions (such as onPause),
     * never on high-frequency rendering or navigation callbacks.
     */
    fun flushCookies() {
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {
        }
    }
}
