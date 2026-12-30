import Foundation

/// JavaScript injected into every frame at document start (`forMainFrameOnly: false`),
/// so it also runs inside cross-origin player iframes.
///
/// Responsibilities:
/// - Spoof page visibility so sites do not auto-pause in background.
/// - Force inline playback and report `<video>` state to Swift via `videoBridge`.
///   Every message therefore carries the `WKFrameInfo` of the frame that owns
///   the video; Swift stores it and sends control commands back into that
///   exact frame instead of the main frame.
/// - Sniff clean stream URLs (`.m3u8` / `.mp4`) by hooking
///   `XMLHttpRequest.prototype.open` and `window.fetch`, plus
///   `video.currentSrc` when it is not a `blob:` URL, and report them with
///   `document.referrer` + `navigator.userAgent` so Swift can hand the stream
///   to a native AVPlayer with proper HTTP headers.
/// - Expose `window.__playerControl` (togglePlay/seekBy/seekTo/setRate/pause,
///   in-frame theater, and main-frame iframe theater for the blob fallback).
enum VideoBridgeScript {

    static let source: String = #"""
    (function () {
        'use strict';
        if (window.__videoBridgeInstalled) { return; }
        window.__videoBridgeInstalled = true;

        // --- Visibility spoofing: keep the page "visible" so sites such as
        // YouTube do not auto-pause when the app is backgrounded. ---
        try {
            Object.defineProperty(document, 'hidden', {
                configurable: true,
                get: function () { return false; }
            });
        } catch (e) {}
        try {
            Object.defineProperty(document, 'visibilityState', {
                configurable: true,
                get: function () { return 'visible'; }
            });
        } catch (e) {}
        try {
            Object.defineProperty(document, 'webkitHidden', {
                configurable: true,
                get: function () { return false; }
            });
        } catch (e) {}
        document.addEventListener('visibilitychange', function (event) {
            event.stopImmediatePropagation();
            event.stopPropagation();
        }, true);

        var activeVideo = null;
        var theaterEnabled = false;
        var iframeTheaterEnabled = false;
        var savedIframeState = null;
        var lastTimeUpdateSentAt = 0;
        var lastStreamURL = '';
        // Priority: 1 = video.currentSrc, 2 = XHR/fetch, 3 = performance.
        // Lower number wins; a worse source never overwrites a better link.
        var lastStreamPriority = 999;
        var reportedStreamURLs = {};
        var lastPlayedVideo = null;
        var lastPointerVideo = null;
        var lastPointerAt = 0;
        window.__kinoxLastPlayedVideo = null;

        var adURLPattern = /(banner|ads|advert|promo|sponsor|popup|doubleclick|exoclick|gif|preview|short_ad|vast|vpaid)/i;
        var adWordPattern = /(^|[^a-z0-9])(bet|88|club)([^a-z0-9]|$)/i;
        function hasAdURLKeyword(url) {
            return !!url && (adURLPattern.test(url) || adWordPattern.test(url));
        }
        function videoSource(video) {
            return video ? (video.currentSrc || video.src || '') : '';
        }
        function visibleRatio(video) {
            if (!video || !video.getBoundingClientRect) { return 0; }
            var rect = video.getBoundingClientRect();
            if (rect.width <= 0 || rect.height <= 0) { return 0; }
            var visibleHeight = Math.min(rect.bottom, window.innerHeight) -
                Math.max(rect.top, 0);
            var visibleWidth = Math.min(rect.right, window.innerWidth) -
                Math.max(rect.left, 0);
            if (visibleHeight <= 0 || visibleWidth <= 0) { return 0; }
            return Math.max(0, Math.min(1,
                (visibleWidth * visibleHeight) / (rect.width * rect.height)));
        }
        function isLargeAudible(video, rect) {
            return rect.width >= 220 && rect.height >= 130 &&
                !video.muted && (video.volume || 0) > 0;
        }
        function isAdBannerVideo(video) {
            if (!video || video.tagName !== 'VIDEO') { return true; }
            var src = videoSource(video);
            if (hasAdURLKeyword(src)) { return true; }
            if (video.loop && video.muted) { return true; }
            var rect = video.getBoundingClientRect ?
                video.getBoundingClientRect() : { width: 0, height: 0 };
            if (rect.width > 0 && rect.height > 0 &&
                (rect.width < 220 || rect.height < 130 ||
                 rect.width / rect.height > 3.2)) {
                return true;
            }
            var duration = isFinite(video.duration) ? video.duration : 0;
            if (duration > 0 && duration < 30) {
                var videos = document.querySelectorAll('video');
                var userPlayed = video === lastPlayedVideo ||
                    video.__kinoxUserPlayed === true;
                var soleLargeAudible = videos.length === 1 &&
                    isLargeAudible(video, rect);
                if (!(userPlayed && soleLargeAudible)) { return true; }
            }
            return false;
        }
        window.__kinoxIsAdBannerVideo = isAdBannerVideo;
        function scoreVideo(video) {
            if (isAdBannerVideo(video)) { return -10000; }
            var ratio = visibleRatio(video);
            var score = 0;
            if (!video.paused && video.currentTime > 0 && ratio > 0.3) {
                score += 200;
            }
            if (video === lastPlayedVideo && ratio > 0.2) { score += 150; }
            // Paused is NOT invalid: a paused film the user already
            // started (or that is ready / last played) stays top pick.
            if ((video.currentTime || 0) > 0 || video.readyState >= 2 ||
                video === lastPlayedVideo ||
                video === window.__kinoxLastPlayedVideo) { score += 180; }
            if (ratio >= 0.5) { score += 100; }
            if (/\.m3u8(\?|#|$)/i.test(videoSource(video))) { score += 60; }
            var duration = isFinite(video.duration) ? video.duration : 0;
            if (duration >= 120) { score += 40; }
            else if (duration >= 30) { score += 20; }
            if (ratio <= 0.05) { score -= 200; }
            return score;
        }
        function validVideos() {
            return Array.from(document.querySelectorAll('video'))
                .filter(function (video) { return !isAdBannerVideo(video); });
        }
        function candidateInfos() {
            return validVideos().map(function (video, index) {
                var src = videoSource(video);
                return {
                    url: src ? absoluteURL(src) : '',
                    title: video.getAttribute('aria-label') ||
                        video.getAttribute('title') || document.title ||
                        ('Video ' + (index + 1)),
                    duration: isFinite(video.duration) ? video.duration : 0,
                    currentTime: isFinite(video.currentTime) ?
                        video.currentTime : 0,
                    paused: !!video.paused,
                    isHLS: /\.m3u8(\?|#|$)/i.test(src),
                    isLastPlayed: video === lastPlayedVideo,
                    visibleRatio: visibleRatio(video),
                    score: scoreVideo(video)
                };
            }).filter(function (item) { return !!item.url; })
              .sort(function (a, b) { return b.score - a.score; })
              .slice(0, 12);
        }
        function bestVideo() {
            var videos = validVideos();
            if (!videos.length) { return null; }
            videos.sort(function (a, b) {
                var diff = scoreVideo(b) - scoreVideo(a);
                if (diff !== 0) { return diff; }
                if (a === lastPlayedVideo) { return -1; }
                if (b === lastPlayedVideo) { return 1; }
                return (b.currentTime || 0) - (a.currentTime || 0);
            });
            return videos[0];
        }
        window.__kinoxVideoCandidates = candidateInfos;
        window.__kinoxBestVideoInfo = function () {
            var video = bestVideo();
            if (!video) { return null; }
            var infos = candidateInfos();
            return infos.length ? infos[0] : null;
        };
        document.addEventListener('pointerdown', function (event) {
            var target = event.target;
            var video = target && target.closest ?
                target.closest('video') : null;
            if (video) {
                lastPointerVideo = video;
                lastPointerAt = Date.now();
            }
        }, true);

        function isCleanStreamURL(url) {
            if (!url || typeof url !== 'string') { return false; }
            if (url.indexOf('blob:') === 0) { return false; }
            if (!/\.(m3u8|mp4)(\?|#|$)/i.test(url)) { return false; }
            if (hasAdURLKeyword(url)) { return false; }
            return !/(googlesyndication|google-analytics|googletagmanager|adservice|taboola|outbrain|prebid|\/ads?\/|analytics|favicon)/i.test(url);
        }

        function absoluteURL(url) {
            try {
                return new URL(url, window.location.href).href;
            } catch (e) {
                return url;
            }
        }

        function post(payload) {
            try {
                window.webkit.messageHandlers.videoBridge.postMessage(payload);
            } catch (e) {}
        }

        function basePayload(eventName, video, extra) {
            var payload = {
                event: eventName,
                currentTime: video && isFinite(video.currentTime) ? video.currentTime : 0,
                duration: video && isFinite(video.duration) ? video.duration : 0,
                paused: video ? !!video.paused : true,
                rate: video ? (video.playbackRate || 1) : 1,
                streamURL: lastStreamURL,
                url: lastStreamURL,
                streamPriority: lastStreamPriority,
                referer: window.location.href,
                origin: window.location.origin || '',
                referrer: document.referrer || '',
                userAgent: navigator.userAgent || '',
                frameURL: window.location.href,
                frameOrigin: window.location.origin || '',
                pageURL: window.location.href,
                isValidVideo: !!video && !isAdBannerVideo(video),
                isLastPlayed: !!video && video === lastPlayedVideo,
                score: video ? scoreVideo(video) : 0,
                visibleRatio: video ? visibleRatio(video) : 0,
                title: document.title || '',
                candidates: candidateInfos()
            };
            if (extra) {
                Object.keys(extra).forEach(function (key) {
                    payload[key] = extra[key];
                });
            }
            return payload;
        }

        // Exposed for the theater sync timer / PiP / fill helpers below.
        window.__sendVideoState = function (video) {
            send('timeupdate', video || currentVideo());
        };

        function send(eventName, video) {
            if (!video || isAdBannerVideo(video)) { return; }
            var src = video.currentSrc || video.src || '';
            var extra = {};
            if (isCleanStreamURL(src)) {
                lastStreamURL = absoluteURL(src);
                lastStreamPriority = 1;
                reportedStreamURLs[lastStreamURL] = true;
                extra.streamURL = lastStreamURL;
                extra.url = lastStreamURL;
                extra.referer = window.location.href;
                extra.origin = window.location.origin || '';
                extra.streamPriority = 1;
            }
            post(basePayload(eventName, video, extra));
        }

        function reportStream(rawURL, priority) {
            if (!rawURL || typeof rawURL !== 'string') { return; }
            var url = absoluteURL(rawURL);
            if (!isCleanStreamURL(url)) { return; }
            var level = priority || 2;
            if (reportedStreamURLs[url]) { return; }
            reportedStreamURLs[url] = true;
            // Keep every distinct source for the picker. Only promote
            // this URL to the legacy single-stream slot when it is at
            // least as trustworthy, so a stray short .mp4 can never
            // overwrite the main .m3u8 in Swift's fallback state.
            if (!lastStreamURL || level <= lastStreamPriority ||
                (/\.m3u8(\?|#|$)/i.test(url) &&
                 !/\.m3u8(\?|#|$)/i.test(lastStreamURL))) {
                lastStreamURL = url;
                lastStreamPriority = level;
            }
            var owner = bestVideo() || activeVideo;
            post(basePayload('streamDetected', owner, {
                streamURL: url,
                url: url,
                referer: window.location.href,
                origin: window.location.origin || '',
                streamPriority: level,
                isValidVideo: !!owner && !isAdBannerVideo(owner)
            }));
        }


        // Hook media src assignment in every frame. Some players set
        // video.src before DOMContentLoaded / before attach() can see
        // loadedmetadata, so capture the clean URL at assignment time
        // with this exact frame's location as Referer/Origin.
        try {
            var mediaSrcDescriptor = Object.getOwnPropertyDescriptor(
                HTMLMediaElement.prototype, 'src'
            );
            if (mediaSrcDescriptor && mediaSrcDescriptor.set &&
                mediaSrcDescriptor.configurable) {
                Object.defineProperty(HTMLMediaElement.prototype, 'src', {
                    configurable: true,
                    enumerable: mediaSrcDescriptor.enumerable,
                    get: mediaSrcDescriptor.get,
                    set: function (value) {
                        try { reportStream(String(value || ''), 1); } catch (e) {}
                        return mediaSrcDescriptor.set.call(this, value);
                    }
                });
            }
        } catch (e) {}

        // --- Stream sniffing: hook XHR + fetch in every frame. Player
        // iframes usually request the .m3u8 playlist through one of these. ---
        try {
            var originalXHROpen = XMLHttpRequest.prototype.open;
            XMLHttpRequest.prototype.open = function (method, url) {
                try { reportStream(url, 2); } catch (e) {}
                return originalXHROpen.apply(this, arguments);
            };
        } catch (e) {}

        try {
            var originalFetch = window.fetch;
            if (typeof originalFetch === 'function') {
                window.fetch = function (input) {
                    try {
                        var url = '';
                        if (typeof input === 'string') {
                            url = input;
                        } else if (input && typeof input.url === 'string') {
                            url = input.url;
                        }
                        reportStream(url, 2);
                    } catch (e) {}
                    return originalFetch.apply(this, arguments);
                };
            }
        } catch (e) {}

        // Vớt link .m3u8 đã tải TRƯỚC khi hook XHR/fetch kịp chạy (script
        // inject atDocumentStart nhưng player iframe có thể đã tải playlist
        // qua cơ chế khác): quét performance resource entries mỗi 1 giây.
        // reportStream dedup theo URL nên không spam message trùng.
        var lastPerfIdx = 0;
        function scanPerformanceEntries() {
            if (activeVideo && !activeVideo.paused) { return; }
            try {
                var entries = performance.getEntriesByType('resource');
                if (entries.length < lastPerfIdx) { lastPerfIdx = 0; }
                for (var i = lastPerfIdx; i < entries.length; i++) {
                    var name = entries[i].name || '';
                    if (/\.(m3u8|mp4)(\?|#|$)/i.test(name)) {
                        reportStream(name, 3);
                    }
                }
                lastPerfIdx = entries.length;
            } catch (e) {}
        }
        scanPerformanceEntries();
        setInterval(scanPerformanceEntries, 2500);

        // Web player asked for fullscreen (user tapped its expand button):
        // tell Swift to open the app player instead. Swift guards against
        // loops/duplicates while its own player is already open.
        function reportFullscreenRequested() {
            var video = currentVideoSafe();
            if (!video || isAdBannerVideo(video)) { return; }
            post(basePayload('fullscreenRequested', video));
        }
        function currentVideoSafe() {
            try { return currentVideo(); } catch (e) { return activeVideo; }
        }
        document.addEventListener('webkitbeginfullscreen', reportFullscreenRequested, true);
        document.addEventListener('fullscreenchange', function () {
            if (document.fullscreenElement || document.webkitFullscreenElement) {
                reportFullscreenRequested();
            }
        }, true);

        function attach(video) {
            if (video.__videoBridgeAttached) { return; }
            video.__videoBridgeAttached = true;
            ['play', 'pause', 'ratechange', 'ended', 'loadedmetadata', 'seeked'].forEach(function (name) {
                video.addEventListener(name, function () {
                    if (name === 'loadedmetadata' || name === 'play') {
                        reportStream(videoSource(video), 1);
                    }
                    if (name === 'play') { markPlayed(video); }
                    if (isAdBannerVideo(video)) { return; }
                    activeVideo = video;
                    window.__activeVideo = video;
                    send(name, video);
                });
            });
            video.addEventListener('timeupdate', function () {
                if (isAdBannerVideo(video)) { return; }
                activeVideo = video;
                window.__activeVideo = video;
                var now = Date.now();
                if (now - lastTimeUpdateSentAt >= 500) {
                    lastTimeUpdateSentAt = now;
                    send('timeupdate', video);
                }
            });
            if (!isAdBannerVideo(video)) {
                send('videoDetected', video);
            }
        }

        function markPlayed(video) {
            if (!video || video.tagName !== 'VIDEO') { return; }
            if (lastPointerVideo === video &&
                Date.now() - lastPointerAt < 3000) {
                video.__kinoxUserPlayed = true;
            }
            if (!isAdBannerVideo(video)) {
                lastPlayedVideo = video;
                window.__kinoxLastPlayedVideo = video;
                activeVideo = video;
                window.__activeVideo = video;
            }
        }

        function prepare(video) {
            video.setAttribute('playsinline', '');
            video.setAttribute('webkit-playsinline', '');
            try { video.playsInline = true; } catch (e) {}
            attach(video);
        }

        function scanVideos() {
            var videos = document.querySelectorAll('video');
            for (var i = 0; i < videos.length; i++) {
                prepare(videos[i]);
            }
        }

        document.addEventListener('play', function (event) {
            var target = event.target;
            if (target && target.tagName === 'VIDEO') {
                prepare(target);
                markPlayed(target);
                if (isAdBannerVideo(target)) { return; }
                activeVideo = target;
                window.__activeVideo = target;
                if (theaterEnabled) {
                    target.controls = false;
                    target.removeAttribute('controls');
                }
                send('play', target);
            }
        }, true);

        // Refresh candidate scores while scrolling multi-video pages so
        // Swift's picker / floating button always target the visible
        // clip, not the first <video> in DOM order.
        var lastCandidateSignature = '';
        setInterval(function () {
            if (activeVideo && !activeVideo.paused) { return; }
            var infos = candidateInfos();
            var signature = infos.map(function (item) {
                return item.url + ':' + item.score + ':' +
                    (item.isLastPlayed ? 1 : 0) + ':' +
                    (item.paused ? 1 : 0);
            }).join('|');
            if (signature && signature !== lastCandidateSignature) {
                lastCandidateSignature = signature;
                post(basePayload('candidates', bestVideo()));
            }
        }, 2000);

        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', scanVideos);
        } else {
            scanVideos();
        }

        try {
            var scanTimer = null;
            var observer = new MutationObserver(function () {
                if (activeVideo && !activeVideo.paused) { return; }
                if (scanTimer) { return; }
                scanTimer = setTimeout(function () {
                    scanTimer = null;
                    scanVideos();
                }, 250);
            });
            var root = document.documentElement || document;
            observer.observe(root, { childList: true, subtree: true });
        } catch (e) {}

        function currentVideo() {
            if (theaterEnabled && activeVideo &&
                document.contains(activeVideo) &&
                !isAdBannerVideo(activeVideo)) {
                return activeVideo;
            }
            return bestVideo();
        }

        function clampTime(video, seconds) {
            var duration = isFinite(video.duration) ? video.duration : 0;
            var target = Math.max(0, seconds);
            if (duration > 0) { target = Math.min(target, duration); }
            return target;
        }

        function fullscreenStyle(element) {
            var style = element.style;
            style.setProperty('position', 'fixed', 'important');
            style.setProperty('inset', '0', 'important');
            style.setProperty('top', '0', 'important');
            style.setProperty('left', '0', 'important');
            style.setProperty('right', '0', 'important');
            style.setProperty('bottom', '0', 'important');
            style.setProperty('width', '100vw', 'important');
            style.setProperty('height', '100vh', 'important');
            style.setProperty('max-width', 'none', 'important');
            style.setProperty('max-height', 'none', 'important');
            style.setProperty('margin', '0', 'important');
            style.setProperty('padding', '0', 'important');
            style.setProperty('border', '0', 'important');
            style.setProperty('background', '#000', 'important');
            style.setProperty('z-index', '2147483647', 'important');
        }

        // Theater inside the frame that owns the video. The <video>
        // element is NEVER moved in the DOM (appendChild would reload
        // the media session). Instead it is stretched in place with
        // position:fixed, every ancestor's stacking context is
        // neutralized, and every sibling subtree that does not contain
        // the video (web player icons, banners, headers) is hidden.
        // Original inline styles are saved so exit restores the page
        // exactly, with no reload.
        window.__myVideoTheater = null;
        window.__myVideoSyncTimer = null;

        // Push state every 500ms even while paused/buffering so the
        // native slider/time labels never sit stale at 0:00. Restarted
        // on theater entry and on resume so the tick can never be lost.
        window.__myBrowserStartSyncTimer = function () {
            clearInterval(window.__myVideoSyncTimer);
            window.__myVideoSyncTimer = setInterval(function () {
                // Re-resolve the video every tick: web players often
                // swap the <video> element after seek/resume, and a
                // captured stale element freezes the native time UI.
                var current = theaterEnabled ? currentVideo() :
                    (bestVideo() || currentVideo());
                if (current) {
                    window.__activeVideo = current;
                    activeVideo = current;
                }
                if (theaterEnabled) { applyTheaterChrome(); }
                if (typeof window.__sendVideoState === 'function') {
                    window.__sendVideoState(current);
                }
            }, 500);
        };

        function applyTheaterChrome() {
            var style = document.getElementById('__kinox-theater-style');
            if (!style) {
                style = document.createElement('style');
                style.id = '__kinox-theater-style';
                (document.head || document.documentElement).appendChild(style);
            }
            style.textContent =
                'html,body{background:#000!important;overflow:hidden!important}' +
                '.jw-controls,.jw-controlbar,.jw-display,.jw-logo,.vjs-control-bar,.vjs-big-play-button,.vjs-loading-spinner,' +
                '.plyr__controls,.plyr__control--overlaid,.art-controls,.art-state,.art-bottom,.dplayer-controller,.dplayer-bezel,' +
                '[class*="player-controls"],[class*="control-bar"],[class*="big-play"],[class*="play-button"]' +
                '{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important}' +
                'video::-webkit-media-controls{display:none!important}';
            document.querySelectorAll('video').forEach(function (el) {
                el.controls = false; el.removeAttribute('controls');
                el.style.setProperty('background', '#000', 'important');
            });
        }
        function removeTheaterChrome() {
            var style = document.getElementById('__kinox-theater-style');
            if (style) { style.remove(); }
        }

        function isVisibleElement(el) {
            if (!el) { return false; }
            var rect = el.getBoundingClientRect();
            return rect.width > 0 && rect.height > 0;
        }

        window.__myBrowserEnterVideoTheater = function () {
            var v = currentVideo();
            if (!v || window.__myVideoTheater) { return; }
            // Never hide siblings for a zero-size target (stale
            // player after a server switch): that leaves a black
            // screen. Prefer another visible valid video instead.
            if (!isVisibleElement(v)) {
                var visible = validVideos().filter(isVisibleElement);
                if (!visible.length) { return; }
                visible.sort(function (a, b) {
                    return scoreVideo(b) - scoreVideo(a);
                });
                v = visible[0];
            }
            activeVideo = v;
            window.__activeVideo = v;
            prepare(v);
            var saved = {
                v: v,
                vStyle: v.getAttribute('style') || '',
                controls: v.controls,
                ancestors: [],
                hidden: []
            };
            var p = v.parentElement;
            while (p && p !== document.documentElement) {
                saved.ancestors.push({ el: p, style: p.getAttribute('style') || '' });
                p.style.setProperty('transform', 'none', 'important');
                p.style.setProperty('filter', 'none', 'important');
                p.style.setProperty('perspective', 'none', 'important');
                p.style.setProperty('contain', 'none', 'important');
                p.style.setProperty('overflow', 'visible', 'important');
                p.style.setProperty('z-index', 'auto', 'important');
                Array.from(p.children).forEach(function (ch) {
                    if (ch !== v && !ch.contains(v)) {
                        saved.hidden.push({ el: ch, display: ch.style.display });
                        ch.style.setProperty('display', 'none', 'important');
                    }
                });
                p = p.parentElement;
            }
            v.controls = false;
            v.removeAttribute('controls');
            v.style.cssText += ';position:fixed!important;inset:0!important;' +
                'width:100vw!important;height:100vh!important;' +
                'max-width:none!important;max-height:none!important;' +
                'margin:0!important;padding:0!important;border:0!important;' +
                'z-index:2147483647!important;background:#000!important;' +
                'object-fit:contain!important;';
            window.__myVideoTheater = saved;
            theaterEnabled = true;
            applyTheaterChrome();
            window.__myBrowserStartSyncTimer();
            send('theaterOn', v);
        };

        window.__myBrowserExitVideoTheater = function () {
            clearInterval(window.__myVideoSyncTimer);
            window.__myVideoSyncTimer = null;
            var saved = window.__myVideoTheater;
            theaterEnabled = false;
            removeTheaterChrome();
            if (!saved) { return; }
            saved.v.setAttribute('style', saved.vStyle);
            saved.v.controls = saved.controls;
            saved.ancestors.forEach(function (a) {
                a.el.setAttribute('style', a.style);
            });
            saved.hidden.forEach(function (h) {
                h.el.style.display = h.display;
            });
            window.__myVideoTheater = null;
            send('theaterOff', saved.v);
        };

        window.__myBrowserSetFill = function (isFill) {
            var v = currentVideo();
            if (v) {
                v.style.setProperty('object-fit', isFill ? 'cover' : 'contain', 'important');
            }
        };

        window.__myBrowserEnterPiP = function () {
            var v = currentVideo();
            if (v && v.webkitSupportsPresentationMode &&
                v.webkitSupportsPresentationMode('picture-in-picture')) {
                v.webkitSetPresentationMode('picture-in-picture');
            }
        };

        function enterVideoTheater(enable) {
            if (enable) {
                window.__myBrowserEnterVideoTheater();
            } else {
                window.__myBrowserExitVideoTheater();
            }
        }

        function largestIframe() {
            var iframes = document.querySelectorAll('iframe');
            var best = null;
            var bestArea = 0;
            for (var i = 0; i < iframes.length; i++) {
                var rect = iframes[i].getBoundingClientRect();
                var area = rect.width * rect.height;
                if (area > bestArea) {
                    bestArea = area;
                    best = iframes[i];
                }
            }
            return best;
        }

        function iframeMatchingURL(expectedURL) {
            if (!expectedURL) { return null; }
            var iframes = document.querySelectorAll('iframe');
            for (var i = 0; i < iframes.length; i++) {
                var src = iframes[i].src || '';
                // A hidden match is the old server's iframe after a
                // switch; stretching it gives a black screen.
                if (src === expectedURL && isVisibleElement(iframes[i])) {
                    return iframes[i];
                }
            }
            // Loose match: same origin + path (query strings may differ
            // between the iframe src attribute and the frame request URL).
            try {
                var expected = new URL(expectedURL);
                for (var j = 0; j < iframes.length; j++) {
                    try {
                        var candidate = new URL(iframes[j].src || '', window.location.href);
                        if (candidate.origin === expected.origin &&
                            candidate.pathname === expected.pathname &&
                            isVisibleElement(iframes[j])) {
                            return iframes[j];
                        }
                    } catch (e) {}
                }
            } catch (e) {}
            return null;
        }

        var iframeFindListener = null;
        var iframeFindTimer = null;

        function cancelIframeFind() {
            if (iframeFindListener) {
                window.removeEventListener('message', iframeFindListener, true);
                iframeFindListener = null;
            }
            if (iframeFindTimer) {
                clearTimeout(iframeFindTimer);
                iframeFindTimer = null;
            }
        }

        // Mẫu bắt buộc: state lưu trên window.__myBrowserTheaterState,
        // tuyệt đối không di chuyển iframe trong DOM.
        function enterIframeTheater(iframe) {
            // Zero-size iframe = stale/hidden player (server
            // switch). Bail WITHOUT cancelling the find listener
            // or timer so the URL/largest-iframe fallback can
            // still pick the iframe that is actually showing.
            if (!isVisibleElement(iframe)) { return; }
            cancelIframeFind();
            if (iframeTheaterEnabled || window.__myBrowserTheaterState) { return; }
            iframeTheaterEnabled = true;
            var state = {
                iframe: iframe,
                iframeStyle: iframe.getAttribute('style'),
                ancestors: [],
                hiddenSiblings: [],
                htmlStyle: document.documentElement.getAttribute('style'),
                bodyStyle: document.body ? document.body.getAttribute('style') : null
            };
            window.__myBrowserTheaterState = state;
            var ancestor = iframe.parentElement;
            while (ancestor && ancestor !== document.documentElement) {
                state.ancestors.push({
                    element: ancestor,
                    style: ancestor.getAttribute('style')
                });
                ancestor.style.setProperty('transform', 'none', 'important');
                ancestor.style.setProperty('filter', 'none', 'important');
                ancestor.style.setProperty('perspective', 'none', 'important');
                ancestor.style.setProperty('contain', 'none', 'important');
                ancestor.style.setProperty('overflow', 'visible', 'important');
                ancestor.style.setProperty('z-index', 'auto', 'important');
                if (ancestor === document.body) { break; }
                ancestor = ancestor.parentElement;
            }
            if (document.body) {
                var children = document.body.children;
                for (var i = 0; i < children.length; i++) {
                    var child = children[i];
                    if (child !== iframe && !child.contains(iframe)) {
                        state.hiddenSiblings.push({
                            element: child,
                            display: child.style.display
                        });
                        child.style.setProperty('display', 'none', 'important');
                    }
                }
            }
            document.documentElement.style.setProperty('overflow', 'hidden', 'important');
            document.documentElement.style.setProperty('background', '#000', 'important');
            if (document.body) {
                document.body.style.setProperty('overflow', 'hidden', 'important');
                document.body.style.setProperty('background', '#000', 'important');
            }
            iframe.style.cssText += ';position:fixed !important;inset:0 !important;' +
                'width:100vw !important;height:100vh !important;' +
                'max-width:none !important;max-height:none !important;' +
                'margin:0 !important;padding:0 !important;border:0 !important;' +
                'z-index:2147483647 !important;background:#000 !important;';
            savedIframeState = state;
        }

        function exitIframeTheater() {
            var state = window.__myBrowserTheaterState;
            iframeTheaterEnabled = false;
            if (!state) { savedIframeState = null; return; }
            if (state.iframeStyle === null) {
                state.iframe.removeAttribute('style');
            } else {
                state.iframe.setAttribute('style', state.iframeStyle);
            }
            state.ancestors.forEach(function (item) {
                if (item.style === null) {
                    item.element.removeAttribute('style');
                } else {
                    item.element.setAttribute('style', item.style);
                }
            });
            state.hiddenSiblings.forEach(function (item) {
                item.element.style.display = item.display;
            });
            if (state.htmlStyle === null) {
                document.documentElement.removeAttribute('style');
            } else {
                document.documentElement.setAttribute('style', state.htmlStyle);
            }
            if (document.body) {
                if (state.bodyStyle === null) {
                    document.body.removeAttribute('style');
                } else {
                    document.body.setAttribute('style', state.bodyStyle);
                }
            }
            window.__myBrowserTheaterState = null;
            savedIframeState = null;
        }

        // Theater from the main frame: stretch the player <iframe> itself to
        // the full viewport. Used only for the blob:/MSE fallback, where the
        // stream cannot be handed to AVPlayer. Swift runs this in the main
        // frame on purpose; the in-frame video stretch runs separately in
        // the video's own frame via enterTheaterMode.
        //
        // Choosing the right iframe (NOT by size first): this installs a
        // message listener, then Swift tells the video frame to announce
        // itself with window.top.postMessage. The iframe whose
        // contentWindow === event.source is the one containing the video.
        // If that does not arrive in time, fall back to matching the frame
        // request URL Swift passed in, and only then to the largest iframe.
        function setIframeTheater(enable, expectedFrameURL) {
            if (enable) {
                if (iframeTheaterEnabled || iframeFindListener) { return; }
                if (document.querySelectorAll('iframe').length === 0) {
                    // No iframe: the video lives in this frame.
                    enterVideoTheater(true);
                    return;
                }
                iframeFindListener = function (event) {
                    if (!event.data || event.data.type !== '__MYBROWSER_FIND_VIDEO_IFRAME') {
                        return;
                    }
                    var iframes = document.querySelectorAll('iframe');
                    for (var i = 0; i < iframes.length; i++) {
                        if (iframes[i].contentWindow === event.source) {
                            enterIframeTheater(iframes[i]);
                            return;
                        }
                    }
                };
                window.addEventListener('message', iframeFindListener, true);
                iframeFindTimer = setTimeout(function () {
                    var iframe = iframeMatchingURL(expectedFrameURL) || largestIframe();
                    if (iframe) {
                        enterIframeTheater(iframe);
                    } else {
                        cancelIframeFind();
                        enterVideoTheater(true);
                    }
                }, 800);
            } else {
                cancelIframeFind();
                if (!iframeTheaterEnabled) {
                    enterVideoTheater(false);
                    return;
                }
                exitIframeTheater();
            }
        }

        // Called in the frame that owns the <video>: announce ourselves to
        // the top frame so it can identify exactly which <iframe> contains
        // this video (cross-origin safe via postMessage + event.source).
        function announceVideoIframe() {
            try {
                if (window.top && window.top !== window) {
                    window.top.postMessage(
                        { type: '__MYBROWSER_FIND_VIDEO_IFRAME' }, '*'
                    );
                }
            } catch (e) {}
        }

        window.__playerControl = {
            togglePlay: function () {
                var video = currentVideo();
                if (!video) { return; }
                activeVideo = video;
                    window.__activeVideo = video;
                if (video.paused) {
                    var promise = video.play();
                    if (promise && promise.catch) { promise.catch(function () {}); }
                } else {
                    video.pause();
                }
            },
            play: function () {
                var video = currentVideo();
                if (!video) { return; }
                var promise = video.play();
                if (promise && promise.catch) { promise.catch(function () {}); }
            },
            pause: function () {
                var video = currentVideo();
                if (video) { video.pause(); }
            },
            seekBy: function (seconds) {
                var video = currentVideo();
                if (!video) { return; }
                video.currentTime = clampTime(video, video.currentTime + seconds);
                send('seeked', video);
            },
            seekTo: function (seconds) {
                var video = currentVideo();
                if (!video) { return; }
                video.currentTime = clampTime(video, seconds);
                send('seeked', video);
            },
            // Resume from history: seek (seconds < 0 = keep position)
            // then play; if unmuted autoplay is blocked, retry muted.
            resumeAt: function (seconds) {
                var v = currentVideo();
                if (!v) { return; }
                activeVideo = v;
                window.__activeVideo = v;
                prepare(v);
                if (seconds >= 0) {
                    v.currentTime = clampTime(v, seconds);
                }
                // YouTube/Facebook often resume muted; force sound on.
                v.muted = false;
                v.volume = 1;
                var unmute = function () {
                    v.muted = false;
                    v.volume = 1;
                    var selectors = '.ytp-unmute,' +
                        '.ytm-mute-button[aria-pressed="true"],' +
                        '[aria-label="Unmute"],[aria-label="Bật tiếng"]';
                    var button = document.querySelector(selectors);
                    if (button) { button.click(); }
                };
                var promise = v.play();
                if (promise && promise.then) {
                    promise.then(function () {
                        setTimeout(unmute, 400);
                    }).catch(function () {
                        v.muted = true;
                        var retry = v.play();
                        if (retry && retry.then) {
                            retry.then(function () {
                                setTimeout(unmute, 400);
                            }).catch(function () {});
                        }
                    });
                } else {
                    setTimeout(unmute, 400);
                }
                if (theaterEnabled) {
                    window.__myBrowserStartSyncTimer();
                }
                send('seeked', v);
            },
            setRate: function (rate) {
                var video = currentVideo();
                if (!video) { return; }
                video.playbackRate = rate;
                send('ratechange', video);
            },
            enterTheaterMode: enterVideoTheater,
            selectVideo: function (url) {
                var videos = validVideos();
                for (var i = 0; i < videos.length; i++) {
                    var src = videoSource(videos[i]);
                    if (src && absoluteURL(src) === url) {
                        lastPlayedVideo = videos[i];
                        window.__kinoxLastPlayedVideo = videos[i];
                        activeVideo = videos[i];
                        window.__activeVideo = videos[i];
                        send('videoDetected', videos[i]);
                        return true;
                    }
                }
                return false;
            },
            setLoop: function (isLooping) {
                var video = currentVideo();
                if (video) { video.loop = !!isLooping; }
            },
            setFill: window.__myBrowserSetFill,
            enterPiP: window.__myBrowserEnterPiP,
            enterIframeTheater: setIframeTheater,
            setIframeTheater: setIframeTheater,
            announceVideoIframe: announceVideoIframe
        };
    })();
    """#

    /// ONE Cốc Cốc-style glass pill (Trình phát thin-line icon + PiP) on window.top
    /// that jumps to the video nearest the viewport centre (playing
    /// first), pinned outside its bottom-right edge — inside for tall
    /// vertical clips. Social feeds keep muted/loop short clips.
    static let stickyPlayerSource: String = #"""
    (function() {
      if (window !== window.top || window.__kinoxPillInit) return;
      window.__kinoxPillInit = true;
      const AD_REGEX = /(ads?|banner|vast|doubleclick|googlesyndication|popunder|promo)/i;
      const SOCIAL = /(facebook\.com|tiktok\.com|instagram\.com|(^|\.)x\.com|youtube\.com)/i.test(location.hostname);
      // QA10 Facebook: Watch/Reels phát blob/MSE, src không dùng được.
      // Nhận diện theo trạng thái <video> đang phát thật, không theo URL.
      const IS_FB = /(^|\.)facebook\.com$/i.test(location.hostname);
      function fbPlaying(el) {
        return IS_FB && el && el.tagName === 'VIDEO' && !el.paused &&
          !el.ended && el.readyState >= 2;
      }
      let host = null, currentTarget = null, rafId = null;
      // QA8: nút kính hiện đầy đủ, sau 3s thu nhỏ/mờ, thêm 3s tự ẩn
      // khi video đang phát; chạm vào khung video hoặc pause thì hiện lại.
      let pillState = 'visible', dimTimer = null, hideTimer = null;
      const iframePlaying = new WeakMap();
      function targetPlaying(t) {
        return !!t && (t.tagName === 'VIDEO'
          ? !t.paused && !t.ended : iframePlaying.get(t) === true);
      }
      function clearPillTimers() {
        if (dimTimer) { clearTimeout(dimTimer); dimTimer = null; }
        if (hideTimer) { clearTimeout(hideTimer); hideTimer = null; }
      }
      function applyPillState() {
        if (!host) return;
        if (pillState === 'hidden') {
          host.style.opacity = '0';
          host.style.transform = 'scale(0.7)';
          host.style.pointerEvents = 'none';
          host.style.visibility = 'hidden';
        } else if (pillState === 'mini') {
          host.style.opacity = '0.45';
          host.style.transform = 'scale(0.72)';
          host.style.pointerEvents = 'auto';
          host.style.visibility = 'visible';
        } else {
          host.style.opacity = '1';
          host.style.transform = 'scale(1)';
          host.style.pointerEvents = 'auto';
          host.style.visibility = 'visible';
        }
      }
      function armPillAutoHide() {
        clearPillTimers();
        const t = currentTarget;
        if (!targetPlaying(t)) return; // paused or unconfirmed iframe: keep available
        dimTimer = setTimeout(() => {
          dimTimer = null;
          if (currentTarget !== t || !targetPlaying(t)) return;
          pillState = 'mini'; applyPillState();
          hideTimer = setTimeout(() => {
            hideTimer = null;
            if (currentTarget !== t || !targetPlaying(t)) return;
            pillState = 'hidden'; applyPillState();
          }, 3000);
        }, 3000);
      }
      function wakePill() {
        pillState = 'visible';
        applyPillState();
        armPillAutoHide();
      }
      const IS_YT = /(^|\.)youtube\.com$/i.test(location.hostname);
      let lastScrollAt = 0, lastLogAt = 0;
      if (window.__kinoxPillDebug === undefined) window.__kinoxPillDebug = IS_YT;
      function clippedByAncestor(el) {
        try {
          let n = el.parentElement;
          while (n && n !== document.documentElement) {
            const s = getComputedStyle(n);
            if (/(hidden|clip)/.test(s.overflow + s.overflowX + s.overflowY)) return true;
            n = n.parentElement;
          }
        } catch(e) {}
        return false;
      }
      function debugLog(best, videoCount) {
        if (!window.__kinoxPillDebug) return;
        const now = Date.now();
        if (now - lastLogAt < 2000) return;
        lastLogAt = now;
        try {
          const r = best ? best.getBoundingClientRect() : null;
          const cs = host ? getComputedStyle(host) : null;
          console.log('[KinoXPill] ' + JSON.stringify({
            url: location.href, videoCount: videoCount,
            rect: r ? [Math.round(r.width), Math.round(r.height), Math.round(r.top)] : null,
            visibleRatio: r ? +visibleRatio(r).toFixed(2) : 0,
            hostConnected: !!(host && host.isConnected),
            display: cs ? cs.display : null, zIndex: cs ? cs.zIndex : null,
            clippedByAncestor: host ? clippedByAncestor(host) : null
          }));
        } catch(e) {}
      }
      function visibleRatio(r) {
        const w = Math.max(0, Math.min(r.right, window.innerWidth) - Math.max(r.left, 0));
        const h = Math.max(0, Math.min(r.bottom, window.innerHeight) - Math.max(r.top, 0));
        return (r.width * r.height) > 0 ? (w * h) / (r.width * r.height) : 0;
      }
      function isValid(el) {
        const r = el.getBoundingClientRect();
        if (fbPlaying(el)) {
          // Đang phát thật trên FB: bỏ qua src blob/MSE, class/id
          // React (dễ dính regex quảng cáo), muted/loop/thời lượng.
          return r.width >= 160 && r.height >= 90 && visibleRatio(r) >= 0.1;
        }
        if (r.width < 220 || r.height < 140) return false;
        // YouTube/social watch pages: masthead/overlay che một phần
        // khung nên nới visibleRatio, vẫn giữ ngưỡng kích thước.
        const ytPlaying = IS_YT && el.tagName === 'VIDEO' && !el.paused &&
          el.currentTime > 0 && !(el.closest && el.closest('.ad-showing'));
        if (!ytPlaying && visibleRatio(r) < (SOCIAL ? 0.2 : 0.35)) return false;
        if (el.tagName === 'VIDEO' && el.readyState < 1 && el.paused &&
            !(el.currentSrc || el.src)) return false;
        const src = (el.currentSrc || el.src || '').toLowerCase();
        const meta = (el.id + ' ' + (el.className || '')).toLowerCase();
        if (AD_REGEX.test(src) || AD_REGEX.test(meta)) return false;
        if (el.tagName === 'VIDEO' && !SOCIAL) {
          if (el.muted && el.loop) return false;
          if (el.duration > 0 && el.duration < 30 && isFinite(el.duration)) return false;
        }
        return true;
      }
      function score(el) {
        const r = el.getBoundingClientRect();
        const cy = r.top + r.height / 2, cx = r.left + r.width / 2;
        const dist = Math.abs(cy - window.innerHeight / 2) + Math.abs(cx - window.innerWidth / 2) * 0.5;
        let sc = -dist + Math.min(r.width * r.height, 400000) / 4000;
        if (el.tagName === 'VIDEO') {
          if (!el.paused && el.currentTime > 0) sc += 1000;
          if (fbPlaying(el)) sc += 2000;
          if (el === window.__kinoxLastPlayedVideo) sc += 500;
        }
        return sc;
      }
      function sendAction(mode) {
        const el = currentTarget;
        if (!el) return;
        const isVideo = el.tagName === 'VIDEO';
        if (isVideo) window.__kinoxLastPlayedVideo = el;
        if (window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.kinoxPlayerAction) {
          window.webkit.messageHandlers.kinoxPlayerAction.postMessage({
            action: mode,
            src: isVideo ? (el.currentSrc || el.src || '') : '',
            currentTime: isVideo ? (el.currentTime || 0) : 0,
            isIframe: !isVideo
          });
        }
      }
      function ensureHost() {
        if (host) {
          // YouTube SPA re-render có thể gỡ node host khỏi DOM:
          // tự gắn lại thay vì mất pill vĩnh viễn.
          if (!host.isConnected) {
            try { document.documentElement.appendChild(host); } catch(e) {}
          }
          return;
        }
        host = document.createElement('div');
        host.setAttribute('data-kinox-pill-host', '1');
        host.style.cssText = 'position:absolute;z-index:2147483646;pointer-events:auto;display:none;transform-origin:bottom right;transition:opacity .35s ease,transform .35s ease,visibility .35s;will-change:opacity,transform;';
        const shadow = host.attachShadow({ mode: 'open' });
        const pill = document.createElement('div');
        // Mẫu chốt 26/12: pill kính mờ (frosted/liquid glass) bo góc mềm,
        // khung màn hình tối giản + tam giác play nét mảnh 1.5px, không chữ.
        pill.style.cssText = 'all:initial;display:inline-flex;align-items:center;gap:2px;padding:3px 5px;border-radius:16px;background:linear-gradient(160deg,rgba(255,255,255,0.28),rgba(255,255,255,0.10) 55%,rgba(255,255,255,0.16));-webkit-backdrop-filter:blur(8px) saturate(140%);backdrop-filter:blur(8px) saturate(140%);border:1px solid rgba(255,255,255,0.45);box-shadow:0 4px 16px rgba(0,0,0,0.35),inset 0 1px 0 rgba(255,255,255,0.55),inset 0 -1px 0 rgba(255,255,255,0.12);font-family:-apple-system,BlinkMacSystemFont,sans-serif;';
        const mkBtn = (html, title, mode) => {
          const b = document.createElement('button');
          b.innerHTML = html; b.title = title;
          b.style.cssText = 'all:initial;display:inline-flex;align-items:center;justify-content:center;gap:5px;height:30px;padding:0 10px;border-radius:999px;color:#fff;font-size:12px;font-weight:600;cursor:pointer;-webkit-tap-highlight-color:transparent;';
          b.addEventListener('click', (e) => {
            e.preventDefault(); e.stopPropagation(); sendAction(mode);
          }, true);
          return b;
        };
        const sep = document.createElement('div');
        sep.style.cssText = 'all:initial;width:1px;height:18px;background:rgba(255,255,255,0.28);';
        pill.append(
          mkBtn('<svg width="42" height="28" viewBox="0 0 48 32" fill="none" stroke="#fff" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="5" y="4" width="38" height="24" rx="7"/><path d="M20.5 10.8v10.4c0 .8.9 1.3 1.6.9l8.2-5.2c.6-.4.6-1.4 0-1.8l-8.2-5.2c-.7-.4-1.6.1-1.6.9z"/></svg>', 'Trình phát', 'launch'),
          sep,
          mkBtn('<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="#fff" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="4" width="18" height="14" rx="3"/><rect x="12" y="11" width="7" height="5" rx="1.5"/></svg>', 'Ghim PiP', 'pip')
        );
        shadow.appendChild(pill);
        document.documentElement.appendChild(host);
      }
      function collectTargets(includeShadow) {
        const out = [];
        const seen = new Set();
        function walk(root, depth) {
          if (!root || depth > 4 || out.length > 60) return;
          try {
            root.querySelectorAll('video, iframe').forEach(el => {
              if (!seen.has(el)) { seen.add(el); out.push(el); }
            });
            // Quét shadowRoot tốn kém trên DOM lớn (YouTube): chỉ khi
            // light DOM không có video hợp lệ mới đào shadow.
            if (includeShadow) root.querySelectorAll('*').forEach(el => {
              if (el.shadowRoot) walk(el.shadowRoot, depth + 1);
            });
          } catch(e) {}
        }
        walk(document, 0);
        return out;
      }
      function placePill(r, tallVertical) {
        // Video cuộn khỏi màn hình thì ẩn, không bám dai.
        if (visibleRatio(r) < 0.15) { host.style.display = 'none'; return; }
        host.style.display = 'block';
        applyPillState();
        const pillW = host.offsetWidth || 148;
        const pillH = host.offsetHeight || 40;
        if (IS_YT || SOCIAL) {
          // Neo fixed theo viewport: absolute trong trang YouTube bị
          // container clip/che mất pill dù video đang phát (v1.2.1).
          // Ưu tiên ngay dưới khung player; không đủ chỗ thì chồng
          // mép dưới trong khung, luôn trên thanh đáy (dự trữ 96px).
          host.style.position = 'fixed';
          // FB: neo trong góc dưới phải khung video (mẫu Cốc Cốc),
          // để dưới khung dễ bị thanh đáy/overlay FB che.
          let top = (tallVertical || IS_FB) ? r.bottom - pillH - 10 : r.bottom + 6;
          if (top + pillH > window.innerHeight - 96) top = r.bottom - pillH - 10;
          host.style.top = Math.max(8, Math.min(top, window.innerHeight - pillH - 96)) + 'px';
          host.style.left = Math.max(8, Math.min(
            window.innerWidth - pillW - 12, r.right - pillW - 8)) + 'px';
          return;
        }
        const absTop = tallVertical
          ? r.bottom + window.scrollY - 46
          : r.bottom + window.scrollY + 6;
        const absLeft = Math.max(8, Math.min(
          window.innerWidth + window.scrollX - pillW - 8,
          r.right + window.scrollX - pillW - (tallVertical ? 8 : 0)));
        host.style.position = 'absolute';
        host.style.top = absTop + 'px';
        host.style.left = absLeft + 'px';
        // Neo absolute bị clip/dưới fold (YouTube container overflow):
        // fallback fixed trong vùng hiển thị, sát mép dưới khung video.
        const hr = host.getBoundingClientRect();
        if (hr.bottom < 0 || hr.top > window.innerHeight - 8 ||
            hr.right < 0 || hr.left > window.innerWidth) {
          host.style.position = 'fixed';
          host.style.top = Math.max(8, Math.min(
            r.bottom - pillH - 8, window.innerHeight - pillH - 96)) + 'px';
          host.style.left = Math.max(8, Math.min(
            window.innerWidth - pillW - 12, r.right - pillW - 8)) + 'px';
        }
      }
      function update() {
        ensureHost();
        const lastPlayed = window.__kinoxLastPlayedVideo;
        if (lastPlayed && lastPlayed !== currentTarget &&
            lastPlayed.isConnected && fbPlaying(lastPlayed) &&
            isValid(lastPlayed)) {
          // FB SPA đổi video: bám video vừa phát, không kẹt target cũ.
          currentTarget = lastPlayed;
          wakePill();
          placePill(currentTarget.getBoundingClientRect(), false);
          return;
        }
        if (currentTarget && currentTarget.tagName === 'VIDEO' &&
            !currentTarget.paused && !currentTarget.ended &&
            currentTarget.isConnected) {
          // Đang phát: không quét DOM, chỉ bám khung (mượt, kể cả khi nút đã ẩn).
          placePill(currentTarget.getBoundingClientRect(), false);
          return;
        }
        if (currentTarget && currentTarget.tagName === 'VIDEO' &&
            (currentTarget.paused || currentTarget.ended) &&
            pillState !== 'visible') wakePill();
        let best = null, bestScore = -Infinity;
        const consider = el => {
          if (!isValid(el)) return;
          const sc = score(el);
          if (sc > bestScore) { bestScore = sc; best = el; }
        };
        const light = collectTargets(false);
        light.forEach(consider);
        if (!best && IS_YT) collectTargets(true).forEach(consider);
        const targetChanged = best !== currentTarget;
        currentTarget = best;
        debugLog(best, light.length);
        if (!best) { host.style.display = 'none'; clearPillTimers(); return; }
        if (targetChanged) wakePill();
        const r = best.getBoundingClientRect();
        placePill(r, r.height > r.width * 1.2);
      }
      function schedule() {
        if (rafId) return;
        rafId = requestAnimationFrame(() => { rafId = null; update(); });
      }
      let scrollStopTimer = null;
      window.addEventListener('scroll', () => {
        lastScrollAt = Date.now();
        // Đang cuộn: chỉ dời pill theo khung (rẻ), không quét DOM.
        if (currentTarget && currentTarget.isConnected) {
          if (!rafId) rafId = requestAnimationFrame(() => {
            rafId = null;
            if (currentTarget && currentTarget.isConnected)
              placePill(currentTarget.getBoundingClientRect(), false);
          });
        }
        if (scrollStopTimer) clearTimeout(scrollStopTimer);
        scrollStopTimer = setTimeout(() => { scrollStopTimer = null; schedule(); }, 250);
      }, { passive: true, capture: true });
      window.addEventListener('resize', schedule, { passive: true });
      let spaTimer = null;
      function scheduleSoon() {
        if (spaTimer) clearTimeout(spaTimer);
        spaTimer = setTimeout(() => { spaTimer = null; schedule(); }, 300);
      }
      ['yt-navigate-finish', 'yt-page-data-updated', 'popstate', 'hashchange']
        .forEach(ev => window.addEventListener(ev, scheduleSoon, { passive: true }));
      document.addEventListener('play', (e) => {
        if (e.target && e.target.tagName === 'VIDEO')
          window.__kinoxLastPlayedVideo = e.target;
        wakePill(); scheduleSoon();
      }, true);
      document.addEventListener('pause', () => { wakePill(); }, true);
      // A hidden pill has pointer-events:none; wake from the video itself.
      // Re-select a valid hit if SPA/overlay replacement made our old target stale.
      let lastWakeGesture = 0;
      function wakeTarget(target) {
        if (!target || !target.isConnected || !isValid(target)) return false;
        ensureHost();
        currentTarget = target;
        wakePill();
        const r = target.getBoundingClientRect();
        placePill(r, r.height > r.width * 1.2);
        return true;
      }
      function pointInside(target, x, y) {
        if (!target || !target.isConnected) return false;
        const r = target.getBoundingClientRect();
        return x >= r.left && x <= r.right && y >= r.top && y <= r.bottom;
      }
      function wakeOnGesture(e) {
        if (e.isTrusted === false) return;
        const point = e.touches ? e.touches[0] : e;
        if (!point || !Number.isFinite(point.clientX) || !Number.isFinite(point.clientY)) return;
        const now = Date.now();
        if (now - lastWakeGesture < 250) return;
        lastWakeGesture = now;
        const x = point.clientX, y = point.clientY;
        if (pointInside(currentTarget, x, y) && wakeTarget(currentTarget)) return;
        // A real tap is a bounded reason to re-scan, not continuous DOM polling.
        let hits = collectTargets(false).filter(t => pointInside(t, x, y) && isValid(t));
        if (!hits.length && IS_YT)
          hits = collectTargets(true).filter(t => pointInside(t, x, y) && isValid(t));
        hits.sort((a, b) => score(b) - score(a));
        if (!wakeTarget(hits[0]) && IS_FB) scheduleSoon();
      }
      ['pointerdown', 'touchstart', 'click'].forEach(name =>
        document.addEventListener(name, wakeOnGesture, { passive: true, capture: true }));
      // All-frame script relays real video gestures, including nested cross-origin
      // player frames. Only accept a currently attached, visible child frame.
      // This message only wakes the UI; it cannot open a player, PiP or navigate.
      window.addEventListener('message', e => {
        const data = e.data;
        if (!data || data.type !== 'KINOX_PILL_WAKE' ||
            !['touch','play','pause'].includes(data.reason) ||
            typeof data.playing !== 'boolean') return;
        const frame = Array.from(document.querySelectorAll('iframe')).find(
          f => f.isConnected && f.contentWindow === e.source && isValid(f));
        if (!frame) return;
        iframePlaying.set(frame, data.playing);
        // A genuine touch can change targets, while background frame events cannot.
        if (data.reason === 'touch' || frame === currentTarget || !currentTarget)
          wakeTarget(frame);
      });
      document.addEventListener('loadedmetadata', scheduleSoon, true);
      let mutTimer = null;
      new MutationObserver(() => {
        if (mutTimer) return;
        mutTimer = setTimeout(() => {
          mutTimer = null;
          if (Date.now() - lastScrollAt < 300) { scheduleSoon(); return; }
          schedule();
        }, 400);
      }).observe(document.documentElement, { childList: true, subtree: true });
      setInterval(() => {
        if (document.hidden) return;
        if (Date.now() - lastScrollAt < 300) return;
        update();
      }, 2500);
      update();
    })();
    """#

    /// Pause/prime receiver in EVERY frame (document end).
    /// KINOX_PAUSE_ALL pauses web videos when the native player
    /// opens. KINOX_PRIME_PLAY ("phát mồi") kick-starts source
    /// loading when the user taps Trình phát before anything was
    /// captured: play() a valid paused <video>, otherwise click
    /// the web player's big-play button once. Both relay into
    /// child iframes. Neither mutates currentTime nor deforms
    /// the web player DOM/CSS.
    static let frameKickerSource: String = #"""
    (function() {
      if (window.__kinoxFramePauseReceiver) return;
      window.__kinoxFramePauseReceiver = true;
      function broadcast(msg) {
        document.querySelectorAll('iframe').forEach(f => {
          try { f.contentWindow.postMessage(msg, '*'); } catch(e) {}
        });
      }
      function isVisible(el) {
        try {
          var r = el.getBoundingClientRect();
          if (r.width <= 0 || r.height <= 0) return false;
          var s = window.getComputedStyle(el);
          return s.display !== 'none' && s.visibility !== 'hidden';
        } catch(err) { return false; }
      }
      function primePlay() {
        var videos = Array.prototype.slice.call(
          document.querySelectorAll('video'));
        var valid = videos.filter(function(v) {
          try {
            return typeof window.__kinoxIsAdBannerVideo !== 'function'
              || !window.__kinoxIsAdBannerVideo(v);
          } catch(err) { return true; }
        });
        if (valid.some(function(v) { return !v.paused; })) return;
        var playable = valid.filter(function(v) {
          return v.paused && (v.currentSrc || v.src);
        });
        playable.sort(function(a, b) {
          var ra = a.getBoundingClientRect();
          var rb = b.getBoundingClientRect();
          return (rb.width * rb.height) - (ra.width * ra.height);
        });
        if (playable.length) {
          try {
            var p = playable[0].play();
            if (p && p.catch) p.catch(function(){});
          } catch(err) {}
          return;
        }
        // No loaded <video> yet: one click on the big-play button.
        // Guard against repeat primes toggling pause within 4s.
        var now = Date.now();
        if (window.__kinoxPrimeClickedAt
            && now - window.__kinoxPrimeClickedAt < 4000) return;
        var selectors = [
          '.jw-display-icon-container', '.vjs-big-play-button',
          '.plyr__control--overlaid', '.art-state',
          '.dplayer-play-icon', '[class*="big-play"]',
          '[class*="play-btn"]'
        ];
        for (var i = 0; i < selectors.length; i++) {
          var els = document.querySelectorAll(selectors[i]);
          for (var j = 0; j < els.length; j++) {
            if (isVisible(els[j])) {
              window.__kinoxPrimeClickedAt = now;
              try { els[j].click(); } catch(err) {}
              return;
            }
          }
        }
      }
      // Safari does not bubble touch events across iframe document boundaries.
      // Relay only video hit/state signals upward; never relay player commands.
      function videoHit(v, x, y) {
        try {
          if (!v || v.tagName !== 'VIDEO' || !isVisible(v)) return false;
          const r = v.getBoundingClientRect();
          if (r.width < 120 || r.height < 68 ||
              (typeof window.__kinoxIsAdBannerVideo === 'function' &&
               window.__kinoxIsAdBannerVideo(v))) return false;
          return x === undefined || (x >= r.left && x <= r.right &&
                 y >= r.top && y <= r.bottom);
        } catch(err) { return false; }
      }
      function relayPill(reason, playing) {
        if (window === window.top) return;
        try { window.parent.postMessage({type:'KINOX_PILL_WAKE',reason,playing}, '*'); }
        catch(err) {}
      }
      let lastFrameGesture = 0;
      function onFrameGesture(e) {
        if (window === window.top || e.isTrusted === false) return;
        const point = e.touches ? e.touches[0] : e;
        if (!point || !Number.isFinite(point.clientX) || !Number.isFinite(point.clientY)) return;
        const now = Date.now();
        if (now - lastFrameGesture < 250) return;
        let v = e.target && e.target.closest ? e.target.closest('video') : null;
        if (!videoHit(v, point.clientX, point.clientY)) {
          v = Array.from(document.querySelectorAll('video')).find(
            video => videoHit(video, point.clientX, point.clientY));
        }
        if (!v) return;
        lastFrameGesture = now;
        relayPill('touch', !v.paused && !v.ended);
      }
      ['pointerdown','touchstart','click'].forEach(name =>
        document.addEventListener(name, onFrameGesture, {passive:true,capture:true}));
      ['play','pause','ended'].forEach(name => document.addEventListener(name, e => {
        if (window !== window.top && videoHit(e.target))
          relayPill(name === 'play' ? 'play' : 'pause', !e.target.paused && !e.target.ended);
      }, true));
      window.addEventListener('message', e => {
        if (!e.data) return;
        if (e.data.type === 'KINOX_PILL_WAKE') {
          // Verify the immediate child WindowProxy; only nested frames relay.
          if (window !== window.top && ['touch','play','pause'].includes(e.data.reason) &&
              typeof e.data.playing === 'boolean' &&
              Array.from(document.querySelectorAll('iframe')).some(
                f => f.isConnected && f.contentWindow === e.source && isVisible(f))) {
            relayPill(e.data.reason, e.data.playing);
          }
          return;
        }
        if (e.data.type === 'KINOX_PAUSE_ALL') {
          document.querySelectorAll('video').forEach(v => {
            try { v.pause(); } catch(err) {}
          });
          broadcast({type:'KINOX_PAUSE_ALL'});
          return;
        }
        if (e.data.type !== 'KINOX_PRIME_PLAY') return;
        primePlay();
        broadcast({type:'KINOX_PRIME_PLAY'});
      });
    })();
    """#
}
