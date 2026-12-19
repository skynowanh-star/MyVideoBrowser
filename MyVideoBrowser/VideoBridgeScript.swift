import Foundation

/// JavaScript injected into every frame at document start.
///
/// It spoofs page visibility, forces inline playback on every `<video>`,
/// reports playback state to Swift through `videoBridge`, and exposes
/// `window.__playerControl` for the native overlay to drive playback.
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
        var savedState = null;
        var lastTimeUpdateSentAt = 0;

        function send(eventName, video) {
            if (!video) { return; }
            var payload = {
                event: eventName,
                currentTime: isFinite(video.currentTime) ? video.currentTime : 0,
                duration: isFinite(video.duration) ? video.duration : 0,
                paused: !!video.paused,
                rate: video.playbackRate || 1
            };
            try {
                window.webkit.messageHandlers.videoBridge.postMessage(payload);
            } catch (e) {}
        }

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
            enterTheaterMode: function (enable) {
                var video = currentVideo();
                if (!video) { return; }
                activeVideo = video;
                prepare(video);
                if (enable) {
                    if (theaterEnabled) { return; }
                    theaterEnabled = true;
                    savedState = {
                        style: video.getAttribute('style'),
                        controls: video.controls,
                        rootOverflow: document.documentElement.style.overflow,
                        bodyOverflow: document.body ? document.body.style.overflow : ''
                    };
                    video.controls = false;
                    video.removeAttribute('controls');
                    var style = video.style;
                    style.setProperty('position', 'fixed', 'important');
                    style.setProperty('top', '0', 'important');
                    style.setProperty('left', '0', 'important');
                    style.setProperty('right', '0', 'important');
                    style.setProperty('bottom', '0', 'important');
                    style.setProperty('width', '100%', 'important');
                    style.setProperty('height', '100%', 'important');
                    style.setProperty('max-width', 'none', 'important');
                    style.setProperty('max-height', 'none', 'important');
                    style.setProperty('margin', '0', 'important');
                    style.setProperty('padding', '0', 'important');
                    style.setProperty('background', '#000', 'important');
                    style.setProperty('object-fit', 'contain', 'important');
                    style.setProperty('z-index', '2147483647', 'important');
                    document.documentElement.style.overflow = 'hidden';
                    if (document.body) {
                        document.body.style.overflow = 'hidden';
                    }
                    send('theaterOn', video);
                } else {
                    if (!theaterEnabled) { return; }
                    theaterEnabled = false;
                    if (savedState) {
                        if (savedState.style === null) {
                            video.removeAttribute('style');
                        } else {
                            video.setAttribute('style', savedState.style);
                        }
                        video.controls = savedState.controls;
                        document.documentElement.style.overflow = savedState.rootOverflow || '';
                        if (document.body) {
                            document.body.style.overflow = savedState.bodyOverflow || '';
                        }
                        savedState = null;
                    }
                    send('theaterOff', video);
                }
            }
        };
    })();
    """#
}
