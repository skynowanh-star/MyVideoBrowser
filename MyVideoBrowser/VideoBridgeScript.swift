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
        var savedVideoState = null;
        var iframeTheaterEnabled = false;
        var savedIframeState = null;
        var lastTimeUpdateSentAt = 0;
        var lastStreamURL = '';
        // Priority: 1 = video.currentSrc, 2 = XHR/fetch, 3 = performance.
        // Lower number wins; a worse source never overwrites a better link.
        var lastStreamPriority = 999;
        var reportedStreamURLs = {};

        function isCleanStreamURL(url) {
            if (!url || typeof url !== 'string') { return false; }
            if (url.indexOf('blob:') === 0) { return false; }
            if (!/\.(m3u8|mp4)(\?|#|$)/i.test(url)) { return false; }
            return !/(doubleclick|googlesyndication|google-analytics|googletagmanager|adservice|taboola|outbrain|prebid|\/ads?\/|analytics|favicon)/i.test(url);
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

        function basePayload(eventName, video) {
            return {
                event: eventName,
                currentTime: video && isFinite(video.currentTime) ? video.currentTime : 0,
                duration: video && isFinite(video.duration) ? video.duration : 0,
                paused: video ? !!video.paused : true,
                rate: video ? (video.playbackRate || 1) : 1,
                streamURL: lastStreamURL,
                streamPriority: lastStreamPriority,
                referrer: document.referrer || '',
                userAgent: navigator.userAgent || '',
                frameURL: window.location.href,
                frameOrigin: window.location.origin || '',
                pageURL: window.location.href
            };
        }

        function send(eventName, video) {
            if (!video) { return; }
            var src = video.currentSrc || video.src || '';
            if (isCleanStreamURL(src)) {
                lastStreamURL = absoluteURL(src);
                lastStreamPriority = 1;
            }
            post(basePayload(eventName, video));
        }

        function reportStream(rawURL, priority) {
            if (!rawURL || typeof rawURL !== 'string') { return; }
            var url = absoluteURL(rawURL);
            if (!isCleanStreamURL(url)) { return; }
            var level = priority || 2;
            if (lastStreamURL && level > lastStreamPriority) { return; }
            if (reportedStreamURLs[url] && url === lastStreamURL) { return; }
            reportedStreamURLs[url] = true;
            lastStreamURL = url;
            lastStreamPriority = level;
            post(basePayload('streamDetected', activeVideo));
        }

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
        function scanPerformanceEntries() {
            try {
                var entries = performance.getEntriesByType('resource');
                for (var i = 0; i < entries.length; i++) {
                    var name = entries[i].name || '';
                    if (/\.(m3u8|mp4)(\?|#|$)/i.test(name)) {
                        reportStream(name, 3);
                    }
                }
            } catch (e) {}
        }
        scanPerformanceEntries();
        setInterval(scanPerformanceEntries, 1000);

        // Web player asked for fullscreen (user tapped its expand button):
        // tell Swift to open the app player instead. Swift guards against
        // loops/duplicates while its own player is already open.
        function reportFullscreenRequested() {
            var video = currentVideoSafe();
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
                    activeVideo = video;
                    send(name, video);
                });
            });
            video.addEventListener('timeupdate', function () {
                activeVideo = video;
                var now = Date.now();
                if (now - lastTimeUpdateSentAt >= 500) {
                    lastTimeUpdateSentAt = now;
                    send('timeupdate', video);
                }
            });
            send('videoDetected', video);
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
                activeVideo = target;
                prepare(target);
                if (theaterEnabled) {
                    target.controls = false;
                    target.removeAttribute('controls');
                }
                send('play', target);
            }
        }, true);

        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', scanVideos);
        } else {
            scanVideos();
        }

        try {
            var observer = new MutationObserver(function () { scanVideos(); });
            var root = document.documentElement || document;
            observer.observe(root, { childList: true, subtree: true });
        } catch (e) {}

        function currentVideo() {
            if (activeVideo && document.contains(activeVideo)) {
                return activeVideo;
            }
            var videos = document.querySelectorAll('video');
            for (var i = 0; i < videos.length; i++) {
                if (!videos[i].paused) { return videos[i]; }
            }
            return videos.length > 0 ? videos[0] : null;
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

        // Theater layout WITHOUT moving anything in the DOM. Moving an
        // iframe forces WebKit to RELOAD it: the playing session is lost
        // and Swift's WKFrameInfo goes stale (0:00, dead controls).
        // Instead: style the element in place, neutralize ancestor
        // stacking contexts, hide body siblings. Original inline styles
        // are saved so exit restores the page exactly, with no reload.
        function saveStyleOnce(list, element) {
            for (var i = 0; i < list.length; i++) {
                if (list[i].element === element) { return; }
            }
            list.push({ element: element, style: element.getAttribute('style') });
        }

        function restoreSavedStyles(list) {
            for (var i = list.length - 1; i >= 0; i--) {
                var item = list[i];
                if (item.style === null) {
                    item.element.removeAttribute('style');
                } else {
                    item.element.setAttribute('style', item.style);
                }
            }
        }

        function applyTheaterLayout(element) {
            var saved = [];
            saveStyleOnce(saved, element);
            fullscreenStyle(element);
            var ancestor = element.parentElement;
            while (ancestor && ancestor !== document.documentElement) {
                saveStyleOnce(saved, ancestor);
                var aStyle = ancestor.style;
                aStyle.setProperty('transform', 'none', 'important');
                aStyle.setProperty('filter', 'none', 'important');
                aStyle.setProperty('perspective', 'none', 'important');
                aStyle.setProperty('contain', 'none', 'important');
                aStyle.setProperty('overflow', 'visible', 'important');
                aStyle.setProperty('z-index', 'auto', 'important');
                if (ancestor === document.body) { break; }
                ancestor = ancestor.parentElement;
            }
            if (document.body) {
                var children = document.body.children;
                for (var i = 0; i < children.length; i++) {
                    var child = children[i];
                    if (child !== element && !child.contains(element)) {
                        saveStyleOnce(saved, child);
                        child.style.setProperty('display', 'none', 'important');
                    }
                }
            }
            saveStyleOnce(saved, document.documentElement);
            document.documentElement.style.setProperty('overflow', 'hidden', 'important');
            document.documentElement.style.setProperty('background', '#000', 'important');
            if (document.body) {
                saveStyleOnce(saved, document.body);
                document.body.style.setProperty('overflow', 'hidden', 'important');
                document.body.style.setProperty('background', '#000', 'important');
            }
            return saved;
        }

        // Theater inside the frame that owns the video. The video element
        // is never moved in the DOM either.
        function enterVideoTheater(enable) {
            var video = currentVideo();
            if (!video) { return; }
            activeVideo = video;
            prepare(video);
            if (enable) {
                if (theaterEnabled) { return; }
                theaterEnabled = true;
                savedVideoState = { savedStyles: null, controls: video.controls };
                video.controls = false;
                video.removeAttribute('controls');
                savedVideoState.savedStyles = applyTheaterLayout(video);
                video.style.setProperty('object-fit', 'contain', 'important');
                send('theaterOn', video);
            } else {
                if (!theaterEnabled) { return; }
                theaterEnabled = false;
                if (savedVideoState) {
                    if (savedVideoState.savedStyles) {
                        restoreSavedStyles(savedVideoState.savedStyles);
                    }
                    video.controls = savedVideoState.controls;
                    savedVideoState = null;
                }
                send('theaterOff', video);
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
                if (src === expectedURL) { return iframes[i]; }
            }
            // Loose match: same origin + path (query strings may differ
            // between the iframe src attribute and the frame request URL).
            try {
                var expected = new URL(expectedURL);
                for (var j = 0; j < iframes.length; j++) {
                    try {
                        var candidate = new URL(iframes[j].src || '', window.location.href);
                        if (candidate.origin === expected.origin &&
                            candidate.pathname === expected.pathname) {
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
            setRate: function (rate) {
                var video = currentVideo();
                if (!video) { return; }
                video.playbackRate = rate;
                send('ratechange', video);
            },
            enterTheaterMode: enterVideoTheater,
            enterIframeTheater: setIframeTheater,
            setIframeTheater: setIframeTheater,
            announceVideoIframe: announceVideoIframe
        };
    })();
    """#
}
