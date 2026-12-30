"""
Works out a song's melody from its AI-separated vocal track, for the TV's pitch bars.

The singer's voice is decoded at 16 kHz, its pitch is measured every 20 ms (YIN, the same method the
box uses on the mics), and steady stretches are turned into notes: start time, length, and MIDI note
number (60 = middle C). The result is saved as melody.json next to the song:

  {"v": 1, "notes": [[start_s, length_s, midi], ...]}

Only numpy and ffmpeg are needed.
"""
import json
import os
import subprocess
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np

RATE = 16000
HOP = 320          # 20 ms
FRAME = 1024       # 64 ms window: room for two periods of an 80 Hz voice
FMIN, FMAX = 80.0, 1000.0
MAX_LAG = int(RATE / FMIN)                 # 200: longest period searched
MIN_LAG = int(RATE / FMAX)                 # 16: shortest period searched
W = FRAME - MAX_LAG                        # samples compared at every lag
SIZE = 1 << int(np.ceil(np.log2(FRAME + W)))
THRESH = 0.15
CHUNK = 512                                # frames per FFT batch (keeps the working set in cache)
WORKERS = min(8, os.cpu_count() or 1)      # numpy's FFT releases the GIL, so batches run in parallel
READ = 1 << 17                             # bytes per pipe read while streaming (~2 s of audio)
_LAGS = np.arange(MAX_LAG + 1)
_CMD = ["ffmpeg", "-v", "error", "-i", None, "-ac", "1", "-ar", str(RATE), "-f", "f32le", "-"]


def _cmd(path):
    cmd = list(_CMD)
    cmd[4] = str(path)
    return cmd


def decode(path):
    raw = subprocess.run(_cmd(path), check=True, capture_output=True).stdout
    return np.frombuffer(raw, dtype=np.float32)


def _cmnd(frames):
    """YIN cumulative-mean-normalised difference, lags 0..MAX_LAG, for mean-removed frames."""
    # d(tau) = sum (x[i] - x[i+tau])^2 over i < W, via FFT cross-correlation
    fa = np.fft.rfft(frames, SIZE)
    fb = np.fft.rfft(frames[:, :W], SIZE)
    corr = np.fft.irfft(fa * np.conj(fb), SIZE)[:, :MAX_LAG + 1]       # sum x[i]*x[i+tau]
    cs = np.empty((len(frames), FRAME + 1))
    cs[:, 0] = 0
    np.cumsum(frames ** 2, 1, out=cs[:, 1:])
    e0 = cs[:, W][:, None]                                              # sum x[i]^2, i < W
    e_tau = cs[:, W:W + MAX_LAG + 1] - cs[:, :MAX_LAG + 1]              # sum x[i+tau]^2
    d = np.maximum(e0 + e_tau - 2 * corr, 0)
    d[:, 0] = 0
    running = np.cumsum(d[:, 1:], 1)
    cmnd = np.ones_like(d)
    cmnd[:, 1:] = d[:, 1:] * _LAGS[1:] / np.maximum(running, 1e-12)
    return cmnd


def _pick(c):
    """Per cmnd row: midi of the first dip under THRESH (descended to its local minimum and
    refined by a parabola), or nan."""
    m = len(c)
    below = c[:, MIN_LAG:MAX_LAG] < THRESH
    has = below.any(1)
    t0 = below.argmax(1) + MIN_LAG
    # walk down while c[t+1] < c[t] (and t+1 < MAX_LAG): stop at the first t >= t0 where that fails
    stop = np.empty((m, MAX_LAG), bool)
    np.less(c[:, 1:MAX_LAG], c[:, :MAX_LAG - 1], out=stop[:, :-1])
    np.logical_not(stop[:, :-1], out=stop[:, :-1])
    stop[:, -1] = True
    stop &= _LAGS[None, :MAX_LAG] >= t0[:, None]
    t = stop.argmax(1)
    r = np.arange(m)
    a, b, cc = c[r, t - 1], c[r, t], c[r, t + 1]
    den = a - 2 * b + cc
    with np.errstate(divide="ignore", invalid="ignore"):
        shift = np.where(den != 0, 0.5 * (a - cc) / den, 0.0)
        f = RATE / (t + shift)
    ok = has & (f >= FMIN) & (f <= FMAX)
    midi = np.full(m, np.nan)
    midi[ok] = 69 + 12 * np.log2(f[ok] / 440.0)
    return midi


def _frames(x):
    """Mean-removed 64 ms frames every 20 ms (complete frames only)."""
    n = 1 + (len(x) - FRAME) // HOP
    frames = np.lib.stride_tricks.sliding_window_view(x, FRAME)[::HOP][:n].astype(np.float64)
    frames -= frames.mean(1, keepdims=True)
    return frames


def _segment(x, floor=0.0):
    """(rms, midi) for every complete frame of x; pitch is only worked out where rms > floor."""
    frames = _frames(x)
    rms = np.sqrt((frames ** 2).mean(1))
    midi = np.full(len(frames), np.nan)
    sel = np.nonzero(rms > floor)[0]
    for i in range(0, len(sel), CHUNK):
        ix = sel[i:i + CHUNK]
        midi[ix] = _pick(_cmnd(frames[ix]))
    return rms, midi


def _finish(rms, midi):
    """Keeps pitch only on frames loud enough to be singing."""
    loud = rms > max(1e-4, np.percentile(rms, 60) * 0.25)
    midi[~loud] = np.nan
    return midi, rms


def pitch_track(x):
    """Per 20 ms frame: (midi or nan, loudness rms)."""
    n = 1 + max(0, (len(x) - FRAME) // HOP)
    if n <= 1:
        return np.full(0, np.nan), np.zeros(0)
    # rms alone decides loudness, so frames are split into batches and pitched in parallel
    step = CHUNK * 2
    parts = [x[s * HOP:(min(s + step, n) - 1) * HOP + FRAME] for s in range(0, n, step)]
    with ThreadPoolExecutor(WORKERS) as ex:
        res = list(ex.map(lambda seg: _segment(seg, 1e-4), parts))
    return _finish(np.concatenate([r for r, _ in res]), np.concatenate([m for _, m in res]))


def _stream_pitch(path):
    """decode() + pitch_track() overlapped: frames are pitched on worker threads while ffmpeg is
    still decoding. Pitch is worked out for every frame above the 1e-4 rms floor (the loudness
    cut can only be known at the end, and is never below that), then trimmed by _finish()."""
    proc = subprocess.Popen(_cmd(path), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    futs, pend, tail = [], b"", np.zeros(0, np.float32)
    with ThreadPoolExecutor(WORKERS) as ex:
        while True:
            raw = proc.stdout.read(READ)
            if raw:
                raw = pend + raw
                cut = len(raw) - len(raw) % 4
                pend = raw[cut:]
                tail = np.concatenate([tail, np.frombuffer(raw[:cut], np.float32)])
            if len(tail) >= FRAME:
                k = 1 + (len(tail) - FRAME) // HOP           # complete frames in hand
                futs.append(ex.submit(_segment, tail[:(k - 1) * HOP + FRAME], 1e-4))
                tail = tail[k * HOP:]
            if not raw:
                break
        err = proc.stderr.read()
        if proc.wait():
            raise subprocess.CalledProcessError(proc.returncode, proc.args, stderr=err)
        res = [f.result() for f in futs]
    if sum(len(r) for r, _ in res) <= 1:
        return np.full(0, np.nan), np.zeros(0)
    return _finish(np.concatenate([r for r, _ in res]), np.concatenate([m for _, m in res]))


def _median5(midi):
    """5-frame median over voiced frames, applied to each voiced frame with >= 3 voiced in its window."""
    n = len(midi)
    pad = np.full(n + 4, np.nan)
    pad[2:n + 2] = midi
    win = np.lib.stride_tricks.sliding_window_view(pad, 5)
    srt = np.sort(win, 1)                                  # nans sort last
    k = 5 - np.isnan(win).sum(1)                           # voiced frames in the window
    r = np.arange(n)
    lo, hi = srt[r, np.maximum(k - 1, 0) // 2], srt[r, np.minimum(k // 2, 4)]
    med = np.where(k % 2 == 1, hi, (lo + hi) / 2)
    m = midi.copy()
    use = ~np.isnan(midi) & (k >= 3)
    m[use] = med[use]
    return m


def _median(v):
    """np.median of a short list, without the array round trip."""
    s = sorted(v)
    k = len(s)
    return s[k // 2] if k % 2 else (s[k // 2 - 1] + s[k // 2]) / 2


def to_notes(midi, min_len=0.12, join_gap=0.06):
    """Groups steady frames into notes rounded to the nearest semitone."""
    dt = HOP / RATE
    # smooth out one-frame glitches (octave jumps, breath noise) with a 5-frame median over voiced frames
    m = _median5(midi)
    notes, start, vals = [], None, []

    def close(end):
        if start is not None and (end - start) * dt >= min_len:
            notes.append([start * dt, (end - start) * dt, int(round(float(np.median(vals))))])

    for i, v in enumerate(m.tolist()):
        if v != v:                                                      # nan
            close(i); start, vals = None, []
            continue
        if start is not None and abs(v - _median(vals[-8:])) > 0.7:     # moved to another note
            close(i); start, vals = None, []
        if start is None:
            start = i
        vals.append(v)
    close(len(m))
    # join a note to the previous one when it's the same pitch after a tiny gap (consonants, vibrato dips)
    out = []
    for n in notes:
        if out and out[-1][2] == n[2] and n[0] - (out[-1][0] + out[-1][1]) <= join_gap:
            out[-1][1] = n[0] + n[1] - out[-1][0]
        else:
            out.append(n)
    return [[round(s, 2), round(d, 2), p] for s, d, p in out]


def extract(vocals_path):
    midi, _ = _stream_pitch(vocals_path)
    notes = to_notes(midi)
    return {"v": 1, "notes": notes}


def write(vocals_path, out_path):
    mel = extract(vocals_path)
    Path(out_path).write_text(json.dumps(mel, separators=(",", ":")))
    return len(mel["notes"])


if __name__ == "__main__":
    import sys
    for p in sys.argv[1:]:
        mel = extract(p)
        ns = mel["notes"]
        print(p, len(ns), "notes", f"range {min(n[2] for n in ns)}-{max(n[2] for n in ns)}" if ns else "")
