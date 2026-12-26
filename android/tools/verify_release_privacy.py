#!/usr/bin/env python3
"""Fail-closed static check of all DEX files and KinoX's native libraries."""
import pathlib
import struct
import sys
import zipfile

LOG_METHODS = {"v", "d", "i", "w", "e", "wtf", "wtfQuiet", "wtfStack", "println"}
MARKERS = (
    b"first frame session=", b"rebufferMs=", b"HLS lookahead bytes=",
    b"startup timeout ms=", b"ExoPlayer error session=", b"Native -> Theater",
    b"Native fallback received", b"recreateWebViewAfterRendererGone failed",
    b"Theater loading attempt=", b"theaterWebView render gone",
    b"Theater failed", b"Theater ready startupMs=", b"WebView render process gone",
    b"KinoXCertGuard", b"APK_SIGNATURE_VERIFIED:TRUSTED",
    b"APK_SIGNATURE_BLOCKED:TAMPERED_RESIGNED", b"MouseDiagnosticLogger",
)
NATIVE_LOGS = (b"__android_log_print", b"__android_log_write",
               b"__android_log_buf_write", b"__android_log_vprint",
               b"__android_log_assert", b"__android_log_write_log_message")


def inspect_dex(data):
    if not data.startswith(b"dex\n") or len(data) < 112:
        raise ValueError("Unexpected DEX header")
    u32 = lambda off: struct.unpack_from("<I", data, off)[0]
    string_count, string_off = u32(0x38), u32(0x3c)
    type_count, type_off = u32(0x40), u32(0x44)
    method_count, method_off = u32(0x58), u32(0x5c)
    strings = []
    for i in range(string_count):
        off = u32(string_off + 4 * i)
        for _ in range(5):
            b = data[off]
            off += 1
            if b < 128:
                break
        else:
            raise ValueError("Invalid DEX string length")
        end = data.index(0, off)
        strings.append(data[off:end].decode("utf-8", errors="replace"))
    types = [strings[u32(type_off + 4 * i)] for i in range(type_count)]
    refs = set()
    for i in range(method_count):
        owner, _, name = struct.unpack_from("<HHI", data, method_off + 8 * i)
        if types[owner] == "Landroid/util/Log;" and strings[name] in LOG_METHODS:
            refs.add(strings[name])
    return refs


def main():
    if len(sys.argv) != 2:
        raise SystemExit("Usage: verify_release_privacy.py APK")
    errors = []
    dex_count = native_count = 0
    with zipfile.ZipFile(pathlib.Path(sys.argv[1])) as apk:
        for name in apk.namelist():
            if name.endswith(".dex"):
                data = apk.read(name)
                dex_count += 1
                refs = inspect_dex(data)
                if refs:
                    errors.append(f"{name}: Android Log method references: {', '.join(sorted(refs))}")
                for marker in MARKERS:
                    if marker in data:
                        errors.append(f"{name}: forbidden diagnostic marker {marker.decode()}")
            elif name.startswith("lib/") and name.endswith("/libkinox_license.so"):
                native_count += 1
                data = apk.read(name)
                for marker in NATIVE_LOGS + MARKERS:
                    if marker in data:
                        errors.append(f"{name}: forbidden native logging symbol/marker {marker.decode()}")
    if dex_count < 1 or native_count != 3:
        errors.append(f"Incomplete artifact inspection: DEX={dex_count}, KinoX native={native_count}")
    if errors:
        print("\n".join(errors))
        raise SystemExit("FAIL: release privacy gate")
    print(f"PASS: checked {dex_count} DEX file(s), {native_count} KinoX native ABIs")
    print("PASS: zero Android Log emitting-method references in DEX")
    print("PASS: zero known KinoX diagnostic markers and native logger symbols")
    print("Scope: static app/library binary checks; Android OS/WebView runtime logs are separate.")


if __name__ == "__main__":
    main()
