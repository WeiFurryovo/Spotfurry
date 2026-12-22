#!/usr/bin/env python3
"""Render two original quiet 24-second study loops as Ogg Vorbis via libsndfile."""
import ctypes as c
import math
from pathlib import Path

RATE = 24000
SECONDS = 24
TRACKS = {
    'local_morning': (60, 64, 67, 74, 72, 69, 67, 64, 62, 65, 69, 72, 74, 71, 67, 62),
    'local_night': (57, 60, 64, 67, 64, 60, 55, 59, 53, 57, 60, 65, 64, 62, 57, 52),
}


class Info(c.Structure):
    _fields_ = [('frames', c.c_int64)] + [(key, c.c_int) for key in
        ['samplerate', 'channels', 'format', 'sections', 'seekable']]


sf = c.CDLL('libsndfile.so.1')
sf.sf_open.argtypes = [c.c_char_p, c.c_int, c.POINTER(Info)]
sf.sf_open.restype = c.c_void_p
sf.sf_close.argtypes = [c.c_void_p]
for op in (sf.sf_writef_float, sf.sf_readf_float):
    op.argtypes = [c.c_void_p, c.POINTER(c.c_float), c.c_int64]
    op.restype = c.c_int64


def render(name, notes):
    dst = Path(__file__).resolve().parents[1] / 'app/src/main/res/raw' / f'{name}.ogg'
    dst.parent.mkdir(exist_ok=True, parents=True)
    size = RATE * SECONDS
    samples = (c.c_float * size)()
    for i in range(32):
        start = i * RATE * 3 // 4
        omega = 2 * math.pi * 440 * 2 ** ((notes[i % len(notes)] - 69) / 12)
        for j in range(min(RATE * 2, size - start)):
            t = j / RATE
            env = (1 - math.exp(-65 * t)) * math.exp(-2.7 * t)
            fade = min(1, (size - start - j) / (RATE / 3))
            samples[start + j] += 0.14 * fade * env * (math.sin(omega * t) + 0.23 * math.sin(omega * t * 2.001))
    info = Info(0, RATE, 1, 0x200060, 0, 0)  # SF_FORMAT_OGG | SF_FORMAT_VORBIS
    handle = sf.sf_open(bytes(dst), 0x20, c.byref(info))
    if not handle:
        raise RuntimeError('libsndfile cannot write Vorbis')
    written = sf.sf_writef_float(handle, samples, size)
    result = sf.sf_close(handle)
    assert result == 0 and written == size
    info = Info()
    handle = sf.sf_open(bytes(dst), 0x10, c.byref(info))
    assert handle and info.frames == size and info.samplerate == RATE and info.channels == 1
    count = sf.sf_readf_float(handle, samples, size)
    sf.sf_close(handle)
    peak = max(map(abs, samples))
    assert count == size and 0.04 < peak < 0.3
    print(name, info.frames, 'frames; peak', round(peak, 3))


if __name__ == '__main__':
    for key, melody in TRACKS.items():
        render(key, melody)
