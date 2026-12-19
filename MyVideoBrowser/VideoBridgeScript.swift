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
        var reportedStreamURLs = {};

        function isCleanStreamURL(url) {
            if (!url || typeof url !== 'string') { return false; }
            if (url.indexOf('blob:') === 0) { return false; }
            return /\.(m3u8|mp4)(\?|#|$)/i.test(url);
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
                referrer: document.referrer || '',
                userAgent: navigator.userAgent || '',
                frameURL: window.location.href,
                pageURL: window.location.href
            };
        }

        function send(eventName, video) {
            if (!video) { return; }
            var src = video.currentSrc || video.src || '';
            if (isCleanStreamURL(src)) {
                lastStreamURL = absoluteURL(src);
            }
            post(basePayload(eventName, video));
        }

        function reportStream(rawURL) {
            if (!rawURL || typeof rawURL !== 'string') { return; }
            var url = absoluteURL(rawURL);
            if (!isCleanStreamURL(url)) { return; }
            if (reportedStreamURLs[url]) { return; }
            reportedStreamURLs[url] = true;
            lastStreamURL = url;
            post(basePayload('streamDetected', activeVideo));
        }

        // --- Stream sniffing: hook XHR + fetch in every frame. Player
        // iframes usually request the .m3u8 playlist through one of these. ---
        try {
            var originalXHROpen = XMLHttpRequest.prototype.open;
            XMLHttpRequest.prototype.open = function (method, url) {
                try { reportStream(url); } catch (e) {}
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
                        reportStream(url);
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
                    if (/\.m3u8(\?|#|$)/i.test(name)) {
                        reportStream(name);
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

        // Theater inside the frame that owns the <video> (works for both a
        // main-frame video and a video inside a player iframe).
        function enterVideoTheater(enable) {
            var video = currentVideo();
            if (!video) { return; }
            activeVideo = video;
            prepare(video);
            if (enable) {
                if (theaterEnabled) { return; }
                theaterEnabled = true;
                savedVideoState = {
                    style: video.getAttribute('style'),
                    controls: video.controls,
                    rootOverflow: document.documentElement.style.overflow,
                    bodyOverflow: document.body ? document.body.style.overflow : ''
                };
                video.controls = false;
                video.removeAttribute('controls');
                fullscreenStyle(video);
                video.style.setProperty('object-fit', 'contain', 'important');
                document.documentElement.style.overflow = 'hidden';
                if (document.body) {
                    document.body.style.overflow = 'hidden';
                }
                send('theaterOn', video);
            } else {
                if (!theaterEnabled) { return; }
                theaterEnabled = false;
                if (savedVideoState) {
                    if (savedVideoState.style === null) {
                        video.removeAttribute('style');
                    } else {
                        video.setAttribute('style', savedVideoState.style);
                    }
                    video.controls = savedVideoState.controls;
                    document.documentElement.style.overflow = savedVideoState.rootOverflow || '';
                    if (document.body) {
                        document.body.style.overflow = savedVideoState.bodyOverflow || '';
                    }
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

        function stretchIframe(iframe) {
            cancelIframeFind();
            if (iframeTheaterEnabled) { return; }
            iframeTheaterEnabled = true;
            savedIframeState = {
                element: iframe,
                parent: iframe.parentNode,
                nextSibling: iframe.nextSibling,
                style: iframe.getAttribute('style'),
                rootOverflow: document.documentElement.style.overflow,
                bodyOverflow: document.body ? document.body.style.overflow : ''
            };
            // Reparent to <body> so no ancestor stacking context / transform
            // can keep the site header painted above the stretched iframe.
            if (document.body && iframe.parentNode !== document.body) {
                document.body.appendChild(iframe);
            }
            fullscreenStyle(iframe);
            document.documentElement.style.overflow = 'hidden';
            if (document.body) {
                document.body.style.overflow = 'hidden';
            }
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
        function enterIframeTheater(enable, expectedFrameURL) {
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
                            stretchIframe(iframes[i]);
                            return;
                        }
                    }
                };
                window.addEventListener('message', iframeFindListener, true);
                iframeFindTimer = setTimeout(function () {
                    var iframe = iframeMatchingURL(expectedFrameURL) || largestIframe();
                    if (iframe) {
                        stretchIframe(iframe);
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
                iframeTheaterEnabled = false;
                if (savedIframeState) {
                    var element = savedIframeState.element;
                    if (savedIframeState.parent) {
                        if (savedIframeState.nextSibling &&
                            savedIframeState.nextSibling.parentNode === savedIframeState.parent) {
                            savedIframeState.parent.insertBefore(
                                element, savedIframeState.nextSibling);
                        } else {
                            savedIframeState.parent.appendChild(element);
                        }
                    }
                    if (savedIframeState.style === null) {
                        element.removeAttribute('style');
                    } else {
                        element.setAttribute('style', savedIframeState.style);
                    }
                    document.documentElement.style.overflow = savedIframeState.rootOverflow || '';
                    if (document.body) {
                        document.body.style.overflow = savedIframeState.bodyOverflow || '';
                    }
                    savedIframeState = null;
                }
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
            enterIframeTheater: enterIframeTheater,
            announceVideoIframe: announceVideoIframe
        };
    })();
    """#
}
