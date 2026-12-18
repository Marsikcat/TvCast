"""Check presets on the dedicated TuvioCast AVD, using its loopback QR camera fixture."""
from stream_avd import adb, DEVICE, ROOT, SDK
import re
import socket
import struct
import subprocess
import time
import xml.etree.ElementTree as ET

PKG = "com.neon.tvcast.phone"


def screen():
    adb("shell", "uiautomator", "dump", "/data/local/tmp/cast-options.xml")
    return ET.fromstring(adb("shell", "cat", "/data/local/tmp/cast-options.xml"))


def tap(node):
    if node is None:
        raise RuntimeError("Missing test control")
    x, y, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
    adb("shell", "input", "tap", str((x+right)//2), str((y+bottom)//2))


def option(ui, label):
    for n in ui.iter("node"):
        if n.get("package") == PKG and (n.get("text") == label or n.get("content-desc", "").startswith(label + ".")):
            return n
    raise RuntimeError(f"No {label} option")


def start():
    adb("shell", "am", "force-stop", PKG)
    adb("shell", "am", "start", "-W", "-n", PKG + "/com.neon.tvcast.SenderActivity")
    return screen()


def shot(name):
    data = subprocess.check_output([SDK / "platform-tools/adb.exe", "-s", DEVICE,
                                    "exec-out", "screencap", "-p"], timeout=12)
    (ROOT / ".build/emulator" / name).write_bytes(data)


def receive(conn, portrait=False):
    f = conn.makefile("rb")
    magic, pin, w, h, rate = struct.unpack(">4s6sHHB", f.read(15))
    assert magic == b"TLK3" and pin == b"654321"
    assert rate == 30 and max(w, h) <= 1280
    assert (h > w) == portrait
    conn.sendall(b"\x06\x33")
    frames = 0
    start_time = time.monotonic()
    saved = False
    while time.monotonic() - start_time < 5:
        n, = struct.unpack(">I", f.read(4))
        if not n:
            continue
        flags, pts = struct.unpack(">IQ", f.read(12))
        assert n <= 1048576 and len(f.read(n)) == n
        assert flags not in (4, 16, 32), "audio leaked into silent mode"
        if flags == 8:
            raise RuntimeError("Unexpected change in resolution")
        if flags == 0:
            frames += 1
            if portrait and not saved and time.monotonic() - start_time > 1:
                shot("phone-live.png")
                saved = True
    assert frames >= 3
    print(f"Negotiated {w}x{h} @ {rate}, {frames} frames in 5s, zero audio packets")


def main():
    if adb("emu", "avd", "name").splitlines()[0] != "TuvioCast":
        raise RuntimeError("Dedicated TuvioCast AVD required")
    if "Override size" in adb("shell", "wm", "size"):
        raise RuntimeError("Finish the previous rotation test first")
    with socket.socket() as server:
        server.bind(("127.0.0.1", 0))
        server.listen(1)
        server.settimeout(15)
        adb("reverse", "tcp:8765", "tcp:" + str(server.getsockname()[1]))
        original = None
        try:
            adb("shell", "wm", "size", "600x1320")
            ui = start()
            original = next(name for name in ("Авто", "720p60", "720p30")
                            if option(ui, name).get("checked") == "true")
            audio = option(ui, "Передавать звук").get("checked") == "true"
            shot("phone.png")
            tap(option(ui, "720p30"))
            if audio:
                tap(option(screen(), "Передавать звук"))
            ui = start()
            assert option(ui, "720p30").get("checked") == "true"
            assert option(ui, "Передавать звук").get("checked") == "false"
            print("Audio and preset survived activity restart")
            shot("phone-saving.png")
            adb("shell", "wm", "size", "reset")
            ui = start()
            tap(option(ui, "Сканировать QR с телевизора"))
            time.sleep(2)
            ui = screen()
            consent = next((node for node in ui.iter("node") if node.get("package") == "com.android.systemui"
                            and node.get("resource-id") == "android:id/button1"), None)
            tap(consent)
            conn, _ = server.accept()
            with conn:
                conn.settimeout(6)
                receive(conn)
            # The QR session saved the loopback host. Exercise the six-cell input separately.
            adb("shell", "wm", "size", "600x1320")
            ui = start()
            option(ui, "127.0.0.1")
            tap(next(n for n in ui.iter("node") if n.get("content-desc", "").startswith("Код с экрана ТВ")))
            adb("shell", "input", "text", "654321")
            ui = screen()
            option(ui, "654321")
            shot("phone-manual.png")
            tap(option(ui, "Начать трансляцию"))
            ui = screen()
            consent = next((node for node in ui.iter("node") if node.get("package") == "com.android.systemui"
                            and node.get("resource-id") == "android:id/button1"), None)
            if consent is not None:
                tap(consent)
            conn, _ = server.accept()
            with conn:
                conn.settimeout(8)
                receive(conn, portrait=True)
        finally:
            adb("reverse", "--remove", "tcp:8765")
            try:
                if original:
                    adb("shell", "wm", "size", "600x1320")
                    ui = start()
                    tap(option(ui, original))
                    node = option(screen(), "Передавать звук")
                    if (node.get("checked") == "true") != audio:
                        tap(node)
                    restored = screen()
                    assert option(restored, original).get("checked") == "true"
                    assert (option(restored, "Передавать звук").get("checked") == "true") == audio
                    print("Restored emulator app preferences")
            finally:
                adb("shell", "am", "force-stop", PKG)
                adb("shell", "wm", "size", "reset")


if __name__ == "__main__":
    main()
