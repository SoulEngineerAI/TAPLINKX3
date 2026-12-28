package com.TapLinkX3.app

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

/**
 * Built-in ad blocking for the browser's WebViews. Four layers:
 * 1. **Requests**: subresources (scripts, images, frames, XHR) to a listed ad, tracker or malware
 *    domain get an empty response ([intercept]). This includes service-worker requests.
 * 2. **Redirects**: the page jumping to another site is blocked unless the user tapped a link to
 *    that site or a form button ([shouldBlockNavigation]).
 * 3. **Pop-ups**: a new window is blocked unless the user tapped for it and it opens the same site,
 *    the site of the tapped link, or a sign-in page ([shouldBlockPopup]).
 * 4. **Overlays**: [PAGE_SCRIPT] removes invisible full-screen layers that catch taps to open
 *    ads, and standard ad containers.
 *
 * [PAGE_SCRIPT] also reports what each tap in the page landed on through the
 * [JS_INTERFACE] bridge, which is how rules 2 and 3 tell the user's navigation from an ad's.
 *
 * The domain list is `assets/adblock_hosts.txt`, built from the StevenBlack/hosts unified list (MIT,
 * https://github.com/StevenBlack/hosts; license in `assets/adblock_hosts_LICENSE.txt`). To
 * refresh it, download https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts and keep
 * the domain of every `0.0.0.0 <domain>` line, one per line.
 *
 * Pages the user opens directly (typed URLs, bookmarks) always load. Ads served from a site's own
 * domain, such as YouTube video ads, are not blocked.
 */
object AdBlocker {
    const val PREF_ENABLED = "adBlockEnabled"
    private const val ASSET = "adblock_hosts.txt"

    @Volatile private var domains: Set<String> = emptySet()
    @Volatile private var enabled = true
    private val blockedCount = AtomicInteger(0)

    /** Loads the list in the background; requests pass through until it is ready. */
    fun init(context: Context) {
        val appContext = context.applicationContext
        enabled =
                appContext.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
                        .getBoolean(PREF_ENABLED, true)
        installServiceWorkerFilter()
        loadTriggerFormats(appContext)
        if (domains.isNotEmpty()) return
        Thread(
                        {
                            try {
                                val loaded = HashSet<String>(EXPECTED_DOMAINS)
                                appContext.assets.open(ASSET).bufferedReader().useLines { lines ->
                                    lines.forEach { line ->
                                        if (line.isNotEmpty() && line[0] != '#') loaded.add(line)
                                    }
                                }
                                domains = loaded
                                DebugLog.d(TAG, "Loaded ${loaded.size} blocked domains")
                            } catch (e: Exception) {
                                DebugLog.e(TAG, "Could not load the ad block list", e)
                            }
                        },
                        "AdBlockerLoad"
                )
                .apply {
                    isDaemon = true
                    start()
                }
    }

    // Service workers fetch outside the page's WebViewClient, so ads they load need their own hook.
    private fun installServiceWorkerFilter() {
        try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) ||
                            !WebViewFeature.isFeatureSupported(
                                    WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST
                            )
            ) {
                return
            }
            ServiceWorkerControllerCompat.getInstance()
                    .setServiceWorkerClient(
                            object : ServiceWorkerClientCompat() {
                                override fun shouldInterceptRequest(
                                        request: WebResourceRequest
                                ): WebResourceResponse? = intercept(request)
                            }
                    )
        } catch (e: Exception) {
            DebugLog.e(TAG, "Could not filter service worker requests", e)
        }
    }

    fun isEnabled(): Boolean = enabled

    fun setEnabled(context: Context, value: Boolean) {
        enabled = value
        context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_ENABLED, value)
                .apply()
    }

    /** Requests, redirects and pop-ups blocked since the app started. */
    fun blockedCount(): Int = blockedCount.get()

    fun noteBlocked() {
        blockedCount.incrementAndGet()
    }

    /** Returns an empty response to block [request], or null to let it load. */
    fun intercept(request: WebResourceRequest?): WebResourceResponse? {
        if (!enabled || request == null || request.isForMainFrame) return null
        val scheme = request.url?.scheme
        if (scheme != "http" && scheme != "https") return null
        if (!isListedHost(request.url?.host)) return null
        blockedCount.incrementAndGet()
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(EMPTY))
    }

    /** True if [host] or any parent domain of it is on the list. */
    fun isListedHost(host: String?): Boolean {
        val list = domains
        if (list.isEmpty() || host.isNullOrEmpty()) return false
        var current = host.lowercase()
        // ads.tracker.example.com -> tracker.example.com -> example.com
        while (true) {
            if (current in list) return true
            val dot = current.indexOf('.')
            if (dot < 0 || dot == current.length - 1) return false
            current = current.substring(dot + 1)
            if (current.indexOf('.') < 0) return false // stop before bare TLDs such as "com"
        }
    }

    /** What the user's last tap landed on, used to tell their navigation from an ad's. */
    sealed class Tap {
        /** A link to [url]. */
        data class Link(val url: String) : Tap()
        /** A form button or field; forms may submit to another site (sign-in, checkout). */
        object Form : Tap()
        /** Anything else, or no recent tap. */
        object Other : Tap()
    }

    /**
     * Whether to stop a main-frame navigation from [currentUrl] to [targetUrl]. Server redirects in
     * a chain the user started, sign-in pages, same-site moves and pages left from local content
     * pass; a jump to another site passes only if the user tapped a link to it or a form button.
     */
    fun shouldBlockNavigation(
            currentUrl: String?,
            targetUrl: String,
            isServerRedirect: Boolean,
            lastTap: Tap
    ): Boolean {
        if (!enabled) return false
        val target = webHost(targetUrl) ?: return false
        if (isListedHost(target)) return true
        if (isSignInHost(target)) return false
        val current = webHost(currentUrl) ?: return false
        if (site(target) == site(current)) return false
        if (isServerRedirect) return false
        return when (lastTap) {
            is Tap.Link -> webHost(lastTap.url)?.let { site(it) } != site(target)
            Tap.Form -> false
            Tap.Other -> true
        }
    }

    /**
     * Whether to close a new window the page opened at [popupUrl] after a user tap. It stays open
     * for the same site, the tapped link's site, a form submission and sign-in pages.
     */
    fun shouldBlockPopup(openerUrl: String?, popupUrl: String, lastTap: Tap): Boolean {
        if (!enabled) return false
        val target = webHost(popupUrl) ?: return false
        if (isListedHost(target)) return true
        if (isSignInHost(target)) return false
        val opener = webHost(openerUrl) ?: return false
        if (site(target) == site(opener)) return false
        return when (lastTap) {
            is Tap.Link -> webHost(lastTap.url)?.let { site(it) } != site(target)
            Tap.Form -> false
            Tap.Other -> true
        }
    }

    private val SIGN_IN_HOSTS =
            listOf(
                    "accounts.google.com",
                    "accounts.youtube.com",
                    "appleid.apple.com",
                    "login.microsoftonline.com",
                    "login.live.com",
                    "facebook.com",
                    "github.com",
                    "discord.com",
                    "x.com",
                    "twitter.com",
                    "auth0.com",
                    "okta.com",
                    "paypal.com"
            )

    fun isSignInHost(host: String): Boolean =
            SIGN_IN_HOSTS.any { host == it || host.endsWith(".$it") }

    // Common second-level labels under country domains (example.co.uk is one site).
    private val SECOND_LEVEL = setOf("co", "com", "org", "net", "ac", "gov", "edu", "ne", "or")

    /** The site a host belongs to: its registrable domain, approximately ("a.b.example.com" -> "example.com"). */
    fun site(host: String): String {
        val labels = host.lowercase().trimEnd('.').split('.')
        if (labels.size <= 2) return labels.joinToString(".")
        val keep =
                if (labels.last().length == 2 && labels[labels.size - 2] in SECOND_LEVEL) 3 else 2
        return labels.takeLast(keep).joinToString(".")
    }

    private fun webHost(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        return try {
            val uri = URI(url)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") null else uri.host?.lowercase()
        } catch (_: Exception) {
            null
        }
    }

    /** For unit tests only. */
    internal fun setDomainsForTest(list: Set<String>) {
        domains = list
        enabled = true
    }

    /** Name of the page bridge: reportTap, isEnabled, isAdUrl, triggerSelectors. */
    const val JS_INTERFACE = "TapLinkAdBlock"

    // ---- Learned trigger formats -------------------------------------------------------------
    // When a tap sets off a pop-up or redirect that gets blocked, the element tapped is the
    // trigger. PAGE_SCRIPT removes it and reports a CSS selector for it (its "format"), stored
    // here with the sites it was seen on. A format applies on the sites it was seen on, and on
    // every site once it has been seen on GLOBAL_AFTER_SITES different sites.

    private const val PREF_TRIGGERS = "adBlockTriggerFormats"
    private const val GLOBAL_AFTER_SITES = 2
    private const val MAX_TRIGGER_FORMATS = 300
    private val triggerFormats = LinkedHashMap<String, MutableSet<String>>()

    private fun loadTriggerFormats(context: Context) {
        val json =
                context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
                        .getString(PREF_TRIGGERS, null)
                        ?: return
        try {
            val obj = org.json.JSONObject(json)
            synchronized(triggerFormats) {
                triggerFormats.clear()
                obj.keys().forEach { selector ->
                    val sites = obj.getJSONArray(selector)
                    triggerFormats[selector] =
                            (0 until sites.length()).map { sites.getString(it) }.toMutableSet()
                }
            }
        } catch (e: Exception) {
            DebugLog.e(TAG, "Could not read learned trigger formats", e)
        }
    }

    /** Records that [selector] on a page of [host] set off a blocked pop-up or redirect. */
    fun learnTriggerFormat(context: Context, host: String, selector: String) {
        if (selector.isBlank() || selector.length > 200) return
        val json =
                synchronized(triggerFormats) {
                    triggerFormats.getOrPut(selector) { mutableSetOf() }.add(site(host))
                    while (triggerFormats.size > MAX_TRIGGER_FORMATS) {
                        triggerFormats.remove(triggerFormats.keys.first())
                    }
                    org.json.JSONObject().apply {
                                triggerFormats.forEach { (sel, sites) ->
                                    put(sel, org.json.JSONArray(sites.toList()))
                                }
                            }
                            .toString()
                }
        context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_TRIGGERS, json)
                .apply()
        DebugLog.d(TAG, "Learned trigger format $selector on ${site(host)}")
    }

    /** Learned trigger formats that apply on [host]. */
    fun triggerFormatsFor(host: String): List<String> =
            synchronized(triggerFormats) { formatsFor(triggerFormats, host) }

    internal fun formatsFor(formats: Map<String, Set<String>>, host: String): List<String> {
        val here = site(host)
        return formats.filter { (_, sites) -> here in sites || sites.size >= GLOBAL_AFTER_SITES }
                .keys
                .toList()
    }

    /** For the page script: true if [url] is a web address on a listed ad domain. */
    fun isAdUrl(url: String?): Boolean = webHost(url)?.let { isListedHost(it) } ?: false

    /**
     * Runs in the top frame of every page, from document start where supported. It:
     * - reports each tap's target to [JS_INTERFACE] before the page reacts to it;
     * - while ad blocking is on, removes triggers as the page builds: links, frames, images and
     *   scripts on listed ad domains, learned trigger formats, standard ad containers, and
     *   invisible full-screen layers that catch the first tap to open an ad;
     * - defines `__tapLinkRemoveTrigger(blockedUrl)`, called when the last tap set off a blocked
     *   pop-up or redirect: if the tapped element is ad-like (a link to the blocked site, or a
     *   layer stacked over the page with little content) it removes it and returns its selector.
     * Safe to run more than once.
     */
    const val PAGE_SCRIPT =
            """
(function() {
  if (window.top !== window || window.__tapLinkAdGuard) return;
  window.__tapLinkAdGuard = true;
  var bridge = window.$JS_INTERFACE;
  if (!bridge) return;
  var lastTapEl = null;
  function reportTap(e) {
    var t = e.target;
    lastTapEl = t;
    if (!t || !t.closest) { bridge.reportTap('other', ''); return; }
    var a = t.closest('a[href]');
    if (a) bridge.reportTap('link', a.href);
    else if (t.closest('button, input, select, textarea, label, form, [role="button"]'))
      bridge.reportTap('form', '');
    else bridge.reportTap('other', '');
  }
  // Capture on window so this runs before the page's own handlers (some ads fire on pointerdown).
  window.addEventListener('pointerdown', reportTap, true);
  window.addEventListener('click', reportTap, true);
  if (!bridge.isEnabled()) return;

  var AD_SELECTORS = 'ins.adsbygoogle, [id^="div-gpt-ad"], iframe[id^="google_ads_iframe"]';
  var learned = [];
  try { learned = JSON.parse(bridge.triggerSelectors(location.hostname)) || []; } catch (e) {}
  function holdsMedia(el) { return el.matches('video, iframe') || el.querySelector('video, iframe') !== null; }
  function isClear(color) {
    if (!color || color === 'transparent') return true;
    var m = color.match(/rgba?\(([^)]+)\)/);
    if (!m) return false;
    var parts = m[1].split(',');
    return parts.length === 4 && parseFloat(parts[3]) < 0.1;
  }
  function isTapTrap(el, area) {
    var cs = getComputedStyle(el);
    if (cs.position !== 'fixed' && cs.position !== 'absolute') return false;
    if ((parseInt(cs.zIndex, 10) || 0) < 100) return false;
    var r = el.getBoundingClientRect();
    if (r.width * r.height < area * 0.5) return false;
    if (el.querySelector('video, canvas, input, textarea, select')) return false;
    if (parseFloat(cs.opacity) < 0.1) return true;
    var hasText = (el.innerText || '').trim().length > 0;
    var hasPicture = el.querySelector('img, svg, picture, iframe') !== null;
    return isClear(cs.backgroundColor) && !hasText && !hasPicture;
  }
  function adSource(el) {
    var u = el.href || el.src || el.data || '';
    return typeof u === 'string' && /^https?:/.test(u) && bridge.isAdUrl(u);
  }
  // Removes triggers inside root (an element added to the page, or the whole document).
  function removeTriggers(root) {
    if (!root.querySelectorAll) return;
    var found = [];
    if (root.matches && root.matches('a[href], iframe[src], img[src], script[src], embed[src], object[data]')) found.push(root);
    root.querySelectorAll('a[href], iframe[src], img[src], script[src], embed[src], object[data]').forEach(function(el) { found.push(el); });
    found.forEach(function(el) { if (el.isConnected && adSource(el)) el.remove(); });
    root.querySelectorAll(AD_SELECTORS).forEach(function(el) { el.remove(); });
    learned.forEach(function(sel) {
      try { root.querySelectorAll(sel).forEach(function(el) { if (!holdsMedia(el)) el.remove(); }); } catch (e) {}
    });
  }
  function removeTapTraps() {
    if (!document.body) return;
    var area = window.innerWidth * window.innerHeight;
    document.querySelectorAll('body > *, body > * > *, a[target="_blank"]').forEach(function(el) {
      if (el.tagName !== 'VIDEO' && isTapTrap(el, area)) el.remove();
    });
  }
  function selectorFor(el) {
    if (el.id && !/\d{3,}/.test(el.id)) return '#' + CSS.escape(el.id);
    var cls = Array.prototype.filter.call(el.classList, function(c) { return !/\d{3,}/.test(c); }).slice(0, 3);
    if (!cls.length) return '';
    var sel = el.tagName.toLowerCase() + cls.map(function(c) { return '.' + CSS.escape(c); }).join('');
    return document.querySelectorAll(sel).length <= 3 ? sel : '';
  }
  // The trigger is the tapped element only when it is ad-like: a link to the blocked ad's site,
  // or a layer stacked over the page (z-index >= 100, >= 10% of the screen) with little content.
  // Many ad scripts listen for a tap anywhere, so any other tapped element is not to blame and
  // stays (the pop-up or redirect is still blocked).
  function siteOf(host) { return String(host || '').split('.').slice(-2).join('.'); }
  function smallContent(n) { return (n.innerText || '').length < 200 && n.querySelectorAll('a').length <= 5 && !holdsMedia(n); }
  window.__tapLinkRemoveTrigger = function(blockedUrl) {
    var el = lastTapEl;
    if (!el || !el.isConnected || el === document.body || el === document.documentElement) return '';
    if (el.closest('video') || holdsMedia(el)) return '';
    var target = null;
    var adSite = '';
    try { adSite = siteOf(new URL(blockedUrl).hostname); } catch (e) {}
    var a = el.closest('a[href]');
    if (a && adSite) {
      try { if (siteOf(new URL(a.href).hostname) === adSite && smallContent(a)) target = a; } catch (e) {}
    }
    var area = window.innerWidth * window.innerHeight;
    for (var n = el; n && n !== document.body; n = n.parentElement) {
      var cs = getComputedStyle(n);
      if ((cs.position === 'fixed' || cs.position === 'absolute') && (parseInt(cs.zIndex, 10) || 0) >= 100) {
        var r = n.getBoundingClientRect();
        if (r.width * r.height >= area * 0.1 && smallContent(n)) target = n;
      }
    }
    if (!target) return '';
    var sel = selectorFor(target);
    target.remove();
    return sel;
  };

  var queued = [];
  var pending = null;
  function flush() {
    pending = null;
    var roots = queued; queued = [];
    roots.forEach(function(r) { if (r.isConnected) removeTriggers(r); });
    removeTapTraps();
  }
  // Added nodes, and elements given a new address after they were added (ad frames often get
  // their src set late, so the first scan sees no ad).
  new MutationObserver(function(records) {
    records.forEach(function(r) {
      if (r.type === 'attributes') queued.push(r.target);
      else r.addedNodes.forEach(function(n) { if (n.nodeType === 1) queued.push(n); });
    });
    if (!pending) pending = setTimeout(flush, 250);
  }).observe(document.documentElement, {
    childList: true, subtree: true, attributes: true, attributeFilter: ['src', 'href', 'data']
  });
  removeTriggers(document);
  removeTapTraps();
})();
"""

    private const val TAG = "AdBlocker"
    private const val EXPECTED_DOMAINS = 100_000
    private val EMPTY = ByteArray(0)
}
