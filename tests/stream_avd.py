"""Replay a paced AVC+PCM stream into TuvioCast only, using an ephemeral ADB tunnel."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import math
import os
from pathlib import Path
import re
import select
import socket
from statistics import median
import struct
import subprocess
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SDK = Path(os.getenv("ANDROID_SDK_ROOT", r"G:\Android"))
DEVICE = "emulator-5556"


def adb(*args):
    return subprocess.check_output(
        [SDK / "platform-tools/adb.exe", "-s", DEVICE, *args], timeout=35
    ).decode("utf-8", "replace").strip()


def fixture(w, h, rate=60):
    # Every second starts with an IDR and contains SPS/PPS. No desktop capture.
    data = subprocess.check_output([
        "ffmpeg", "-v", "error", "-nostdin", "-f", "lavfi", "-i",
        f"testsrc2=size={w}x{h}:rate={rate}", "-frames:v", str(rate*2),
        "-c:v", "libx264", "-threads", "4", "-preset", "ultrafast",
        "-tune", "zerolatency", "-profile:v", "baseline", "-g", str(rate), "-bf", "0",
        "-b:v", "6000k", "-maxrate", "6500k", "-bufsize", "750k",
        "-x264-params", "aud=1:repeat-headers=1:scenecut=0", "-f", "h264", "pipe:1"
    ])
    offsets = [m.start() for m in re.finditer(rb"\x00\x00\x00\x01\x09", data)]
    assert len(offsets) == rate*2
    offsets.append(len(data))
    return [data[a:b] for a, b in zip(offsets, offsets[1:])]


def connect(port, w, h):
    adb("shell", "am", "start", "-W", "-n",
        "com.neon.tvcast.receiver/com.neon.tvcast.ReceiverActivity")
    for _ in range(3):
        adb("shell", "uiautomator", "dump", "/data/local/tmp/cast-bench.xml")
        ui = ET.fromstring(adb("shell", "cat", "/data/local/tmp/cast-bench.xml"))
        for node in ui.iter("node"):
            code = node.get("text", "")
            if node.get("package") == "com.neon.tvcast.receiver" and re.fullmatch("[0-9]{6}", code):
                conn = socket.create_connection(("127.0.0.1", port), timeout=6)
                conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                conn.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 65536)
                conn.sendall(struct.pack(">4s6sHHB", b"TLK3", code.encode(), w, h, 60))
                if conn.recv(1) != b"\x06":
                    raise RuntimeError("Pairing failed")
                return conn
    raise RuntimeError("Receiver not ready")


def packet(conn, data, flag, pts):
    conn.sendall(struct.pack(">IIQ", len(data), flag, pts) + data)


def separate_config(data):
    """Reproduce the two packets emitted by ScreenCapture when starting a format."""
    starts = list(re.finditer(rb"\x00\x00\x00?\x01", data))
    config, frame = [], []
    for j, prefix in enumerate(starts):
        end = starts[j+1].start() if j+1 < len(starts) else len(data)
        dest = config if data[prefix.end()] & 31 in (7, 8) else frame
        dest.append(data[prefix.start():end])
    assert len(config) == 2 and frame
    return b"".join(config), b"".join(frame)


def capture_fit(portrait):
    png = subprocess.check_output([SDK / "platform-tools/adb.exe", "-s", DEVICE,
                                   "exec-out", "screencap", "-p"], timeout=10)
    pixels = subprocess.check_output(["ffmpeg", "-v", "error", "-f", "image2pipe", "-i", "-",
                                      "-vf", "scale=128:72", "-pix_fmt", "gray", "-f", "rawvideo", "-"],
                                     input=png, timeout=10)
    # 600:1080 fits into 128:72 as a 40-pixel strip. The landscape pattern fills every column.
    lit = [x for x in range(128) if sum(pixels[x::128]) / 72 > 10]
    if not lit or abs(len(lit) - (40 if portrait else 128)) > 3 or abs(lit[0]+lit[-1]-127) > 3:
        raise RuntimeError(f"Incorrect fit for portrait={portrait}, lit columns={lit}")
    print(f"Verified {'portrait' if portrait else 'landscape'} fit: {len(lit)}/128 columns", flush=True)


def replay(conn, frames, options, rotated, lighter, fallback, executor):
    landscape = frames
    if options.adapt or options.packed_audio:
        conn.sendall(bytes(4))
        if options.packed_audio and conn.recv(1) != b"\x33":
            raise RuntimeError("Compact PCM support missing")
    start = time.perf_counter()
    peak = 0
    origin = offset = 0
    step = 5
    checks = []
    allow_reduction = 0
    pcm = b"".join(struct.pack("<hh", *([int(2100 * math.sin(2*math.pi*j/48))]*2))
                   for j in range(480))   # 10 ms of 1 kHz stereo PCM
    mono = b"".join(pcm[k:k+2] for k in range(0, len(pcm), 4))
    stereo = b"".join(struct.pack("<hh", s[0], -s[0]) for s in struct.iter_unpack("<h", mono))
    cycle = ((struct.pack(">H", 480), 32), (mono, 16), (stereo, 4))
    # 300 ticks/s gives integer intervals for 60 fps and 100 PCM packets/s.
    for i in range(300 * options.seconds):
        if i % 3 and (i-origin) % step:
            continue
        target = start + i / 300
        delay = target - time.perf_counter()
        if delay > 0:
            time.sleep(delay)
        if i and i % 1500 == 0:
            print(f"{i // 300}s senderPeakMs={peak*1000:.0f}", flush=True)
            peak = 0
        if options.bursts and i in (3600, 7500, 11700, 16200):
            time.sleep(1.15 if i == 7500 else 0.32)
        if options.jitter and i and i % 375 == 0:
            time.sleep((0.035, 0.055, 0.075, 0.085)[i // 375 % 4])
        if (options.verify_fit and i - origin == 1800 and len(checks) < 3
                and (frames is rotated) == (len(checks) % 2 == 1)):
            checks.append(executor.submit(capture_fit, frames is rotated))
        if rotated and i and (i == options.rotate * 300 or
                              (options.repeat and i % (options.rotate * 300) == 0)):
            frames = landscape if frames is rotated else rotated
            step = 5
            origin = offset = i
            w, h = (600, 1080) if frames is rotated else ((1280, 720) if options.hd else (1920, 1080))
            packet(conn, struct.pack(">HHB", w, h, 60), 8, 0)
        if (i-origin) % step == 0:
            if options.adapt and select.select([conn], [], [], 0)[0]:
                reply = conn.recv(32)
                if not reply:
                    raise EOFError("feedback socket closed")
                if 0x32 in reply and step == 5 and i >= allow_reduction and frames is not rotated:
                    if lighter and frames is landscape:
                        frames = lighter
                    else:
                        frames = fallback
                        step = 10
                    print(f"Reduced to 720p{300//step} at {i/300:.2f}s", flush=True)
                    origin = offset = i
                    allow_reduction = i + 1800
                    packet(conn, struct.pack(">HHB", 1280, 720, 300//step), 8, 0)
                elif 0x31 in reply or 0x32 in reply:
                    offset = i
            picture = frames[(i-offset) // step % len(frames)]
            if options.android_config and i == origin:
                config, picture = separate_config(picture)
                packet(conn, config, 2, 0)
            packet(conn, picture, 0, (i-origin) * 1000000 // 300)
        if not options.silent and i % 3 == 0:
            samples, kind = cycle[i // 300 % 3] if options.packed_audio else (pcm, 4)
            packet(conn, samples, kind, i * 1000000 // 300)
        peak = max(peak, time.perf_counter() - target)
    time.sleep(0.35)
    for check in checks:
        check.result()
    if options.verify_fit:
        expected = 1
        if options.rotate and options.seconds > options.rotate + 6:
            expected += 1
            if options.repeat and options.seconds > options.rotate * 2 + 6:
                expected += 1
        if len(checks) != expected:
            raise RuntimeError("Missing fit checks after a video format change")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--seconds", type=int, default=65)
    parser.add_argument("--hd", action="store_true", help="720p instead of 1080p")
    parser.add_argument("--bursts", action="store_true")
    parser.add_argument("--jitter", action="store_true", help="35-85 ms stalls every 1.25 seconds")
    parser.add_argument("--repeat", action="store_true", help="alternate orientations every --rotate seconds")
    parser.add_argument("--silent", action="store_true")
    parser.add_argument("--packed-audio", action="store_true", help="alternate silence, dual mono and stereo")
    parser.add_argument("--adapt", action="store_true")
    parser.add_argument("--android-config", action="store_true", help="send SPS/PPS separately, like Android")
    parser.add_argument("--verify-fit", action="store_true", help="check the centered pattern in emulator screenshots")
    parser.add_argument("--rotate", type=int, default=0, help="switch to portrait after N seconds")
    parser.add_argument("--apk", type=Path, default=ROOT / ".build/emulator/TvCast-TV.apk")
    parser.add_argument("--check-log", type=Path, help="check a saved run offline using its original options")
    options = parser.parse_args()
    if options.check_log:
        validate(options, options.check_log.read_text(encoding="utf-8-sig"))
        return
    if adb("emu", "avd", "name").splitlines()[0] != "TuvioCast":
        raise RuntimeError("TuvioCast emulator required")
    w, h = (1280, 720) if options.hd else (1920, 1080)
    frames = fixture(w, h)
    rotated = fixture(600, 1080) if options.rotate else None
    lighter = fixture(1280, 720) if options.adapt and not options.hd else None
    fallback = fixture(1280, 720, 30) if options.adapt else None
    print(f"{w}x{h} @ 60  seconds={options.seconds}  bursts={options.bursts}  jitter={options.jitter}"
          f"  adapt={options.adapt}  rotate={options.rotate}  repeat={options.repeat}"
          f"  android_config={options.android_config}  fit={options.verify_fit}"
          f"  packed={options.packed_audio}", flush=True)
    print(adb("install", "--no-streaming", "-r", options.apk), flush=True)
    port = int(adb("forward", "tcp:0", "tcp:8765"))
    try:
        with connect(port, w, h) as conn, ThreadPoolExecutor(max_workers=1) as executor:
            pid = adb("shell", "pidof", "com.neon.tvcast.receiver")
            replay(conn, frames, options, rotated, lighter, fallback, executor)
    finally:
        adb("forward", "--remove", f"tcp:{port}")
        time.sleep(0.5)
        if "pid" in locals():
            logs = adb("logcat", "-d", "--pid", pid, "-v", "brief", "-s",
                       "TvCast", "TvCastPerf", "AndroidRuntime:E")
            print(logs[-8000:])
    validate(options, logs)


def validate(options, logs):
    if "Playback failed" in logs or "FATAL EXCEPTION" in logs:
        raise RuntimeError("Decoder or app failed")
    # A load change can split an orientation into several formats. Even a mode
    # shorter than the five-second log window must have submitted frames.
    modes = list(re.finditer(r"Decoder .*? for (\d+)x(\d+)", logs))
    orientations = []
    counts = []
    for index, mode in enumerate(modes):
        end = modes[index+1].start() if index + 1 < len(modes) else len(logs)
        total = re.search(r"Mode frames=(\d+)", logs[mode.end():end])
        if not total or int(total[1]) == 0:
            raise RuntimeError(f"No video frames for mode {index+1}")
        counts.append(int(total[1]))
        portrait = int(mode[1]) < int(mode[2])
        if not orientations or orientations[-1] != portrait:
            orientations.append(portrait)
    turns = 0
    if options.rotate and options.rotate < options.seconds:
        turns = (options.seconds - 1) // options.rotate if options.repeat else 1
    if orientations != [bool(i % 2) for i in range(turns + 1)]:
        raise RuntimeError("Incorrect orientation sequence")
    if options.check_log and options.verify_fit:
        checks = re.findall(r"Verified (portrait|landscape) fit:", logs)
        if checks != ["portrait" if p else "landscape" for p in orientations[:3]]:
            raise RuntimeError("Missing screen checks")
    samples = re.findall(r"rendered=([\d.]+).*?lagMs=(\d+)", logs)
    if options.seconds >= 30:
        if len(samples) < 3:
            raise RuntimeError("Missing video output samples")
        tail = samples[-6:]
        lag = [int(x[1]) for x in tail]
        print(f"Last {len(tail)} windows: median rendered={median(float(x[0]) for x in tail):.1f}, "
              f"median lagMs={median(lag):.0f}, last lagMs={lag[-1]}")
        if median(lag) > 250 or lag[-1] > 500:
            raise RuntimeError("Playback did not catch up")
    print(f"Output to surface across the session: {sum(counts)/options.seconds:.1f} fps")
    if not options.silent:
        pcm = re.search(r"PCM ms=(\d+) droppedMs=(\d+) underruns=(\d+)", logs)
        if not pcm or int(pcm[1]) < options.seconds * 800:
            raise RuntimeError("Incomplete PCM output")
        counters = re.search(r"duringInput=(\d+) afterInput=(\d+)", logs)
        if counters:
            if int(counters[1]) + int(counters[2]) != int(pcm[3]):
                raise RuntimeError("Inconsistent underrun counters")
            print(f"PCM underruns during input: {counters[1]}, after last packet: {counters[2]}")
        if options.jitter and not options.bursts and int(pcm[2]) > options.seconds * 10:
            raise RuntimeError("More than 1% of PCM lost during short pauses")
        if options.packed_audio:
            size = re.search(r"PCM bytes=(\d+) wireBytes=(\d+)", logs)
            expected = sum((2, 960, 1920)[j % 3] * 100 for j in range(options.seconds))
            if not size or int(size[1]) != options.seconds * 192000 or int(size[2]) != expected:
                raise RuntimeError("Unexpected decoded or compressed audio length")
            print(f"PCM payload saved: {100*(1-expected/int(size[1])):.2f}%")


if __name__ == "__main__":
    main()
