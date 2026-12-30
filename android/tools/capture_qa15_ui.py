#!/usr/bin/env python3
"""Capture actual signed app UI through user-visible ADB interactions.
The player fixture is locally generated, silent, and independent of a movie site.
No app data/license/debug changes; no network endpoint other than emulator loopback.
"""
import functools
import http.server
import pathlib
import re
import subprocess
import tempfile
import threading
import time
import xml.etree.ElementTree as ET

OUT = pathlib.Path("verify-out")
OUT.mkdir(exist_ok=True)
PREFIX = "kinox-v1.3.18"
PORT = 8765


def adb(*args, timeout=20, check=True):
    return subprocess.run(["adb", *args], check=check, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, timeout=timeout).stdout


def dump():
    try:
        adb("shell", "rm", "-f", "/sdcard/kinox_qa15_ui.xml")
        adb("shell", "uiautomator", "dump", "/sdcard/kinox_qa15_ui.xml", timeout=14)
        raw = adb("exec-out", "cat", "/sdcard/kinox_qa15_ui.xml")
        return ET.fromstring(raw), raw
    except (subprocess.SubprocessError, ET.ParseError):
        return None, b""


def node(tree, value):
    if tree is None:
        return None
    for n in tree.iter("node"):
        if value in (n.get("content-desc"), n.get("text")):
            b = list(map(int, re.findall(r"\d+", n.get("bounds", ""))))
            if len(b) == 4 and b[2] > b[0] and b[3] > b[1]:
                return ((b[0] + b[2]) // 2, (b[1] + b[3]) // 2)
    return None


def tap(x, y):
    adb("shell", "input", "tap", str(x), str(y))


def tap_ui(value, attempts=2):
    for _ in range(attempts):
        tree, _ = dump()
        pt = node(tree, value)
        if pt:
            tap(*pt)
            return True
        time.sleep(.5)
    return False


def capture(name, value=None, snapshot=None):
    # Screenshot first; accessibility dumps of complex WebViews can be costly
    # and previously killed the emulator before a screenshot was saved.
    png = adb("exec-out", "screencap", "-p")
    assert png.startswith(b"\x89PNG\r\n\x1a\n"), "invalid screenshot"
    (OUT / f"{PREFIX}-{name}.png").write_bytes(png)
    tree, raw = snapshot if snapshot is not None else (dump() if value else (None, b""))
    if value and not node(tree, value):
        raise AssertionError(f"{name} UI marker not found: {value}")
    if raw:
        (OUT / f"{PREFIX}-{name}-ui.xml").write_bytes(raw)
    print(f"SCREENSHOT {name}=PASS", flush=True)


def dimensions():
    raw = adb("shell", "wm", "size").decode()
    return tuple(map(int, re.findall(r"(\d+)x(\d+)", raw)[-1]))


def close_settings():
    if not tap_ui("Đóng cài đặt"):
        adb("shell", "input", "keyevent", "4")
    time.sleep(1)


class FixtureHandler(http.server.SimpleHTTPRequestHandler):
    """Range-aware local-only fixture for Media3/WebView."""
    visited = set()

    def do_GET(self):
        self.visited.add(self.path.split("?", 1)[0])
        super().do_GET()

    def log_message(self, *_):
        pass

    def send_head(self):
        path = pathlib.Path(self.translate_path(self.path))
        if path.name != "kinox-fixture.mp4":
            return super().send_head()
        f = path.open("rb")
        total = path.stat().st_size
        self.remaining = total
        m = re.fullmatch(r"bytes=(\d+)-(\d*)", self.headers.get("Range", ""))
        if m:
            start = int(m.group(1))
            end = min(total - 1, int(m.group(2)) if m.group(2) else total - 1)
            if start > end:
                self.send_error(416); f.close(); return None
            self.send_response(206)
            self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
            self.remaining = end - start + 1
            f.seek(start)
        else:
            self.send_response(200)
        self.send_header("Content-Type", "video/mp4")
        self.send_header("Content-Length", str(self.remaining))
        self.send_header("Accept-Ranges", "bytes")
        self.end_headers()
        return f

    def copyfile(self, source, outputfile):
        if not hasattr(self, "remaining"):
            return super().copyfile(source, outputfile)
        remaining = self.remaining
        while remaining > 0:
            chunk = source.read(min(64 * 1024, remaining))
            if not chunk:
                break
            try:
                outputfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError):
                break
            remaining -= len(chunk)


def make_fixture(path):
    # Long static pages: actual browser content, fixed bottom web control,
    # deliberately bright, dark and vibrant backgrounds. No external site.
    palettes = {
        "bright": ("#ffffff", "#18202a", "#eaf2ff", "#d1e3ff", "#1455ac"),
        "dark": ("#121418", "#f3f5f8", "#222c3b", "#3b506b", "#23465b"),
        "colour": ("#151d2b", "#ffffff", "#5b3b84", "#bf4260", "#124f68"),
    }
    for name, (bg, fg, card, header, footer) in palettes.items():
        rows = "".join(
            f'<article class="card"><h2>Khối nội dung {i}</h2>'
            '<p>Kiểm tra khoảng cách, chữ và vùng bấm khi lướt web.</p>'
            '<div class="sample"></div></article>' for i in range(1, 9))
        page = f"""<!doctype html><html><head>
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>KinoX QA15 - {name} web</title><style>
body{{margin:0;background:{bg};color:{fg};font:16px sans-serif}}
header{{padding:18px;background:{header};font-size:20px;font-weight:700}}
main{{padding:12px 12px 64px}}
.card{{border-radius:16px;margin:12px 0;padding:14px;background:{card}}}
h2{{font-size:17px;margin:0 0 8px}}p{{line-height:1.4}}
.sample{{height:108px;border-radius:12px;background:linear-gradient(115deg,#2f68bd,#f18555,#7d52a8,#1caba3)}}
footer{{position:fixed;bottom:0;left:0;right:0;padding:13px;background:{footer};color:white;text-align:center}}
</style></head><body><header>KinoX • {name.upper()} UI TEST</header>
<main>{rows}</main><footer>Nút web cố định ở đáy • kiểm tra không bị che</footer></body></html>"""
        (path / f"{name}.html").write_text(page, encoding="utf-8")

    # Original motion/color only: no external media, no audio.
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                    "-f", "lavfi", "-i", "testsrc2=size=480x270:rate=24",
                    "-t", "40", "-an", "-c:v", "libx264", "-threads", "1", "-preset", "ultrafast",
                    "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                    str(path / "kinox-fixture.mp4")], check=True, timeout=60)
    (path / "index.html").write_text("""<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<title>KinoX QA15 - UI fixture</title><style>
:root{color-scheme:dark}body{margin:0;background:#15171c;color:#f6f7fa;font:16px sans-serif}
header{padding:16px;background:#283d54;font-size:20px;font-weight:600}
main{padding:12px}video{display:block;width:100%;aspect-ratio:16/9;background:#000}
.card{border-radius:16px;margin:12px 0;padding:16px;background:#263748}
footer{position:fixed;bottom:0;left:0;right:0;padding:12px;background:#224b59;color:white;text-align:center}
</style></head><body><header>KinoX QA15 • Browser UI</header><main><video autoplay muted controls playsinline src="/kinox-fixture.mp4"></video>
<div class="card">Video kiểm thử nội bộ — 40 giây</div><div class="card">Thử bố cục và thanh điều hướng.</div>
<div class="card">Hình ảnh kiểm thử, không phải nội dung khách hàng.</div></main>
<footer>Vùng điều khiển web dưới cùng</footer></body></html>""", encoding="utf-8")


def go_page(path, already_focused=False):
    if not already_focused:
        # Chrome occupies a stable narrow top band while browsing. Avoid
        # walking the entire loaded webpage accessibility tree just to focus it.
        w, h = dimensions()
        tap(w // 2, int(h * .065))
        time.sleep(.5)
        adb("shell", "input", "keycombination", "113", "29", check=False)
    FixtureHandler.visited.discard(path)
    adb("shell", "input", "text", f"http://127.0.0.1:{PORT}{path}")
    adb("shell", "input", "keyevent", "66")
    for _ in range(12):
        if path in FixtureHandler.visited:
            time.sleep(1.4)
            return
        time.sleep(.5)
    capture("navigation-error")
    raise AssertionError(f"fixture page did not load: {path}")


def main():
    w, h = dimensions()
    if not tap_ui("Menu tiện ích"):
        tap(int(w * .9), h - 160)
    time.sleep(1)
    capture("menu", "Cài đặt")
    assert tap_ui("Cài đặt"), "settings row missing"
    time.sleep(1.5)
    capture("settings", "Đóng cài đặt")
    assert tap_ui("Sáng"), "light theme segment missing"
    time.sleep(1.4)
    capture("settings-light", "Đóng cài đặt")
    assert tap_ui("Tối"), "dark theme segment missing"
    time.sleep(1.4)
    close_settings()
    # Return to the normal start page using its own navigation button.
    assert tap_ui("Trang chủ"), "home navigation missing"
    time.sleep(.5)
    assert tap_ui("Tìm kiếm hoặc nhập URL"), "home search missing"
    time.sleep(.6)
    with tempfile.TemporaryDirectory(prefix="kinox-ui-fixture-") as tmp:
        path = pathlib.Path(tmp)
        make_fixture(path)
        server = http.server.ThreadingHTTPServer(("127.0.0.1", PORT),
                        functools.partial(FixtureHandler, directory=str(path)))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            adb("reverse", f"tcp:{PORT}", f"tcp:{PORT}")
            go_page("/bright.html", already_focused=True)
            capture("browser-light")
            go_page("/dark.html")
            capture("browser-dark")
            go_page("/colour.html")
            capture("browser-colour")
            w, h = dimensions()
            adb("shell", "input", "swipe", str(w//2), str(int(h*.76)), str(w//2), str(int(h*.30)), "540")
            time.sleep(.7)
            capture("browser-scroll-down")
            adb("shell", "input", "swipe", str(w//2), str(int(h*.35)), str(w//2), str(int(h*.68)), "500")
            time.sleep(.7)
            capture("browser-scroll-up")
            assert tap_ui("Menu tiện ích"), "browser menu missing after scrolling up"
            time.sleep(.5)
            capture("browser-colour-menu", "Tiện ích")
            if not tap_ui("Đóng tiện ích"):
                adb("shell", "input", "keyevent", "4")
            time.sleep(.5)
            go_page("/index.html")
            time.sleep(2)
            capture("browser-video")
            # The player button has a deliberate 3+3 second cycle. Tap the
            # existing video to rearm it, then select it via accessibility.
            entered = False
            for _ in range(4):
                w, h = dimensions()
                tap(w // 2, int(h * .24))
                time.sleep(.4)
                if tap_ui("Mở Trình phát KinoX", attempts=1):
                    entered = True
                    break
            if not entered:
                capture("video-button-missing")
                raise AssertionError("video button unavailable on local fixture")
            for _ in range(5):
                time.sleep(1.5)
                w, h = dimensions()
                if h > w:
                    w, h = h, w
                tree, raw = dump()
                if not node(tree, "Phát/Tạm dừng"):
                    tap(w // 2, h // 2)
                    time.sleep(.25)
                    tree, raw = dump()
                if node(tree, "Phát/Tạm dừng"):
                    capture("player", "Phát/Tạm dừng", (tree, raw))
                    for i in range(3):
                        time.sleep(.35)
                        capture(f"player-frame-{i+1}")
                    menu_point = node(tree, "Menu")
                    if not menu_point:
                        raise AssertionError("player menu missing")
                    tap(*menu_point)
                    time.sleep(.4)
                    capture("player-menu", "Cài đặt trình phát")
                    return
            capture("player-no-controls")
            raise AssertionError("no playback controls in bounded fixture attempt")
        finally:
            adb("reverse", "--remove", f"tcp:{PORT}", check=False)
            server.shutdown(); server.server_close()


if __name__ == "__main__":
    main()
