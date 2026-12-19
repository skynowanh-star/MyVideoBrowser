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
            if (url === lastStreamURL) { return; }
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

        // Theater from the main frame: stretch the player <iframe> itself to
        // the full viewport. Used only for the blob: fallback, where the
        // stream cannot be handed to AVPlayer. Swift runs this in the main
        // frame on purpose; the in-frame video stretch runs separately in
        // the video's own frame via enterTheaterMode.
        function enterIframeTheater(enable) {
            if (enable) {
                if (iframeTheaterEnabled) { return; }
                var iframe = largestIframe();
                if (!iframe) {
                    // No iframe: the video lives in this frame.
                    enterVideoTheater(true);
                    return;
                }
                iframeTheaterEnabled = true;
                savedIframeState = {
                    element: iframe,
                    style: iframe.getAttribute('style'),
                    rootOverflow: document.documentElement.style.overflow,
                    bodyOverflow: document.body ? document.body.style.overflow : ''
                };
                fullscreenStyle(iframe);
                document.documentElement.style.overflow = 'hidden';
                if (document.body) {
                    document.body.style.overflow = 'hidden';
                }
            } else {
                if (!iframeTheaterEnabled) {
                    enterVideoTheater(false);
                    return;
                }
                iframeTheaterEnabled = false;
                if (savedIframeState) {
                    var element = savedIframeState.element;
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
            enterIframeTheater: enterIframeTheater
        };
    })();
    """#
}
