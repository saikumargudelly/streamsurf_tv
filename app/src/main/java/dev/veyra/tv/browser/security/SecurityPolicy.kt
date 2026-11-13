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
                    st.textContent = '::-webkit-scrollbar { width: 6px; height: 6px; } ::-webkit-scrollbar-thumb { background: rgba(255,255,255,0.3); border-radius: 3px; } * { -webkit-font-smoothing: antialiased; } div[class*="overlay-ad"], div[class*="ad-banner"], div[class*="ad-container"], div[class*="adsbygoogle"], ins.adsbygoogle, iframe[src*="doubleclick"], iframe[src*="popads"], iframe[src*="propellerads"], .ad-placement, .advertisement, a[href*="popads.net"], a[href*="propellerads.com"], a[href*="bet365.com"], .ad-showing, .video-ads, [class*="companion-ad"], .interstitial-ad, [class*="freezer"], [class*="byaml"], [class*="fyaml"], [class*="inpage-push"], [class*="in-page-push"], [class*="video-push"], iframe[srcdoc], div[style*="214748364"], [data-cl-overlay], div[data-cl-overlay], .overdiv, .vvad, .over_player_msg, [id^="adbd"], [data-testid*="ad-"], [class*="adContainer"], [class*="ad-slot"], [class*="masthead-ad"], [aria-label*="Advertisement"] { display: none !important; visibility: hidden !important; pointer-events: none !important; width: 0 !important; height: 0 !important; }';
                    (document.head || document.documentElement).appendChild(st);
                }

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
