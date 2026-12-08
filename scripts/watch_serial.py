"""Helpers for the watch's serial console (T15): open the port without
resetting the watch, read log lines, and turn a screen dump into a PNG."""
import base64
import struct
import time
import zlib

import serial

PORT = "/dev/watch"


def open_port(port=PORT, baud=115200):
    s = serial.Serial()
    s.port = port
    s.baudrate = baud
    s.timeout = 0.1
    # The auto-reset circuit pulls EN low only while RTS is asserted and DTR
    # isn't. The kernel asserts both on open, and pyserial would then drop DTR
    # first (a reset). Keeping both asserted leaves the watch running.
    s.dtr = True
    s.rts = True
    s.open()
    return s


def read_line(s, deadline):
    """Returns one decoded line, or None when the deadline passes."""
    buf = b""
    while time.monotonic() < deadline:
        c = s.read(1)
        if not c:
            continue
        if c == b"\n":
            return buf.decode("utf-8", "replace").rstrip("\r")
        buf += c
    return None


def wait_for(s, predicate, timeout, echo=None):
    """Reads lines until predicate(line) is true. Returns the line or None."""
    deadline = time.monotonic() + timeout
    while True:
        line = read_line(s, deadline)
        if line is None:
            return None
        if echo:
            echo(line)
        if predicate(line):
            return line


def screenshot(s, path, scale=2, timeout=30):
    """Asks the watch for its screen (serial 's') and writes a PNG."""
    s.reset_input_buffer()
    return capture_screenshot(s.write, lambda deadline: read_line(s, deadline), path, scale, timeout)


def capture_screenshot(write, next_line, path, scale=2, timeout=30):
    """Same as screenshot(), over any line source: next_line(deadline) returns
    a line or None. Lines before the dump are skipped."""
    write(b"s\n")
    deadline = time.monotonic() + timeout
    while True:
        head = next_line(deadline)
        if head is None:
            raise RuntimeError("the watch did not start a screen dump")
        if head.startswith("#SHOT "):
            break
    _, w, h, fmt, n = head.split()
    w, h, n = int(w), int(h), int(n)
    assert fmt in ("rgb332", "rgb332-rle"), fmt
    b64 = []
    while True:
        line = next_line(deadline)
        if line is None:
            raise RuntimeError("screen dump timed out")
        if line == "#END":
            break
        b64.append(line.strip())
    data = base64.b64decode("".join(b64))
    if fmt == "rgb332-rle":
        px = bytearray()
        for i in range(0, len(data) - 1, 2):
            px += bytes([data[i + 1]]) * data[i]
        px = bytes(px)
    else:
        px = data[:n]
    if len(px) != w * h:
        raise RuntimeError(f"screen dump has {len(px)} pixels, expected {w * h}")
    write_png(path, px, w, h, scale)
    return path


def rgb332(v):
    return ((v >> 5) & 7) * 255 // 7, ((v >> 2) & 7) * 255 // 7, (v & 3) * 255 // 3


def write_png(path, px, w, h, scale):
    lut = [bytes(rgb332(v)) for v in range(256)]
    rows = []
    for y in range(h):
        row = b"".join(lut[px[y * w + x]] * scale for x in range(w))
        rows.extend([b"\x00" + row] * scale)
    raw = b"".join(rows)

    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))

    with open(path, "wb") as f:
        f.write(b"\x89PNG\r\n\x1a\n")
        f.write(chunk(b"IHDR", struct.pack(">IIBBBBB", w * scale, h * scale, 8, 2, 0, 0, 0)))
        f.write(chunk(b"IDAT", zlib.compress(raw, 9)))
        f.write(chunk(b"IEND", b""))
