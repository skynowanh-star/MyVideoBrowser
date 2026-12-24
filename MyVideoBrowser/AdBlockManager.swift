import Foundation
import WebKit

/// Lightweight native ad/popunder blocker built on
/// `WKContentRuleListStore`. Rules are compiled once, cached, and
/// added/removed from the web view's user content controller when the
/// user toggles the setting.
enum AdBlockLevel: String, CaseIterable {
    case off, light, medium, strict
    var label: String {
        switch self {
        case .off: return "Tắt"
        case .light: return "Nhẹ"
        case .medium: return "Vừa"
        case .strict: return "Mạnh"
        }
    }
    var rank: Int {
        switch self {
        case .off: return 0
        case .light: return 1
        case .medium: return 2
        case .strict: return 3
        }
    }
    var lowered: AdBlockLevel {
        switch self {
        case .strict: return .medium
        case .medium: return .light
        case .light, .off: return .off
        }
    }
}

@MainActor
final class AdBlockManager {

    static let shared = AdBlockManager()

    private let defaults = UserDefaults.standard
    private let enabledKey = "pref_adblock_enabled"
    private let whitelistKey = "pref_adblock_whitelist_hosts"
    private let levelKey = "pref_adblock_level"
    private let hostLevelsKey = "pref_adblock_host_levels"
    private let remoteURLKey = "pref_adblock_remote_url"
    private let remoteETagKey = "pref_adblock_remote_etag"
    private let remoteDomainsKey = "pref_adblock_remote_domains"
    /// Level the currently compiled rule list + scripts target.
    /// Rebuilt when navigation lands on a host with another level.
    private(set) var appliedLevel: AdBlockLevel = .medium
    private var didStartRemoteRefresh = false

    var globalLevel: AdBlockLevel {
        get {
            AdBlockLevel(rawValue: defaults.string(forKey: levelKey) ?? "")
                ?? .medium
        }
        set {
            defaults.set(newValue.rawValue, forKey: levelKey)
            appliedLevel = newValue
            rebuildScripts()
        }
    }
    var hostLevels: [String: String] {
        get { defaults.dictionary(forKey: hostLevelsKey) as? [String: String] ?? [:] }
        set { defaults.set(newValue, forKey: hostLevelsKey) }
    }
    func effectiveLevel(host: String?) -> AdBlockLevel {
        guard isEnabled else { return .off }
        guard let host = host?.lowercased(), !host.isEmpty else {
            return globalLevel
        }
        if isWhitelisted(host: host) { return .off }
        for (saved, raw) in hostLevels
        where host == saved || host.hasSuffix("." + saved) {
            return AdBlockLevel(rawValue: raw) ?? globalLevel
        }
        return globalLevel
    }
    func setHostLevel(_ level: AdBlockLevel?, host: String) {
        let h = host.lowercased()
        var map = hostLevels
        if let level {
            map[h] = level.rawValue
            if level == .off, !isWhitelisted(host: h) {
                whitelistedHosts.append(h)
            }
            if level != .off {
                whitelistedHosts.removeAll { h == $0 || h.hasSuffix("." + $0) }
            }
        } else {
            map.removeValue(forKey: h)
            whitelistedHosts.removeAll { h == $0 || h.hasSuffix("." + $0) }
        }
        hostLevels = map
        appliedLevel = effectiveLevel(host: h)
        rebuildScripts()
    }
    /// Called on navigation: if this host filters at another level
    /// than the compiled list, rebuild rules + scripts for it.
    func applyForHost(_ host: String?) {
        let level = effectiveLevel(host: host)
        guard level != appliedLevel else { return }
        appliedLevel = level
        rebuildScripts()
    }
    var remoteListURL: String {
        get { defaults.string(forKey: remoteURLKey) ?? "" }
        set { defaults.set(newValue, forKey: remoteURLKey) }
    }
    var remoteDomains: [String] {
        defaults.stringArray(forKey: remoteDomainsKey) ?? []
    }
    /// Optional remote blocklist (user-configured URL only; empty =
    /// bundled list). ETag revalidation + local cache; any failure
    /// keeps the cached/bundled domains.
    func refreshRemoteListIfNeeded() {
        guard !didStartRemoteRefresh else { return }
        didStartRemoteRefresh = true
        let raw = remoteListURL.trimmingCharacters(in: .whitespaces)
        guard let url = URL(string: raw), url.scheme == "https" else {
            return
        }
        var request = URLRequest(url: url)
        request.timeoutInterval = 15
        if let etag = defaults.string(forKey: remoteETagKey) {
            request.setValue(etag, forHTTPHeaderField: "If-None-Match")
        }
        URLSession.shared.dataTask(with: request) { [weak self] data, response, _ in
            guard let self,
                  let http = response as? HTTPURLResponse else { return }
            if http.statusCode == 304 { return }
            guard http.statusCode == 200, let data,
                  let text = String(data: data, encoding: .utf8)
            else { return }
            var domains: [String] = []
            for line in text.split(separator: "\n") {
                var item = line.trimmingCharacters(in: .whitespaces)
                if item.isEmpty || item.hasPrefix("#") ||
                    item.hasPrefix("!") { continue }
                for prefix in ["0.0.0.0 ", "127.0.0.1 ", "||"] {
                    if item.hasPrefix(prefix) {
                        item = String(item.dropFirst(prefix.count))
                    }
                }
                item = item.split(separator: "^").first.map(String.init) ?? item
                item = item.split(separator: " ").first.map(String.init) ?? item
                item = item.lowercased()
                if item.contains("."), !item.contains("/"),
                   item.allSatisfy({ $0.isLetter || $0.isNumber ||
                       $0 == "." || $0 == "-" }) {
                    domains.append(item)
                }
                if domains.count >= 5000 { break }
            }
            guard !domains.isEmpty else { return }
            let etag = http.value(forHTTPHeaderField: "ETag")
            Task { @MainActor in
                self.defaults.set(domains, forKey: self.remoteDomainsKey)
                if let etag {
                    self.defaults.set(etag, forKey: self.remoteETagKey)
                }
                self.rebuildScripts()
            }
        }.resume()
    }

    var whitelistedHosts: [String] {
        get { defaults.stringArray(forKey: whitelistKey) ?? [] }
        set { defaults.set(newValue, forKey: whitelistKey) }
    }
    func isWhitelisted(host: String?) -> Bool {
        guard let host = host?.lowercased() else { return false }
        return whitelistedHosts.contains { host == $0 || host.hasSuffix("." + $0) }
    }
    @discardableResult
    func toggleWhitelist(host: String) -> Bool {
        let h = host.lowercased()
        if isWhitelisted(host: h) {
            whitelistedHosts.removeAll { h == $0 || h.hasSuffix("." + $0) }
            rebuildScripts(); return false
        }
        whitelistedHosts.append(h); rebuildScripts(); return true
    }
    private func rebuildScripts() {
        for controller in liveControllers { installUserScripts(on: controller) }
        // unless-domain is baked into the compiled list: a per-page
        // QC toggle must recompile, not reuse the stale list.
        if let compiledRuleList {
            for controller in liveControllers { controller.remove(compiledRuleList) }
        }
        compiledRuleList = nil
        compileRuleList()
    }

    var isEnabled: Bool {
        get {
            // Default ON when the user has never touched the switch.
            if defaults.object(forKey: enabledKey) == nil { return true }
            return defaults.bool(forKey: enabledKey)
        }
        set { defaults.set(newValue, forKey: enabledKey) }
    }

    private var compiledRuleList: WKContentRuleList?
    private var isCompiling = false

    private final class WeakController {
        weak var value: WKUserContentController?
        init(_ value: WKUserContentController) { self.value = value }
    }
    private var controllers: [ObjectIdentifier: WeakController] = [:]
    private var scriptedControllers: Set<ObjectIdentifier> = []

    private var liveControllers: [WKUserContentController] {
        controllers = controllers.filter { $0.value.value != nil }
        return controllers.values.compactMap(\.value)
    }

    private init() {}

    /// Remembers the controller and applies the current state.
    /// Compilation is async; if the user toggles while compiling, the
    /// completion re-checks `isEnabled` before adding the list.
    func apply(to controller: WKUserContentController) {
        controllers[ObjectIdentifier(controller)] = WeakController(controller)
        if !scriptedControllers.contains(ObjectIdentifier(controller)) {
            installUserScripts(on: controller)
        }
        if let compiledRuleList {
            syncRuleList(compiledRuleList, on: controller)
            return
        }
        refreshRemoteListIfNeeded()
        compileRuleList()
    }

    private func compileRuleList() {
        guard !isCompiling else { return }
        isCompiling = true
        let whitelistID = whitelistedHosts.sorted()
            .joined(separator: ",").utf8.reduce(5381) {
                ($0 &* 33) &+ Int($1)
            }
        WKContentRuleListStore.default().compileContentRuleList(
            forIdentifier: "CoreAdBlockRulesV120_\(appliedLevel.rawValue)_\(whitelistID)_\(remoteDomains.count)",
            encodedContentRuleList: encodedRules()
        ) { [weak self] ruleList, error in
            Task { @MainActor in
                guard let self else { return }
                self.isCompiling = false
                if let error {
                    NSLog(
                        "KinoX: adblock rule compile failed: %@",
                        error.localizedDescription
                    )
                    return
                }
                guard let ruleList else { return }
                self.compiledRuleList = ruleList
                for controller in self.liveControllers {
                    self.syncRuleList(ruleList, on: controller)
                }
            }
        }
    }

    /// Saves the toggle and adds/removes the rule list immediately.
    /// Returns true when a page reload is worthwhile (state changed).
    @discardableResult
    func setEnabled(_ enabled: Bool) -> Bool {
        let changed = enabled != isEnabled
        isEnabled = enabled
        for controller in liveControllers {
            // Rebuild scripts so the anti-clickjacking layer follows
            // the toggle after the caller's reload. The message
            // handler survives removeAllUserScripts().
            installUserScripts(on: controller)
            if let compiledRuleList {
                syncRuleList(compiledRuleList, on: controller)
            } else {
                apply(to: controller)
            }
        }
        return changed
    }

    private func syncRuleList(
        _ ruleList: WKContentRuleList,
        on controller: WKUserContentController
    ) {
        // remove() first so re-applying never stacks duplicates.
        controller.remove(ruleList)
        if isEnabled, appliedLevel != .off {
            controller.add(ruleList)
        }
    }

    private func installUserScripts(on controller: WKUserContentController) {
        scriptedControllers.insert(ObjectIdentifier(controller))
        controller.removeAllUserScripts()
        controller.addUserScript(WKUserScript(
            source: VideoBridgeScript.source,
            injectionTime: .atDocumentStart,
            forMainFrameOnly: false
        ))
        controller.addUserScript(WKUserScript(
            source: VideoBridgeScript.frameKickerSource,
            injectionTime: .atDocumentEnd,
            forMainFrameOnly: false
        ))
        controller.addUserScript(WKUserScript(
            source: VideoBridgeScript.stickyPlayerSource,
            injectionTime: .atDocumentEnd,
            forMainFrameOnly: true
        ))
        guard isEnabled, appliedLevel != .off else { return }
        controller.addUserScript(WKUserScript(
            source: antiClickjackingStartScript,
            injectionTime: .atDocumentStart,
            forMainFrameOnly: false
        ))
        controller.addUserScript(WKUserScript(
            source: antiClickjackingEndScript,
            injectionTime: .atDocumentEnd,
            forMainFrameOnly: false
        ))
    }

    /// True when a main-frame navigation target looks like an ad /
    /// redirect intermediary rather than a page the user asked for.
    static func isBlockedRedirect(_ url: URL) -> Bool {
        let haystack = (url.host ?? "") + url.path
        let lowered = haystack.lowercased()
        return Self.blockedKeywords.contains { lowered.contains($0) }
    }

    private static let blockedKeywords = [
        "popads", "popcash", "adsterra", "propellerads", "exoclick",
        "clickadu", "hilltopads", "juicyads", "mgid", "tsyndicate",
        "acscdn", "onclkds", "monetag", "trafficjunky", "doubleclick",
        "googlesyndication", "adserver", "vast", "banner", "popunder",
        "clickunder", "redirect-ad", "ad-redirect"
    ]

    // MARK: - Anti-clickjacking user scripts

    private var cleanDomainGuard: String {
        let list = (whitelistedHosts + ["youtube.com", "google.com",
            "facebook.com", "x.com", "github.com"])
            .map { "'\($0)'" }.joined(separator: ",")
        return """
        var host = (location.hostname || '').toLowerCase();
        var cleanHosts = [\(list)];
        if (cleanHosts.some(function (d) {
            return host === d || host.endsWith('.' + d);
        })) { return; }
        """
    }

    private var antiClickjackingStartScript: String {
        "(function(){'use strict';if(window.__kinoxAntiClickStart)return;" +
        "window.__kinoxAntiClickStart=true;var kinoxAdLevel=\(appliedLevel.rank);" +
        cleanDomainGuard + #"""
        try {
            var originalOpen = window.open;
            var adOpen = /(popads|popcash|adsterra|propellerads|exoclick|clickadu|hilltopads|juicyads|mgid|tsyndicate|acscdn|onclkds|monetag|doubleclick|googlesyndication|adserver|vast|popunder)/i;
            var authOpen = /(google|facebook|apple|github|discord|telegram)/i;
            window.open = function (url) {
                try {
                    var u = new URL(url || '', location.href);
                    if (adOpen.test(u.href)) { return null; }
                    if (u.hostname === location.hostname || authOpen.test(u.hostname)) {
                        return originalOpen.apply(window, arguments);
                    }
                    return originalOpen.apply(window, arguments);
                } catch (e) { return originalOpen.apply(window, arguments); }
            };
        } catch (e) {}
        if (kinoxAdLevel < 2) { return; }
        var lastTrustedTarget = null;
        var lastTrustedAt = 0;
        document.addEventListener('pointerdown', function (event) {
            if (event.isTrusted) {
                lastTrustedTarget = event.target;
                lastTrustedAt = Date.now();
            }
        }, true);
        try {
            var originalAnchorClick = HTMLAnchorElement.prototype.click;
            HTMLAnchorElement.prototype.click = function () {
                try {
                    var targetHost = (this.hostname || '').toLowerCase();
                    if (targetHost && targetHost !== location.hostname) {
                        var direct = Date.now() - lastTrustedAt < 1000 &&
                            lastTrustedTarget &&
                            (lastTrustedTarget === this ||
                             this.contains(lastTrustedTarget));
                        if (!direct) { return; }
                    }
                } catch (e) {}
                return originalAnchorClick.apply(this, arguments);
            };
        } catch (e) {}

        var protectedNamePattern = /(player|jw-|vjs-|plyr|art-|dplayer|control|video)/i;
        var protectedSelector = '[class*="player"],[id*="player"],[class*="jw-"],[id*="jw-"],[class*="vjs-"],[id*="vjs-"],[class*="plyr"],[id*="plyr"],[class*="art-"],[id*="art-"],[class*="dplayer"],[id*="dplayer"],[class*="control"],[id*="control"],[class*="video"],[id*="video"]';
        function elementName(el) {
            return ((el && el.id) || '') + ' ' +
                (el && typeof el.className === 'string' ? el.className : '');
        }
        function overlapsMedia(el) {
            if (!el || !el.getBoundingClientRect) { return false; }
            var r = el.getBoundingClientRect();
            if (r.width <= 0 || r.height <= 0) { return false; }
            var media = document.querySelectorAll('video,iframe');
            for (var i = 0; i < media.length; i++) {
                if (media[i] === el) { continue; }
                var m = media[i].getBoundingClientRect();
                if (m.width > 0 && m.height > 0 &&
                    r.left < m.right && r.right > m.left &&
                    r.top < m.bottom && r.bottom > m.top) {
                    return true;
                }
            }
            return false;
        }
        function isProtectedMediaElement(el) {
            if (!el || el === document.body ||
                el === document.documentElement) { return true; }
            if (el.tagName === 'VIDEO' || el.tagName === 'IFRAME') {
                return true;
            }
            if (protectedNamePattern.test(elementName(el))) { return true; }
            if (el.closest && el.closest('video,iframe,' + protectedSelector)) {
                return true;
            }
            if (el.querySelector &&
                el.querySelector('video,iframe,' + protectedSelector)) {
                return true;
            }
            return overlapsMedia(el);
        }
        function isTransparentOverlay(el) {
            if (!el || el === document.body ||
                el === document.documentElement ||
                isProtectedMediaElement(el)) { return false; }
            var style = getComputedStyle(el);
            var rect = el.getBoundingClientRect();
            var large = rect.width >= window.innerWidth * 0.7 &&
                rect.height >= window.innerHeight * 0.5 &&
                !el.querySelector('video,input,textarea,select,form') &&
                !(el.textContent || '').trim() &&
                !el.querySelector('video,input,textarea,select,form');
            if (!large) { return false; }
            var opacity = parseFloat(style.opacity || '1');
            var bg = style.backgroundColor || '';
            var transparent = opacity === 0 ||
                bg === 'transparent' || bg === 'rgba(0, 0, 0, 0)';
            var positioned = style.position === 'fixed' ||
                style.position === 'absolute';
            return positioned && transparent;
        }
        document.addEventListener('click', function (event) {
            var target = event.target;
            if (!target || !target.closest ||
                isProtectedMediaElement(target)) { return; }
            var anchor = target.closest('a');
            if (anchor && isProtectedMediaElement(anchor)) { return; }
            var node = target;
            var trap = null;
            for (var i = 0; i < 5 && node; i++) {
                if (isTransparentOverlay(node)) { trap = node; break; }
                node = node.parentElement;
            }
            var externalBlank = false;
            if (anchor && anchor.hostname &&
                anchor.hostname !== location.hostname &&
                (anchor.target === '_blank' || trap)) {
                var rect = anchor.getBoundingClientRect();
                var text = (anchor.textContent || '').trim();
                var overVideo = !!anchor.querySelector('video') ||
                    isTransparentOverlay(anchor);
                externalBlank = !!trap || overVideo ||
                    (text.length === 0 &&
                     rect.width >= window.innerWidth * 0.5);
            }
            if (trap || externalBlank) {
                event.preventDefault();
                event.stopImmediatePropagation();
                event.stopPropagation();
                var removeNode = trap || anchor;
                if (removeNode && removeNode.remove) { removeNode.remove(); }
            }
        }, true);
        })();
        """#
    }

    private var antiClickjackingEndScript: String {
        "(function(){'use strict';if(window.__kinoxAntiClickEnd)return;" +
        "window.__kinoxAntiClickEnd=true;var kinoxAdLevel=\(appliedLevel.rank);" +
        cleanDomainGuard + #"""
        if (kinoxAdLevel < 2) { return; }
        var adClassPattern = /(sticky-ad|catfish|balloon|overlay-ad|banner-ad|ad-box|quangcao|qc-)/i;
        var adHostPattern = /(popads|popcash|adsterra|propellerads|exoclick|clickadu|hilltopads|juicyads|mgid|tsyndicate|acscdn|onclkds|monetag|doubleclick|googlesyndication|adserver|vast)/i;

        var protectedNamePattern = /(player|jw-|vjs-|plyr|art-|dplayer|control|video)/i;
        var protectedSelector = '[class*="player"],[id*="player"],[class*="jw-"],[id*="jw-"],[class*="vjs-"],[id*="vjs-"],[class*="plyr"],[id*="plyr"],[class*="art-"],[id*="art-"],[class*="dplayer"],[id*="dplayer"],[class*="control"],[id*="control"],[class*="video"],[id*="video"]';
        function elementName(el) {
            return ((el && el.id) || '') + ' ' +
                (el && typeof el.className === 'string' ? el.className : '');
        }
        function overlapsMedia(el) {
            if (!el || !el.getBoundingClientRect) { return false; }
            var r = el.getBoundingClientRect();
            if (r.width <= 0 || r.height <= 0) { return false; }
            var media = document.querySelectorAll('video,iframe');
            for (var i = 0; i < media.length; i++) {
                if (media[i] === el) { continue; }
                var m = media[i].getBoundingClientRect();
                if (m.width > 0 && m.height > 0 &&
                    r.left < m.right && r.right > m.left &&
                    r.top < m.bottom && r.bottom > m.top) {
                    return true;
                }
            }
            return false;
        }
        function isProtectedMediaElement(el) {
            if (!el || el === document.body ||
                el === document.documentElement) { return true; }
            if (el.tagName === 'VIDEO' || el.tagName === 'IFRAME') {
                return true;
            }
            if (protectedNamePattern.test(elementName(el))) { return true; }
            if (el.closest && el.closest('video,iframe,' + protectedSelector)) {
                return true;
            }
            if (el.querySelector &&
                el.querySelector('video,iframe,' + protectedSelector)) {
                return true;
            }
            return overlapsMedia(el);
        }
        function containsMainVideo(el) {
            var videos = el.querySelectorAll ? el.querySelectorAll('video') : [];
            for (var i = 0; i < videos.length; i++) {
                var rect = videos[i].getBoundingClientRect();
                var duration = isFinite(videos[i].duration) ?
                    videos[i].duration : 0;
                if (rect.width >= 220 && rect.height >= 130 &&
                    (duration === 0 || duration >= 30)) {
                    return true;
                }
            }
            return false;
        }
        function hasExternalLink(el) {
            var nodes = Array.from(el.querySelectorAll('a[href],iframe[src]'));
            if (el.tagName === 'A' || el.tagName === 'IFRAME') { nodes.push(el); }
            return nodes.some(function (a) {
                var h = a.hostname || '';
                return h && h !== location.hostname && adHostPattern.test(h + (a.href || a.src || ''));
            });
        }
        function isLegit(el) {
            if (el.querySelector('form,input,textarea,select')) { return true; }
            var node = el;
            for (var i = 0; i < 6 && node; i++) {
                if (node.getAttribute && (node.getAttribute('role') === 'dialog' ||
                    node.getAttribute('aria-modal') === 'true')) { return true; }
                node = node.parentElement;
            }
            var links = el.querySelectorAll('a[href]');
            for (var j = 0; j < links.length; j++) {
                if (!links[j].hostname || links[j].hostname === location.hostname) { return true; }
            }
            return false;
        }
        function hasBannerMedia(el) {
            if (el.querySelector('img[src*=".gif"],img[src*=".GIF"]')) {
                return true;
            }
            var videos = el.querySelectorAll('video');
            for (var i = 0; i < videos.length; i++) {
                if (videos[i].autoplay && videos[i].muted && videos[i].loop) {
                    return true;
                }
            }
            return el.tagName === 'VIDEO' && el.autoplay && el.muted && el.loop;
        }

        // Self-hosted banner guards (viet69-style pages): never hide
        // the film player, server pickers, site header/nav, or a
        // login modal, even if they contain wide linked images.
        function isServerControl(el) {
            var text = (el.textContent || '').trim();
            if (/server\s*#?\s*\d/i.test(text) && text.length <= 40) {
                return true;
            }
            if (/(^|[-_\s])server([-_\s]|$)/i.test(elementName(el))) {
                return true;
            }
            var nodes = el.querySelectorAll('a,button,li,span,div');
            for (var i = 0; i < nodes.length && i < 40; i++) {
                var t = (nodes[i].textContent || '').trim();
                if (/^server\s*#?\s*\d/i.test(t) && t.length <= 40) {
                    return true;
                }
            }
            return false;
        }
        function isSiteChrome(el) {
            if (el.tagName === 'HEADER' || el.tagName === 'NAV') {
                return true;
            }
            var role = el.getAttribute && el.getAttribute('role');
            if (role === 'navigation' || role === 'banner' ||
                role === 'dialog' || role === 'alertdialog') {
                return true;
            }
            if (el.querySelector(
                'header,nav,form,input,textarea,select,' +
                '[role="navigation"],[role="dialog"]')) {
                return true;
            }
            return false;
        }
        function isBannerImage(img) {
            var r = img.getBoundingClientRect();
            if (r.width <= 0 || r.height <= 0) { return false; }
            var wide = r.width >= window.innerWidth * 0.6;
            var bannerAspect = r.width >= window.innerWidth * 0.4 &&
                r.width / r.height >= 2.5;
            var gif = /\.gif($|\?)/i.test(img.src || '');
            return (wide || bannerAspect) && r.height <= 320 &&
                (wide || gif || bannerAspect);
        }
        function externalBannerLinks(el) {
            var links = el.querySelectorAll('a[href]');
            var out = [];
            for (var i = 0; i < links.length; i++) {
                var a = links[i];
                if (!a.hostname || a.hostname === location.hostname) {
                    continue;
                }
                var img = a.querySelector('img');
                if (img && isBannerImage(img)) { out.push(a); }
            }
            if (el.tagName === 'A' && el.hostname &&
                el.hostname !== location.hostname) {
                var own = el.querySelector('img');
                if (own && isBannerImage(own)) { out.push(el); }
            }
            return out;
        }
        function isSelfHostedBanner(el) {
            if (isServerControl(el) || isSiteChrome(el)) { return false; }
            if (el.querySelector('video,iframe')) { return false; }
            var banners = externalBannerLinks(el);
            if (!banners.length) { return false; }
            var style = getComputedStyle(el);
            var rect = el.getBoundingClientRect();
            var fixed = style.position === 'fixed' ||
                style.position === 'sticky';
            var z = parseInt(style.zIndex || '0', 10);
            // Floating wide banner pinned over the page.
            if (fixed && z >= (kinoxAdLevel >= 3 ? 10 : 99) &&
                rect.width >= window.innerWidth * 0.6) {
                return true;
            }
            // Static stack of >=2 external banner images (GIF/ads
            // rows above/below the player on heavy-ad pages).
            var blank = banners.filter(function (a) {
                return a.target === '_blank';
            }).length;
            if (kinoxAdLevel >= 2 && banners.length >= 2 && blank >= 2) { return true; }
            return false;
        }

        function shouldRemove(el) {
            if (!el || el === document.body ||
                el === document.documentElement) { return false; }
            if (isProtectedMediaElement(el) ||
                containsMainVideo(el)) { return false; }
            if (isSelfHostedBanner(el)) { return true; }
            if (isLegit(el)) { return false; }
            var style = getComputedStyle(el);
            var rect = el.getBoundingClientRect();
            var name = ((el.id || '') + ' ' +
                (typeof el.className === 'string' ? el.className : ''));
            var adNamed = adClassPattern.test(name);
            var fixed = style.position === 'fixed' ||
                style.position === 'sticky';
            var z = parseInt(style.zIndex || '0', 10);
            if (fixed && z >= 99 &&
                (hasExternalLink(el) || (adNamed && hasBannerMedia(el)))) {
                return true;
            }
            var emptyTransparent = (el.tagName === 'DIV' ||
                el.tagName === 'A') &&
                style.position === 'fixed' &&
                rect.width >= window.innerWidth * 0.7 &&
                rect.height >= window.innerHeight * 0.5 &&
                (parseFloat(style.opacity || '1') === 0 ||
                 style.backgroundColor === 'transparent' ||
                 style.backgroundColor === 'rgba(0, 0, 0, 0)') &&
                !(el.textContent || '').trim();
            return emptyTransparent;
        }
        var lastCleanupAt = 0;
        var lastScrollAt = 0;
        var scrollRetry = null;
        window.addEventListener('scroll', function () {
            lastScrollAt = Date.now();
        }, { passive: true, capture: true });
        function cleanup() {
            // Đang cuộn: hoãn DOM sweep nặng, chạy lại sau khi dừng.
            if (Date.now() - lastScrollAt < 300) {
                if (!scrollRetry) scrollRetry = setTimeout(function () {
                    scrollRetry = null; cleanup();
                }, 350);
                return;
            }
            var now = Date.now();
            var playing = document.querySelector('video:not([paused])');
            // While film is playing, scan at most once a second;
            // banners injected mid-play still get caught, without
            // hammering layout on heavy pages.
            if (playing && !playing.paused &&
                now - lastCleanupAt < 1000) { return; }
            lastCleanupAt = now;
            var nodes = document.querySelectorAll(
                'div,a,section,aside,center,footer,video,iframe');
            // Deepest first so a banner inside a player shell is
            // removed without taking the shell (and main video) out.
            Array.from(nodes).reverse().forEach(function (el) {
                try {
                    if (shouldRemove(el)) {
                        el.style.setProperty('display', 'none', 'important');
                        el.style.setProperty('pointer-events', 'none', 'important');
                        el.remove();
                    }
                } catch (e) {}
            });
        }
        cleanup();
        var timer = null;
        try {
            var observer = new MutationObserver(function () {
                clearTimeout(timer);
                timer = setTimeout(cleanup, 400);
            });
            observer.observe(document.documentElement || document,
                { childList: true, subtree: true });
        } catch (e) {}
        })();
        """#
    }

    // MARK: - Rules

    private static let lightDomains = [
        "doubleclick.net", "googlesyndication.com",
        "googleadservices.com", "adservice.google",
        "histats.com", "whos.amung.us", "clarity.ms",
        "googletagmanager.com", "google-analytics.com",
        "mc.yandex.ru", "hotjar.com"
    ]
    private static let mediumDomains = [
        "popads.net", "popcash.net", "exoclick.com", "juicyads.com",
        "propellerads.com", "adsterra.com", "clickadu.com",
        "hilltopads.net", "tsyndicate.com", "acscdn.com",
        "onclkds.com", "monetag.com", "trafficjunky.net"
    ]
    private static let strictDomains = [
        "mgid.com", "taboola.com", "outbrain.com"
    ]
    private static let blockedDomains = [
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google",
        "popads.net",
        "popcash.net",
        "exoclick.com",
        "juicyads.com",
        "propellerads.com",
        "mgid.com",
        "taboola.com",
        "outbrain.com",
        "adsterra.com",
        "clickadu.com",
        "hilltopads.net",
        "tsyndicate.com",
        "acscdn.com",
        "onclkds.com",
        "monetag.com",
        "trafficjunky.net",
        "histats.com",
        "whos.amung.us",
        "clarity.ms",
        "googletagmanager.com",
        "google-analytics.com",
        "mc.yandex.ru",
        "hotjar.com"
    ]


    private func encodedRules() -> String {
        var domains = Self.lightDomains
        if appliedLevel.rank >= 2 { domains += Self.mediumDomains }
        if appliedLevel.rank >= 3 { domains += Self.strictDomains }
        domains += remoteDomains
        var rules: [[String: Any]] = []
        func addRule(_ filter: String) {
            var trigger: [String: Any] = ["url-filter": filter]
            if !whitelistedHosts.isEmpty {
                trigger["unless-domain"] = whitelistedHosts.map { "*\($0)" }
            }
            rules.append(["trigger": trigger, "action": ["type": "block"]])
        }
        for domain in domains {
            let escaped = domain.replacingOccurrences(of: ".", with: "\\.")
            addRule(".*\\.\(escaped).*|.*//\(escaped).*")
        }
        if appliedLevel.rank >= 2 {
            for keyword in Self.blockedKeywords {
                addRule(".*\(keyword).*")
            }
        }
        // Never block film streams, whatever keyword a CDN path
        // happens to contain.
        rules.append([
            "trigger": ["url-filter": "\\.(m3u8|mp4|ts|m4s)(\\?|$)"],
            "action": ["type": "ignore-previous-rules"]
        ])
        guard let data = try? JSONSerialization.data(withJSONObject: rules),
              let json = String(data: data, encoding: .utf8) else {
            return "[]"
        }
        return json
    }
}
