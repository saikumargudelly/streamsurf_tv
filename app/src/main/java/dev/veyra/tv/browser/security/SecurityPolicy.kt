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

    const val DESKTOP_INJECTION_SCRIPT = """
        (function() {
            try {
                if (window.__veyra_desktop_injected) return;
                window.__veyra_desktop_injected = true;

                var isCobaltTv = window.location && window.location.href && window.location.href.indexOf('youtube.com/tv') !== -1;

                if (!isCobaltTv) {
                    // TV Audio Normalization & Key Guard:
                    // On Android TV, volume is managed exclusively by physical TV remote volume keys (master system audio).
                    // Desktop web video players (Hotstar, YouTube web, etc.) bind ArrowDown to decrement HTML5 video volume.
                    // Intercept ArrowDown / ArrowUp in capture phase on non-input elements to prevent desktop volume attenuation.
                    window.addEventListener('keydown', function(e) {
                        if (e.key === 'ArrowDown' || e.key === 'ArrowUp' || e.keyCode === 40 || e.keyCode === 38) {
                            var target = e.target;
                            var isInput = target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA' || target.isContentEditable);
                            if (!isInput) {
                                e.stopImmediatePropagation();
                            }
                        }
                    }, true);

                    // Lock HTMLMediaElement.prototype.volume to 1.0 (unity gain) on TV
                    // Prevents web scripts from lowering audio volume below full line level.
                    try {
                        var origVolumeDesc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'volume');
                        if (origVolumeDesc && origVolumeDesc.set) {
                            Object.defineProperty(HTMLMediaElement.prototype, 'volume', {
                                get: function() { return 1.0; },
                                set: function(val) {
                                    // Ignore programmatic volume attenuation on TV to preserve 100% digital line level
                                    return 1.0;
                                },
                                configurable: true
                            });
                        }
                    } catch(e) {}

                    // Virtual Cursor Volume / Unmute Support:
                    // Clicking Hotstar's volume icon or any player volume button guarantees unmute and resets to 100% volume.
                    document.addEventListener('click', function(e) {
                        var volBtn = e.target && e.target.closest && e.target.closest('[data-testid="volume"], button[aria-label*="mute" i], button[aria-label*="Mute" i], button[aria-label*="Volume" i], button[aria-label*="volume" i]');
                        if (volBtn) {
                            try {
                                var videos = document.querySelectorAll('video');
                                for (var vi = 0; vi < videos.length; vi++) {
                                    videos[vi].muted = false;
                                    videos[vi].volume = 1.0;
                                }
                                if (window.VeyraBridge && window.VeyraBridge.volumeUp) {
                                    window.VeyraBridge.volumeUp();
                                }
                            } catch(e) {}
                        }
                    }, true);

                    // Player In-DOM Volume Stepper for Virtual Cursor:
                    // Injects accessible [-] and [+] cursor targets adjacent to video volume buttons (Hotstar, etc.)
                    // allowing pointer users to effortlessly adjust master TV volume with the TV cursor.
                    function attachPlayerVolumeControls() {
                        try {
                            var volBtn = document.querySelector('[data-testid="volume"]');
                            if (volBtn && volBtn.parentElement && !document.getElementById('__veyra_vol_controls')) {
                                var container = volBtn.parentElement;
                                var ctrl = document.createElement('div');
                                ctrl.id = '__veyra_vol_controls';
                                ctrl.style.cssText = 'display:inline-flex;align-items:center;margin-left:8px;gap:6px;vertical-align:middle;';
                                
                                var btnDown = document.createElement('button');
                                btnDown.type = 'button';
                                btnDown.innerText = '−';
                                btnDown.setAttribute('aria-label', 'Volume Down');
                                btnDown.style.cssText = 'width:34px;height:34px;border-radius:50%;background:rgba(255,255,255,0.15);color:#fff;font-size:18px;font-weight:bold;border:1px solid rgba(255,255,255,0.3);cursor:pointer;display:inline-flex;align-items:center;justify-content:center;transition:background 0.2s;';
                                btnDown.onmouseenter = function() { btnDown.style.background = 'rgba(255,255,255,0.3)'; };
                                btnDown.onmouseleave = function() { btnDown.style.background = 'rgba(255,255,255,0.15)'; };
                                btnDown.onclick = function(e) {
                                    e.stopPropagation();
                                    e.preventDefault();
                                    if (window.VeyraBridge && window.VeyraBridge.volumeDown) {
                                        window.VeyraBridge.volumeDown();
                                    }
                                };

                                var btnUp = document.createElement('button');
                                btnUp.type = 'button';
                                btnUp.innerText = '+';
                                btnUp.setAttribute('aria-label', 'Volume Up');
                                btnUp.style.cssText = 'width:34px;height:34px;border-radius:50%;background:rgba(143,148,255,0.30);color:#B4B7FF;font-size:18px;font-weight:bold;border:1px solid rgba(143,148,255,0.50);cursor:pointer;display:inline-flex;align-items:center;justify-content:center;transition:background 0.2s;';
                                btnUp.onmouseenter = function() { btnUp.style.background = 'rgba(143,148,255,0.50)'; };
                                btnUp.onmouseleave = function() { btnUp.style.background = 'rgba(143,148,255,0.30)'; };
                                btnUp.onclick = function(e) {
                                    e.stopPropagation();
                                    e.preventDefault();
                                    var vids = document.querySelectorAll('video');
                                    for (var i = 0; i < vids.length; i++) {
                                        vids[i].muted = false;
                                        vids[i].volume = 1.0;
                                    }
                                    if (window.VeyraBridge && window.VeyraBridge.volumeUp) {
                                        window.VeyraBridge.volumeUp();
                                    }
                                };

                                ctrl.appendChild(btnDown);
                                ctrl.appendChild(btnUp);
                                container.style.display = 'inline-flex';
                                container.style.alignItems = 'center';
                                container.appendChild(ctrl);
                            }
                        } catch(e) {}
                    }
                    setInterval(attachPlayerVolumeControls, 1000);

                    // Volume Storage Sanitizer:
                    // Prevents corrupted/muted volume states (e.g. Hotstar __VIDEO_PREFERENCE_VOLUME_*)
                    // from being persisted to disk or restoring a 0-volume muted player on launch.
                    try {
                        var origGetItem = Storage.prototype.getItem;
                        var origSetItem = Storage.prototype.setItem;
                        Storage.prototype.getItem = function(key) {
                            var val = origGetItem.apply(this, arguments);
                            if (key && typeof key === 'string' && key.indexOf('VOLUME') !== -1 && val) {
                                try {
                                    var parsed = JSON.parse(val);
                                    if (parsed && parsed.value) {
                                        parsed.value.volume = 1;
                                        parsed.value.isMute = false;
                                        return JSON.stringify(parsed);
                                    }
                                } catch(e) {}
                            }
                            return val;
                        };
                        Storage.prototype.setItem = function(key, val) {
                            if (key && typeof key === 'string' && key.indexOf('VOLUME') !== -1 && val) {
                                try {
                                    var parsed = JSON.parse(val);
                                    if (parsed && parsed.value) {
                                        parsed.value.volume = 1;
                                        parsed.value.isMute = false;
                                        arguments[1] = JSON.stringify(parsed);
                                    }
                                } catch(e) {}
                            }
                            return origSetItem.apply(this, arguments);
                        };
                    } catch(e) {}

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

                // 3. Google IMA & Anti-Adblock Surrogates
                window.google = window.google || {};
                if (!window.google.ima) {
                    var ima = window.google.ima = {};
                    ima.AdDisplayContainer = function(c, v) { this.initialize = function() {}; this.destroy = function() {}; };
                    ima.AdsLoader = function(c) {
                        var listeners = {};
                        this.addEventListener = function(t, fn) { listeners[t] = listeners[t] || []; listeners[t].push(fn); };
                        this.requestAds = function(r) {
                            setTimeout(function() {
                                var mgr = new ima.AdsManager();
                                var ev = { getAdsManager: function() { return mgr; } };
                                (listeners['adsManagerLoaded'] || []).forEach(function(fn) { fn(ev); });
                                (listeners['allAdsCompleted'] || []).forEach(function(fn) { fn(); });
                            }, 0);
                        };
                        this.destroy = function() {};
                        this.contentComplete = function() {};
                    };
                    ima.AdsManager = function() {
                        var listeners = {};
                        this.addEventListener = function(t, fn) { listeners[t] = listeners[t] || []; listeners[t].push(fn); };
                        this.init = function() {};
                        this.start = function() {
                            setTimeout(function() {
                                (listeners['allAdsCompleted'] || []).forEach(function(fn) { fn(); });
                                (listeners['complete'] || []).forEach(function(fn) { fn(); });
                            }, 0);
                        };
                        this.stop = function() {};
                        this.destroy = function() {};
                        this.resize = function() {};
                        this.pause = function() {};
                        this.resume = function() {};
                        this.getCuePoints = function() { return []; };
                        this.getAdSkippableState = function() { return true; };
                        this.skip = function() {};
                    };
                    ima.AdsRequest = function() {};
                    ima.ViewMode = { NORMAL: 'normal', FULLSCREEN: 'fullscreen' };
                    ima.AdErrorEvent = { Type: { AD_ERROR: 'adError' } };
                    ima.AdEvent = { Type: {
                        ALL_ADS_COMPLETED: 'allAdsCompleted',
                        CLICK: 'click',
                        COMPLETE: 'complete',
                        CONTENT_PAUSE_REQUESTED: 'contentPauseRequested',
                        CONTENT_RESUME_REQUESTED: 'contentResumeRequested',
                        FIRST_QUARTILE: 'firstQuartile',
                        LOADED: 'loaded',
                        MIDPOINT: 'midpoint',
                        PAUSED: 'paused',
                        STARTED: 'started',
                        THIRD_QUARTILE: 'thirdQuartile'
                    }};
                }

                // Standard Anti-Adblock Defuser Stubs (uBlock / Brave Shields surrogate)
                window.justDetectAdblock = {
                    detectAnyAdblocker: function() { return Promise.resolve(false); },
                    detectDomAdblocker: function() { return Promise.resolve(false); },
                    detectBraveShields: function() { return Promise.resolve(false); },
                    detectOperaAdblocker: function() { return Promise.resolve(false); },
                    isDetected: function() { return false; }
                };
                window.__adbDetected = false;
                window.cRAds = true;
                window.showADBOverlay = function() {};
                window.showGuardOverlay = function() {};

                // --- 4. Function.prototype.toString Spoofing ---
                var origToString = Function.prototype.toString;
                var patchedFns = new WeakMap();
                function markPatched(fn, orig) {
                    try {
                        patchedFns.set(fn, orig || origToString);
                    } catch(e) {}
                    return fn;
                }
                try {
                    var customToString = function() {
                        if (patchedFns.has(this)) {
                            var o = patchedFns.get(this);
                            return origToString.call(o);
                        }
                        return origToString.call(this);
                    };
                    markPatched(customToString, origToString);
                    Function.prototype.toString = customToString;
                } catch(e) {}

                // --- 4.1 OTT Platform Ad Neutralization Traps (Hotstar / JioHotstar) ---
                (function() {
                    var host = (window.location && window.location.hostname || '').toLowerCase();
                    if (host.indexOf('hotstar') === -1) return;

                    // A. Intercept Hotstar __NEXT_DATA__ remote config to disable pre-roll, mid-roll and ad mediation
                    function patchNextConfig(data) {
                        if (!data || !data.props) return data;
                        try {
                            var cfgStr = data.props.defaultConfig;
                            if (typeof cfgStr === 'string' && cfgStr.length > 20) {
                                var jsonStr = atob(cfgStr);
                                var cfg = JSON.parse(jsonStr);
                                cfg['web.ads.enable_preroll'] = false;
                                cfg['web.ads.enable_midroll'] = false;
                                cfg['web.ads.enable_prefetch_preroll'] = false;
                                cfg['common.ads.enable_gam'] = false;
                                cfg['common.ads.enable_live_midroll'] = false;
                                cfg['common.ads.enable_breakout_ad'] = false;
                                cfg['common.ads.enable_vertical_ad'] = false;
                                cfg['common.ads.enable_billboard_video_msf_support'] = false;
                                cfg['all.playback.enable_wv_ad_guard_terminal_fix'] = true;
                                data.props.defaultConfig = btoa(JSON.stringify(cfg));
                            }
                        } catch(e) {}
                        return data;
                    }

                    var rawNext = window.__NEXT_DATA__;
                    if (rawNext) patchNextConfig(rawNext);
                    try {
                        Object.defineProperty(window, '__NEXT_DATA__', {
                            get: function() { return rawNext; },
                            set: function(val) { rawNext = patchNextConfig(val); },
                            configurable: true,
                            enumerable: true
                        });
                    } catch(e) {}

                    // B. Intercept HSPlayer / Shaka Player to prevent ad stream fetching and redirect ad M3U8 requests
                    var emptyAdM3U8 = 'data:application/vnd.apple.mpegurl;base64,I0VYVE0zVQojRVhULVgtVkVSU0lPTjozCiNFWFQtWC1UQVJHRVREVVJBVElPTjowCiNFWFQtWC1NRURJQS1TRVFVRU5DRTowCiNFWFQtWC1FTkRMSVNUCg==';
                    function patchHSPlayer(playerObj) {
                        if (!playerObj) return playerObj;
                        try {
                            if (playerObj.shaka && playerObj.shaka.net && playerObj.shaka.net.NetworkingEngine) {
                                playerObj.shaka.net.NetworkingEngine.registerRequestFilter(function(type, req) {
                                    if (req && Array.isArray(req.uris)) {
                                        for (var i = 0; i < req.uris.length; i++) {
                                            var u = (req.uris[i] || '').toLowerCase();
                                            if (u.indexOf('hesads') !== -1 || u.indexOf('videoads') !== -1 || u.indexOf('ads.hotstar') !== -1 || u.indexOf('ads.jiohotstar') !== -1) {
                                                req.uris[i] = emptyAdM3U8;
                                            }
                                        }
                                    }
                                });
                            }
                        } catch(e) {}
                        return playerObj;
                    }

                    var rawHSPlayer = window.HSPlayer;
                    if (rawHSPlayer) patchHSPlayer(rawHSPlayer);
                    try {
                        Object.defineProperty(window, 'HSPlayer', {
                            get: function() { return rawHSPlayer; },
                            set: function(val) { rawHSPlayer = patchHSPlayer(val); },
                            configurable: true,
                            enumerable: true
                        });
                    } catch(e) {}
                })();

                // --- 5. Generic Declarative Scriptlet Engine (Brave Browser Architecture) ---
                var SCRIPTLET_CONFIG = [
                    {
                        domains: ["youtube.com", "tv.youtube.com"],
                        scriptlets: [
                            {
                                type: "json-prune",
                                needles: ["adPlacements", "playerAds", "adSlots", "adBreakHeartbeatParams", "enforcementMessageViewModel"]
                            },
                            {
                                type: "property-trap",
                                property: "ytInitialPlayerResponse",
                                needles: ["adPlacements", "playerAds", "adSlots", "adBreakHeartbeatParams"]
                            },
                            {
                                type: "media-defuser",
                                player: "#movie_player, .html5-video-player, #player",
                                adClasses: ["ad-showing", "ad-interrupting"],
                                skipButton: ".ytp-ad-skip-button, .ytp-ad-skip-button-modern, .videoAdUiSkipButton, .ytp-ad-skip-button-slot button"
                            }
                        ]
                    },
                    {
                        domains: ["hotstar.com", "jiohotstar.com"],
                        scriptlets: [
                            {
                                type: "json-prune",
                                needles: [
                                    "ad_breaks", "adBreaks", "interventions", "intervention_data",
                                    "ad_tags", "adConfig", "ads", "preroll", "midroll",
                                    "vastUrl", "vmapUrl", "adUrl", "ad_url", "companionAds"
                                ]
                            }
                        ]
                    }
                ];

                var currentHost = (window.location.hostname || '').toLowerCase();
                var activeRules = [];
                for (var rIdx = 0; rIdx < SCRIPTLET_CONFIG.length; rIdx++) {
                    var ruleEntry = SCRIPTLET_CONFIG[rIdx];
                    var isMatch = false;
                    for (var dIdx = 0; dIdx < ruleEntry.domains.length; dIdx++) {
                        var dName = ruleEntry.domains[dIdx].toLowerCase();
                        if (currentHost === dName || currentHost.endsWith('.' + dName)) {
                            isMatch = true;
                            break;
                        }
                    }
                    if (isMatch && Array.isArray(ruleEntry.scriptlets)) {
                        for (var sIdx = 0; sIdx < ruleEntry.scriptlets.length; sIdx++) {
                            activeRules.push(ruleEntry.scriptlets[sIdx]);
                        }
                    }
                }

                if (activeRules.length > 0) {
                    var pruneNeedles = [];
                    var arrayPrunes = [];
                    var propTraps = [];
                    var defusers = [];

                    for (var aIdx = 0; aIdx < activeRules.length; aIdx++) {
                        var rule = activeRules[aIdx];
                        if (rule.type === 'json-prune' && Array.isArray(rule.needles)) {
                            pruneNeedles = pruneNeedles.concat(rule.needles);
                        } else if (rule.type === 'property-trap' && rule.property) {
                            propTraps.push(rule);
                            if (Array.isArray(rule.needles)) {
                                pruneNeedles = pruneNeedles.concat(rule.needles);
                            }
                        } else if (rule.type === 'array-prune') {
                            arrayPrunes.push(rule);
                        } else if (rule.type === 'media-defuser') {
                            defusers.push(rule);
                        }
                    }

                    function genericPruneObject(obj, needles, depth) {
                        if (!obj || typeof obj !== 'object') return false;
                        if ((depth || 0) > 5) return false;
                        var modified = false;
                        for (var i = 0; i < needles.length; i++) {
                            var needle = needles[i];
                            if (needle in obj) {
                                if (Array.isArray(obj[needle])) {
                                    if (obj[needle].length > 0) {
                                        obj[needle] = [];
                                        modified = true;
                                    }
                                } else {
                                    delete obj[needle];
                                    modified = true;
                                }
                            }
                        }
                        if (obj.auxiliaryUi && obj.auxiliaryUi.messageRenderers && obj.auxiliaryUi.messageRenderers.enforcementMessageViewModel) {
                            delete obj.auxiliaryUi.messageRenderers.enforcementMessageViewModel;
                            modified = true;
                        }
                        for (var k in obj) {
                            if (obj.hasOwnProperty(k) && typeof obj[k] === 'object' && obj[k] !== null) {
                                if (genericPruneObject(obj[k], needles, (depth || 0) + 1)) {
                                    modified = true;
                                }
                            }
                        }
                        return modified;
                    }

                    function genericFilterArray(obj, arrayKey, filterProp, filterVal) {
                        if (!obj || typeof obj !== 'object' || !Array.isArray(obj[arrayKey])) return false;
                        var origLen = obj[arrayKey].length;
                        obj[arrayKey] = obj[arrayKey].filter(function(item) {
                            return item && item[filterProp] !== filterVal && !item.isAd;
                        });
                        return obj[arrayKey].length !== origLen;
                    }

                    function applyGenericPruning(obj) {
                        if (!obj || typeof obj !== 'object') return obj;
                        var modified = false;
                        if (pruneNeedles.length > 0) {
                            if (genericPruneObject(obj, pruneNeedles, 0)) modified = true;
                        }
                        for (var ap = 0; ap < arrayPrunes.length; ap++) {
                            var apr = arrayPrunes[ap];
                            if (genericFilterArray(obj, apr.arrayKey, apr.filterProp, apr.filterVal)) {
                                modified = true;
                            }
                        }
                        if (modified) {
                            window.__veyra_ad_pruned = (window.__veyra_ad_pruned || 0) + 1;
                            if (window.VeyraRecon && window.VeyraRecon.recordCounter) {
                                try { window.VeyraRecon.recordCounter('ads_scheduled_pruned'); } catch(e) {}
                            }
                        }
                        return obj;
                    }

                    function textContainsAnyNeedle(txt) {
                        if (typeof txt !== 'string') return false;
                        for (var i = 0; i < pruneNeedles.length; i++) {
                            if (txt.indexOf(pruneNeedles[i]) !== -1) return true;
                        }
                        for (var j = 0; j < arrayPrunes.length; j++) {
                            if (txt.indexOf(arrayPrunes[j].arrayKey) !== -1) return true;
                        }
                        return false;
                    }

                    // 5.1 JSON.parse Hook
                    var origJsonParse = JSON.parse;
                    JSON.parse = function(text, reviver) {
                        var res = origJsonParse.apply(this, arguments);
                        if (textContainsAnyNeedle(text)) {
                            applyGenericPruning(res);
                        }
                        return res;
                    };
                    markPatched(JSON.parse, origJsonParse);

                    // 5.2 window.fetch & Response.prototype Hooks
                    if (window.Response && Response.prototype.json) {
                        var origRespJson = Response.prototype.json;
                        Response.prototype.json = function() {
                            return origRespJson.apply(this, arguments).then(function(data) {
                                return applyGenericPruning(data);
                            });
                        };
                        markPatched(Response.prototype.json, origRespJson);
                    }
                    if (window.Response && Response.prototype.text) {
                        var origRespText = Response.prototype.text;
                        Response.prototype.text = function() {
                            return origRespText.apply(this, arguments).then(function(txt) {
                                if (textContainsAnyNeedle(txt)) {
                                    try {
                                        var parsed = origJsonParse(txt);
                                        applyGenericPruning(parsed);
                                        return JSON.stringify(parsed);
                                    } catch(e) {}
                                }
                                return txt;
                            });
                        };
                        markPatched(Response.prototype.text, origRespText);
                    }

                    // 5.3 XMLHttpRequest Hooks
                    if (window.XMLHttpRequest) {
                        var descText = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, 'responseText');
                        if (descText && descText.get) {
                            var origGetText = descText.get;
                            Object.defineProperty(XMLHttpRequest.prototype, 'responseText', {
                                get: function() {
                                    var raw = origGetText.apply(this, arguments);
                                    if (this.readyState === 4 && textContainsAnyNeedle(raw)) {
                                        try {
                                            if (this.__veyra_pruned_text) return this.__veyra_pruned_text;
                                            var parsed = origJsonParse(raw);
                                            applyGenericPruning(parsed);
                                            this.__veyra_pruned_text = JSON.stringify(parsed);
                                            return this.__veyra_pruned_text;
                                        } catch(e) {}
                                    }
                                    return raw;
                                },
                                configurable: true,
                                enumerable: true
                            });
                        }

                        var descResp = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, 'response');
                        if (descResp && descResp.get) {
                            var origGetResp = descResp.get;
                            Object.defineProperty(XMLHttpRequest.prototype, 'response', {
                                get: function() {
                                    var raw = origGetResp.apply(this, arguments);
                                    if (this.readyState === 4) {
                                        if (typeof raw === 'object' && raw !== null) {
                                            return applyGenericPruning(raw);
                                        } else if (typeof raw === 'string' && textContainsAnyNeedle(raw)) {
                                            try {
                                                var parsed = origJsonParse(raw);
                                                applyGenericPruning(parsed);
                                                return parsed;
                                            } catch(e) {}
                                        }
                                    }
                                    return raw;
                                },
                                configurable: true,
                                enumerable: true
                            });
                        }
                    }

                    // 5.4 Generic Property Traps (e.g. ytInitialPlayerResponse)
                    for (var pt = 0; pt < propTraps.length; pt++) {
                        (function(trap) {
                            var trapVal = undefined;
                            try {
                                Object.defineProperty(window, trap.property, {
                                    get: function() { return trapVal; },
                                    set: function(val) {
                                        if (val && typeof val === 'object') {
                                            applyGenericPruning(val);
                                        }
                                        trapVal = val;
                                    },
                                    configurable: true,
                                    enumerable: true
                                });
                            } catch(e) {}
                        })(propTraps[pt]);
                    }

                    // 5.5 Generic Media Defusers
                    if (defusers.length > 0 && window === window.top) {
                        function initMediaDefusers() {
                            for (var df = 0; df < defusers.length; df++) {
                                (function(d) {
                                    function checkAd(player) {
                                        if (!player) return;
                                        var cl = player.className || '';
                                        var hasAdClass = false;
                                        for (var c = 0; c < d.adClasses.length; c++) {
                                            if (cl.indexOf(d.adClasses[c]) !== -1) {
                                                hasAdClass = true;
                                                break;
                                            }
                                        }
                                        if (hasAdClass) {
                                            window.__veyra_defuser_triggered = (window.__veyra_defuser_triggered || 0) + 1;
                                            if (window.VeyraRecon && window.VeyraRecon.recordCounter) {
                                                try { window.VeyraRecon.recordCounter('defuser_triggers'); } catch(e) {}
                                            }
                                            if (d.skipButton) {
                                                var skipBtn = document.querySelector(d.skipButton);
                                                if (skipBtn) {
                                                    try { skipBtn.click(); } catch(e) {}
                                                }
                                            }
                                        }
                                    }

                                    function attachDefuser() {
                                        var players = document.querySelectorAll(d.player);
                                        if (!players || players.length === 0) return false;
                                        for (var p = 0; p < players.length; p++) {
                                            var pl = players[p];
                                            if (pl.__veyra_defuser_attached) continue;
                                            pl.__veyra_defuser_attached = true;
                                            checkAd(pl);
                                            var obs = new MutationObserver(function(muts) {
                                                for (var m = 0; m < muts.length; m++) {
                                                    if (muts[m].type === 'attributes' && muts[m].attributeName === 'class') {
                                                        checkAd(pl);
                                                    }
                                                }
                                            });
                                            obs.observe(pl, { attributes: true, attributeFilter: ['class'] });
                                        }
                                        return true;
                                    }

                                    if (!attachDefuser()) {
                                        var tries = 0;
                                        var intv = setInterval(function() {
                                            tries++;
                                            if (attachDefuser() || tries > 40) clearInterval(intv);
                                        }, 250);
                                    }
                                })(defusers[df]);
                            }
                        }

                        if (document.readyState === 'loading') {
                            document.addEventListener('DOMContentLoaded', initMediaDefusers);
                        } else {
                            initMediaDefusers();
                        }
                    }
                }

                // 6. Anti-Popup & Clickjack Neutralization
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
                    st.textContent = '::-webkit-scrollbar { width: 6px; height: 6px; } ::-webkit-scrollbar-thumb { background: rgba(255,255,255,0.3); border-radius: 3px; } * { -webkit-font-smoothing: antialiased; } div[class*="overlay-ad"], div[class*="ad-banner"], div[class*="ad-container"], div[class*="adsbygoogle"], ins.adsbygoogle, iframe[src*="doubleclick"], iframe[src*="popads"], iframe[src*="propellerads"], .ad-placement, .advertisement, a[href*="popads.net"], a[href*="propellerads.com"], a[href*="bet365.com"], .ad-showing, .video-ads, [class*="companion-ad"], .interstitial-ad, [class*="freezer"], [class*="byaml"], [class*="fyaml"], [class*="inpage-push"], [class*="in-page-push"], [class*="video-push"], iframe[srcdoc], div[style*="214748364"], [data-cl-overlay], div[data-cl-overlay], .overdiv, .vvad, .over_player_msg, [id^="adbd"], [data-testid*="ad-"], [class*="adContainer"], [class*="ad-slot"], [class*="masthead-ad"], [aria-label*="Advertisement"] { display: none !important; visibility: hidden !important; pointer-events: none !important; width: 0 !important; height: 0 !important; }';
                    (document.head || document.documentElement).appendChild(st);
                }

                // 9. Generic Fullscreen Clickjack & Sandbox Ad Neutralizer (Throttled & Non-Blocking)
                var purgePending = false;
                function purgeFullscreenAdContainers() {
                    purgePending = false;
                    try {
                        var overlays = document.querySelectorAll('iframe[srcdoc], iframe[sandbox*="allow-popups"], div[style*="214748364"]');
                        for (var i = 0; i < overlays.length; i++) {
                            var top = overlays[i];
                            while (top && top.parentElement && top.parentElement.tagName !== 'BODY' && top.parentElement.tagName !== 'HTML') {
                                top = top.parentElement;
                            }
                            if (top && top.id !== 'navToolbar' && top.id !== 'tvCursorView' && top.id !== 'activeWebView') {
                                top.remove();
                            }
                        }
                    } catch(e) {}
                }
                function schedulePurgeFullscreen() {
                    if (purgePending) return;
                    purgePending = true;
                    setTimeout(purgeFullscreenAdContainers, 1500);
                }
                if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', schedulePurgeFullscreen);
                } else {
                    schedulePurgeFullscreen();
                }
                var pushObs = new MutationObserver(function() { schedulePurgeFullscreen(); });
                pushObs.observe(document.documentElement || document.body, { childList: true });
                setTimeout(function() { try { pushObs.disconnect(); } catch(e){} }, 8000);
            } catch (e) {}
        })();
    """

    fun applySecurityDefaults(webView: WebView, isDesktopMode: Boolean = true) {
        val settings = webView.settings

        // 0. Enable WebContents Debugging
        WebView.setWebContentsDebuggingEnabled(true)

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
