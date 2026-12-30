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
import struct
import tempfile
import threading
import time
import urllib.parse
import xml.etree.ElementTree as ET

OUT = pathlib.Path("verify-out")
OUT.mkdir(exist_ok=True)
PREFIX = "kinox-v1.3.20"
PORT = 8765
FRAME_PORT = 8766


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
    frame_loads = 0
    samples = []
    lock = threading.Lock()

    def do_GET(self):
        url = urllib.parse.urlparse(self.path)
        self.visited.add(url.path)
        if url.path == "/embed/frame.html":
            with self.lock:
                type(self).frame_loads += 1
        if url.path == "/frame-state":
            try:
                q = urllib.parse.parse_qs(url.query)
                at = float(q["t"][0])
                with self.lock:
                    self.samples.append((time.monotonic(), at))
            except (ValueError, KeyError, IndexError):
                pass
            self.send_response(204); self.end_headers(); return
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
                    "-t", "120", "-an", "-c:v", "libx264", "-threads", "1", "-preset", "ultrafast",
                    "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                    str(path / "kinox-fixture.mp4")], check=True, timeout=60)
    (path / "embed").mkdir()
    (path / "embed" / "frame.html").write_text("""<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
<style>body{margin:0;background:black}video{display:block;width:100%;height:100vh;object-fit:contain}</style>
<video id="v" autoplay muted playsinline controls src="/kinox-fixture.mp4"></video>
<script>const v=document.querySelector('video');setInterval(()=>{if(!v.paused&&v.readyState>=2)fetch('/frame-state?t='+v.currentTime.toFixed(2)).catch(()=>{});},400);</script>""", encoding="utf-8")
    (path / "embedded.html").write_text(f"""<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
<title>KinoX QA16 embedded playback fixture</title><style>body{{margin:0;background:#15171c;color:white;font:16px sans-serif}}
header{{padding:12px}}iframe{{border:0;width:100%;height:280px;display:block;background:black}}</style>
<header>KinoX QA16 • cross-origin fixture</header><div id="player"><iframe src="http://127.0.0.1:{FRAME_PORT}/embed/frame.html" allow="autoplay; fullscreen"></iframe></div>
<p>Original silent test video. No external media.</p>""", encoding="utf-8")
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


def player_button():
    for _ in range(3):
        tree, _ = dump()
        pos = node(tree, "Mở Trình phát KinoX")
        if pos: return pos
        w, h = dimensions()
        tap(int(w*.22), int(h*.25))
        time.sleep(.35)
    return None


def assert_player_controls(label):
    # Controls may auto-hide after a successful launch; reveal them once.
    tree, raw = dump()
    if not node(tree, "Phát/Tạm dừng"):
        png = adb("exec-out","screencap","-p")
        w,h=struct.unpack(">II",png[16:24])
        tap(w//2,h//2)
        time.sleep(.35)
        tree, raw = dump()
    if not node(tree,"Phát/Tạm dừng"):
        capture(label+"-no-controls")
        raise AssertionError(label+" native controls unavailable")
    capture(label+"-controls","Phát/Tạm dừng",(tree,raw))


def run_embedded():
    go_page("/embedded.html", already_focused=True)
    # Fresh normal tab first-open path; wait for the real iframe video clock.
    deadline=time.monotonic()+12
    while time.monotonic()<deadline:
        if FixtureHandler.samples and FixtureHandler.samples[-1][1]>1: break
        time.sleep(.3)
    assert FixtureHandler.samples, "iframe video never started"
    capture("iframe-before")
    pos=player_button()
    assert pos, "KinoX button missing on playing iframe fixture"
    with FixtureHandler.lock:
        loads_before=FixtureHandler.frame_loads
        before=FixtureHandler.samples[-1][1]
    recorder=subprocess.Popen(["adb","shell","screenrecord","--time-limit","10","/sdcard/kinox-qa16.mp4"],
                              stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    time.sleep(.6)
    started=time.monotonic()
    tap(*pos)
    try:
        for i in range(5):
            time.sleep(.7)
            capture("iframe-after-"+str(i+1))
        assert_player_controls("iframe")
        with FixtureHandler.lock:
            loads_after=FixtureHandler.frame_loads
            after=FixtureHandler.samples[-1][1]
        elapsed=time.monotonic()-started
        print(f"IFRAME_DOCUMENT_LOADS before={loads_before} after={loads_after}",flush=True)
        print(f"IFRAME_MEDIA_CLOCK before={before:.2f} after={after:.2f} elapsed={elapsed:.2f}",flush=True)
        assert loads_after==loads_before,"iframe document reloaded during entry"
        assert after>before+.5,"existing video clock did not advance"
    finally:
        try: recorder.wait(timeout=15)
        except subprocess.TimeoutExpired: recorder.terminate()
        adb("pull","/sdcard/kinox-qa16.mp4",str(OUT/"iframe-handoff.mp4"),check=False)


def main():
    assert tap_ui("Tìm kiếm hoặc nhập URL"), "home search missing"
    time.sleep(.5)
    with tempfile.TemporaryDirectory(prefix="kinox-player-fixture-") as tmp:
        path=pathlib.Path(tmp);make_fixture(path)
        handler=functools.partial(FixtureHandler,directory=str(path))
        servers=[http.server.ThreadingHTTPServer(("127.0.0.1",port),handler) for port in (PORT,FRAME_PORT)]
        for server in servers: threading.Thread(target=server.serve_forever,daemon=True).start()
        try:
            for port in (PORT,FRAME_PORT): adb("reverse",f"tcp:{port}",f"tcp:{port}")
            run_embedded()
            adb("shell","input","keyevent","4")
            time.sleep(1)
            go_page("/index.html")
            time.sleep(2)
            capture("direct-before")
            pos=player_button()
            assert pos,"direct video button missing"
            tap(*pos)
            time.sleep(3)
            assert_player_controls("direct")
        finally:
            for port in (PORT,FRAME_PORT): adb("reverse","--remove",f"tcp:{port}",check=False)
            for server in servers: server.shutdown();server.server_close()


if __name__ == "__main__":
    main()
