#!/usr/bin/env python3
"""
Add songs to Bchu's Karaoke "My Songs" on the Popsical box.

For each song this Mac:
  1. gets the song: a YouTube link (downloaded with yt-dlp) or a music/video file you have,
  2. splits it with Demucs (Meta's AI) into the backing music and the vocals,
  3. finds time-synced lyrics on LRCLIB (free, no account), if there are any, and works out the
     sung melody from the vocals (melody.json) for the TV's pitch bars,
  4. converts everything to small files the box plays well (AAC audio, 720p H.264 video),
  5. copies the song to the box over Wi-Fi. The box keeps it and plays it on its own after that.

A copy of every processed song is kept in songs-processed/ so it can be re-sent without
redoing the AI step (for example after a factory reset, or to a USB drive).

Usage:
  python3 tools/add_song.py "https://www.youtube.com/watch?v=..."     add one song (more links/files OK)
  python3 tools/add_song.py --file tools/queue.txt                     add every link in a list (one per line)
  python3 tools/add_song.py "https://www.youtube.com/playlist?list=..." add a whole YouTube playlist
  python3 tools/add_song.py ~/Music/song.mp3 --title "Title" --artist "Artist"
  python3 tools/add_song.py --box 192.168.0.112                        set the box's address (remembered)
  python3 tools/add_song.py --list                                     songs on the box
  python3 tools/add_song.py --delete <song-id>                         remove a song from the box
  python3 tools/add_song.py --resend <song-id>                         re-send a processed song
  python3 tools/add_song.py --melody                                   add pitch-bar melodies to songs that lack them

Tips: lyric videos ("... (Lyrics)") work best: the AI removes the singer, and the words are already
on screen. Plain audio or music videos work too: the TV then shows the synced lyrics itself.
YouTube's terms don't allow downloading most videos; music you own is always fine.

Queues: songs already on the box are skipped, a song that fails doesn't stop the rest, and with
--file each finished link is ticked off in the file, so running it again carries on where it stopped.

Run tools/setup_mac.sh once first.
"""
import argparse
import hashlib
import http.client
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import melody  # noqa: E402  (tools/melody.py)

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
VENV_PY = HERE / ".venv" / "bin" / "python"
PROCESSED = ROOT / "songs-processed"
BOX_FILE = HERE / "box.txt"
DEFAULT_BOX = "192.168.0.112:8080"
UPLOAD_ORDER = ["thumb.jpg", "lyrics.lrc", "melody.json", "music.m4a", "vocals.m4a", "video.mp4", "meta.json"]  # meta.json last = finished

# Re-run inside tools/.venv, where Demucs lives.
if VENV_PY.exists() and not os.environ.get("KARAOKE_IN_VENV"):
    os.environ["KARAOKE_IN_VENV"] = "1"
    os.execv(str(VENV_PY), [str(VENV_PY), str(Path(__file__).resolve()), *sys.argv[1:]])


def say(msg):
    print(msg, flush=True)


def need(tool):
    if not shutil.which(tool):
        sys.exit(f"'{tool}' isn't installed. Run tools/setup_mac.sh first.")


def run(cmd, quiet=True):
    r = subprocess.run(cmd, capture_output=quiet, text=True)
    if r.returncode != 0:
        detail = (r.stderr or r.stdout or "").strip().splitlines()[-8:] if quiet else []
        sys.exit("Command failed: " + " ".join(cmd[:3]) + " ...\n" + "\n".join(detail))
    return r.stdout if quiet else ""


def probe(path):
    out = run(["ffprobe", "-v", "error", "-print_format", "json", "-show_format", "-show_streams", str(path)])
    return json.loads(out)


# ---------------------------------------------------------------- box connection
def box_addr(arg=None):
    if arg:
        addr = arg if ":" in arg else arg + ":8080"
        BOX_FILE.write_text(addr + "\n")
        return addr
    if BOX_FILE.exists():
        return BOX_FILE.read_text().strip()
    return DEFAULT_BOX


def box_get(box, path):
    with urllib.request.urlopen(f"http://{box}{path}", timeout=10) as r:
        return json.loads(r.read().decode())


def check_box(box):
    try:
        st = box_get(box, "/api/lib/storage")
    except Exception as e:
        sys.exit(f"Can't reach the box at {box} ({e}).\n"
                 "Is Bchu's Karaoke open on the TV, and is this Mac on the same Wi-Fi? "
                 "The address is under the TV's Phone tab; set it with --box <ip>.")
    if not st:
        sys.exit("The box answered but has no storage for songs. Is this the newest version of the app?")
    return st


class Progress:
    """File wrapper that prints upload progress as http.client reads it."""
    def __init__(self, f, size, label):
        self.f, self.size, self.label, self.sent, self.last = f, size, label, 0, 0

    def read(self, n=-1):
        b = self.f.read(n)
        self.sent += len(b)
        now = time.time()
        if now - self.last > 0.5 or self.sent == self.size:
            self.last = now
            pct = 100 * self.sent // max(1, self.size)
            print(f"\r    {self.label}: {pct}% of {self.size / 1048576:.1f} MB", end="", flush=True)
        return b


def upload_one(box, song_id, path):
    host, port = box.split(":")
    conn = http.client.HTTPConnection(host, int(port), timeout=60)
    q = urllib.parse.urlencode({"song": song_id, "name": path.name})
    conn.request("PUT", f"/api/lib/put?{q}", body=path.read_bytes(), headers={"Content-Type": "application/octet-stream"})
    resp = json.loads(conn.getresponse().read().decode() or "{}")
    conn.close()
    if not resp.get("ok"):
        say(f"  the box refused {path.name}: {resp.get('error', 'unknown error')}")


def upload(box, song_id, folder):
    host, port = box.split(":")
    for name in UPLOAD_ORDER:
        p = folder / name
        if not p.exists():
            continue
        size = p.stat().st_size
        conn = http.client.HTTPConnection(host, int(port), timeout=120)
        with open(p, "rb") as f:
            q = urllib.parse.urlencode({"song": song_id, "name": name})
            conn.request("PUT", f"/api/lib/put?{q}", body=Progress(f, size, name),
                         headers={"Content-Length": str(size), "Content-Type": "application/octet-stream"})
            resp = json.loads(conn.getresponse().read().decode() or "{}")
        print()
        if not resp.get("ok"):
            sys.exit(f"The box refused {name}: {resp.get('error', 'unknown error')}")
        conn.close()


# ---------------------------------------------------------------- getting the song
JUNK = re.compile(r"\s*[\(\[][^\)\]]*(official|lyric|video|audio|visuali[sz]er|hd|4k|remaster|mv|karaoke)[^\)\]]*[\)\]]", re.I)


def clean(s):
    return re.sub(r"\s+", " ", JUNK.sub("", s or "")).strip(" -|")


def fetch(source, work, args):
    """Returns (media file, title, artist, thumbnail or None, source label, original title)."""
    if re.match(r"https?://", source):
        need("yt-dlp")
        say("  downloading…")
        info = json.loads(run(["yt-dlp", "-J", "--no-playlist", source]))
        run(["yt-dlp", "--no-playlist", "-q", "--no-warnings",
             "-f", "bv*[height<=720][vcodec^=avc1]+ba[ext=m4a]/bv*[height<=720]+ba/b[height<=720]/b",
             "--merge-output-format", "mp4", "--write-thumbnail", "--convert-thumbnails", "jpg",
             "-o", str(work / "source.%(ext)s"), "-o", "thumbnail:" + str(work / "cover.%(ext)s"), source])
        media = next((p for p in work.glob("source.*") if p.suffix != ".jpg"), None)
        if not media:
            sys.exit("Download failed.")
        title = info.get("track") or info.get("title") or "Untitled"
        artist = info.get("artist") or ""
        if not info.get("track") and " - " in title:
            artist, title = title.split(" - ", 1)
        if not artist:
            artist = re.sub(r"\s*(- Topic|VEVO|Official)$", "", info.get("uploader") or "", flags=re.I)
        cover = work / "cover.jpg"
        return media, clean(title), clean(artist), cover if cover.exists() else None, source, info.get("title") or ""
    p = Path(source).expanduser()
    if not p.exists():
        sys.exit(f"No such file: {p}")
    tags = {k.lower(): v for k, v in probe(p).get("format", {}).get("tags", {}).items()}
    title = tags.get("title") or p.stem
    artist = tags.get("artist") or ""
    if not artist and " - " in title:
        artist, title = title.split(" - ", 1)
    return p, clean(title), clean(artist), None, p.name, tags.get("title") or p.stem


# ---------------------------------------------------------------- AI vocal separation
def _mps_long_conv_fix():
    """MPS refuses 1-D convolutions whose output is wider than 65536 samples ("Output channels > 65536
    not supported"), which htdemucs's first/last time-branch layers produce. Run just those convolutions in
    time chunks on the GPU instead; each chunk reads its own receptive field, so the result is exact."""
    import torch
    import torch.nn as nn
    import torch.nn.functional as F
    if getattr(nn.Conv1d, "_karaoke_chunked", False):
        return
    CH = 32768
    conv_fwd, convt_fwd = nn.Conv1d.forward, nn.ConvTranspose1d.forward

    def conv(self, x):
        if x.device.type != "mps" or self.padding_mode != "zeros" or isinstance(self.padding, str):
            return conv_fwd(self, x)
        k, s, d, p = self.kernel_size[0], self.stride[0], self.dilation[0], self.padding[0]
        n = (x.shape[-1] + 2 * p - d * (k - 1) - 1) // s + 1
        if n <= CH:
            return conv_fwd(self, x)
        xp = F.pad(x, (p, p))
        return torch.cat([F.conv1d(xp[..., a * s:(min(n, a + CH) - 1) * s + d * (k - 1) + 1],
                                   self.weight, self.bias, s, 0, d, self.groups) for a in range(0, n, CH)], -1)

    def convt(self, x, output_size=None):
        if x.device.type != "mps" or output_size is not None:
            return convt_fwd(self, x, output_size)
        k, s, d, p, op = self.kernel_size[0], self.stride[0], self.dilation[0], self.padding[0], self.output_padding[0]
        L = x.shape[-1]
        n = (L - 1) * s + d * (k - 1) + 1 + op
        if n <= CH:
            return convt_fwd(self, x)
        out = x.new_zeros(x.shape[0], self.out_channels, n)
        step = CH // s
        for a in range(0, L, step):   # overlap-add each chunk's output
            y = F.conv_transpose1d(x[..., a:min(L, a + step)], self.weight, None, s, 0, 0, self.groups, d)
            out[..., a * s:a * s + y.shape[-1]] += y
        if self.bias is not None:
            out = out + self.bias[:, None]
        return out[..., p:n - p] if p else out

    nn.Conv1d.forward, nn.ConvTranspose1d.forward = conv, convt
    nn.Conv1d._karaoke_chunked = True


def separate(wav_in, out_dir):
    try:
        import numpy as np
        import soundfile as sf
        import torch
        from demucs.apply import apply_model
        from demucs.pretrained import get_model
    except ImportError:
        sys.exit("Demucs isn't installed. Run tools/setup_mac.sh first.")
    model = get_model("htdemucs")
    model.eval()
    data, sr = sf.read(str(wav_in), dtype="float32", always_2d=True)
    wav = torch.from_numpy(np.ascontiguousarray(data.T))
    ref = wav.mean(0)
    mean, std = ref.mean(), ref.std() + 1e-8
    x = ((wav - mean) / std)[None]
    # Mac GPU (MPS) first: ~12 s for a 4-minute song vs ~85 s on the CPU, same output (max diff 3e-5).
    # The CPU is the fallback, at 4 threads (faster than torch's default 8 on M-series: 59 s vs 85 s).
    sources = None
    if torch.backends.mps.is_available():
        try:
            _mps_long_conv_fix()
            with torch.no_grad():
                sources = apply_model(model, x, device="mps", shifts=1, split=True, overlap=0.25, progress=False)[0].cpu()
        except Exception as e:
            say(f"  (GPU separation failed, using the CPU: {e})")
            sources = None
    if sources is None:
        torch.set_num_threads(min(4, torch.get_num_threads()))
        with torch.no_grad():
            sources = apply_model(model.cpu(), x, device="cpu", shifts=1, split=True, overlap=0.25, progress=False)[0]
    sources = sources * std + mean
    vi = model.sources.index("vocals")
    vocals = sources[vi]
    music = sources.sum(0) - vocals
    sf.write(str(out_dir / "vocals.wav"), vocals.numpy().T, sr)
    sf.write(str(out_dir / "music.wav"), music.numpy().T, sr)


# ---------------------------------------------------------------- lyrics
def lyrics(artist, title, duration):
    ua = {"User-Agent": "BchusKaraoke/1.0 (home karaoke box)"}

    def get(url):
        req = urllib.request.Request(url, headers=ua)
        with urllib.request.urlopen(req, timeout=15) as r:
            return json.loads(r.read().decode())
    try:
        q = urllib.parse.urlencode({"artist_name": artist, "track_name": title, "duration": round(duration)})
        hit = get("https://lrclib.net/api/get?" + q)
        if hit.get("syncedLyrics"):
            return hit["syncedLyrics"]
    except Exception:
        pass
    try:
        hits = get("https://lrclib.net/api/search?" + urllib.parse.urlencode({"q": f"{artist} {title}".strip()}))
        for h in hits:
            if h.get("syncedLyrics") and abs((h.get("duration") or 0) - duration) < 8:
                return h["syncedLyrics"]
    except Exception:
        pass
    return None


# ---------------------------------------------------------------- one song, start to finish
def slug(s):
    return re.sub(r"[^a-z0-9]+", "-", s.lower()).strip("-")[:50] or "song"


def process(source, args):
    need("ffmpeg"); need("ffprobe")
    with tempfile.TemporaryDirectory(prefix="karaoke-") as tmp:
        work = Path(tmp)
        media, title, artist, cover, label, raw_title = fetch(source, work, args)
        title = args.title or title
        artist = args.artist if args.artist is not None else artist
        song_id = slug(f"{artist} {title}") + "-" + hashlib.sha1(label.encode()).hexdigest()[:6]
        out = PROCESSED / song_id
        out.mkdir(parents=True, exist_ok=True)
        say(f"  song: {title}" + (f" · {artist}" if artist else "") + f"  [{song_id}]")

        info = probe(media)
        streams = info.get("streams", [])
        v = next((s for s in streams if s.get("codec_type") == "video" and s.get("disposition", {}).get("attached_pic") != 1), None)
        a = next((s for s in streams if s.get("codec_type") == "audio"), None)
        if not a:
            sys.exit("That file has no sound.")
        duration = float(info.get("format", {}).get("duration") or a.get("duration") or 0)

        # line the audio up with the picture if the file starts them at different times
        af = []
        if v:
            off = float(a.get("start_time") or 0) - float(v.get("start_time") or 0)
            if off > 0.01:
                af = ["-af", f"adelay={round(off * 1000)}:all=1"]
            elif off < -0.01:
                af = ["-af", f"atrim=start={-off},asetpts=PTS-STARTPTS"]
        wav = work / "full.wav"
        say("  preparing audio…")
        run(["ffmpeg", "-y", "-v", "error", "-i", str(media), "-map", f"0:{a['index']}", "-ac", "2", "-ar", "44100", *af, str(wav)])

        # The video and thumbnail don't depend on the AI step: encode them on CPU threads while
        # Demucs runs on the GPU, and encode both audio stems at once (ffmpeg's AAC is single-threaded).
        pool = ThreadPoolExecutor(max_workers=4)
        side = []
        if v and not args.no_video:
            say("  converting video to 720p (alongside the AI step)…")
            side.append(pool.submit(run, ["ffmpeg", "-y", "-v", "error", "-i", str(media), "-map", f"0:{v['index']}", "-an",
                 "-vf", "scale=-2:'min(720,ih)',fps=30", "-c:v", "libx264", "-preset", "veryfast", "-crf", "24",
                 "-profile:v", "high", "-level", "4.0", "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                 str(out / "video.mp4")]))
        if cover:
            side.append(pool.submit(run, ["ffmpeg", "-y", "-v", "error", "-i", str(cover), "-vf", "scale=480:-2", str(out / "thumb.jpg")]))
        elif v:
            side.append(pool.submit(run, ["ffmpeg", "-y", "-v", "error", "-ss", str(duration * 0.3), "-i", str(media), "-map", f"0:{v['index']}",
                 "-frames:v", "1", "-vf", "scale=480:-2", str(out / "thumb.jpg")]))

        lrc_job = None if args.no_lyrics else pool.submit(lyrics, artist, title, duration)   # network, overlaps too

        say("  separating vocals with AI…")
        t0 = time.time()
        separate(wav, work)
        say(f"  separated in {time.time() - t0:.0f} s")
        side += [pool.submit(run, ["ffmpeg", "-y", "-v", "error", "-i", str(work / f"{stem}.wav"), "-c:a", "aac", "-b:a", "192k",
                 "-ar", "44100", "-ac", "2", str(out / f"{stem}.m4a")]) for stem in ("music", "vocals")]
        try:
            say(f"  pitch bars: {melody.write(work / 'vocals.wav', out / 'melody.json')} melody notes")
        except Exception as e:   # the song still works without pitch bars
            say(f"  pitch bars skipped ({e})")
        for f in side:
            f.result()   # re-raises a failed encode (run() exits with the ffmpeg error)
        pool.shutdown()

        lrc = lrc_job.result() if lrc_job else None
        if lrc:
            (out / "lyrics.lrc").write_text(lrc)
            say("  found synced lyrics")
        else:
            say("  no synced lyrics found" if not args.no_lyrics else "  lyrics skipped")

        on_screen = bool(v) and not args.no_video and bool(re.search(r"lyric|karaoke", raw_title, re.I))
        meta = {"title": title, "artist": artist, "duration": round(duration, 2), "source": label,
                "added": int(time.time() * 1000), "videoHasLyrics": args.video_has_lyrics or on_screen, "version": 1}
        (out / "meta.json").write_text(json.dumps(meta, indent=1))
    return song_id, out


# ---------------------------------------------------------------- queues
def canonical(src):
    """One spelling per YouTube video (youtu.be, &t=, &list=... all become watch?v=ID), so duplicates are spotted."""
    m = re.search(r"(?:youtu\.be/|[?&]v=|/shorts/|/live/)([A-Za-z0-9_-]{11})", src)
    return f"https://www.youtube.com/watch?v={m.group(1)}" if m and re.match(r"https?://", src) else src


def expand(src):
    """A playlist link becomes all of its videos; anything else stays as it is."""
    if re.match(r"https?://", src) and "list=" in src and not re.search(r"[?&]v=|youtu\.be/", src):
        need("yt-dlp")
        say(f"  reading playlist {src} …")
        info = json.loads(run(["yt-dlp", "-J", "--flat-playlist", src]))
        urls = [f"https://www.youtube.com/watch?v={e['id']}" for e in info.get("entries") or [] if e.get("id")]
        say(f"  {len(urls)} song(s) in “{info.get('title', 'playlist')}”")
        return urls
    return [src]


def read_queue(path):
    """Links from a queue file: one per line; blank lines and # comments are ignored."""
    p = Path(path).expanduser()
    if not p.exists():
        sys.exit(f"No such file: {p}")
    return [ln.strip() for ln in p.read_text().splitlines() if ln.strip() and not ln.strip().startswith("#")]


def tick_off(path, src, note):
    """Comments out a finished link in the queue file, so the next run skips it."""
    p = Path(path).expanduser()
    lines = p.read_text().splitlines()
    for i, ln in enumerate(lines):
        if ln.strip() == src:
            lines[i] = f"# ✓ {note}  {src}"
            break
    p.write_text("\n".join(lines) + "\n")


def main():
    ap = argparse.ArgumentParser(description="Add songs to Bchu's Karaoke My Songs (AI vocal split, stored on the box).")
    ap.add_argument("sources", nargs="*", help="YouTube links, playlist links or music/video files")
    ap.add_argument("--file", "-f", help="a text file of links/files, one per line (finished ones get ticked off)")
    ap.add_argument("--box", help="the box's IP address (remembered for next time)")
    ap.add_argument("--title"); ap.add_argument("--artist")
    ap.add_argument("--no-video", action="store_true", help="keep only the audio (the TV shows lyrics on black)")
    ap.add_argument("--no-lyrics", action="store_true")
    ap.add_argument("--video-has-lyrics", action="store_true", help="the video already shows the words, so the TV won't add its own")
    ap.add_argument("--only-prepare", action="store_true", help="process but don't send to the box")
    ap.add_argument("--list", action="store_true"); ap.add_argument("--delete"); ap.add_argument("--resend")
    ap.add_argument("--melody", action="store_true", help="work out pitch-bar melodies for processed songs that lack one and send them to the box")
    args = ap.parse_args()
    box = box_addr(args.box)

    if args.list:
        songs = box_get(box, "/api/lib/list")
        for s in songs:
            print(f"{s['id']:<60} {s.get('title', '')} · {s.get('artist', '')} ({s.get('mb', 0)} MB{', USB' if s.get('usb') else ''})")
        print(f"{len(songs)} song(s). Storage: " + ", ".join(f"{d['name']} {d['freeMb'] / 1024:.1f} GB free" for d in box_get(box, "/api/lib/storage")))
        return
    if args.delete:
        print(box_get(box, "/api/lib/delete?" + urllib.parse.urlencode({"song": args.delete})))
        return
    if args.resend:
        folder = PROCESSED / args.resend
        if not (folder / "meta.json").exists():
            sys.exit(f"No processed song called {args.resend} in {PROCESSED}")
        check_box(box)
        upload(box, args.resend, folder)
        say("Sent.")
        return
    if args.melody:
        st = None if args.only_prepare else check_box(box)
        on_box = set() if args.only_prepare else {s["id"] for s in box_get(box, "/api/lib/list")}
        for folder in sorted(p for p in PROCESSED.iterdir() if (p / "meta.json").exists()):
            mel = folder / "melody.json"
            if not mel.exists():
                if not (folder / "vocals.m4a").exists():
                    say(f"  {folder.name}: no vocals track, skipped"); continue
                say(f"  {folder.name}: {melody.write(folder / 'vocals.m4a', mel)} notes")
            if folder.name in on_box:
                upload_one(box, folder.name, mel)
        say("Done. Pitch bars show from the next time each song is played.")
        return
    queue = list(args.sources) + (read_queue(args.file) if args.file else [])
    if not queue:
        ap.print_help(); return
    on_box = set()
    if not args.only_prepare:
        st = check_box(box)
        say(f"Box {box}: " + ", ".join(f"{d['name']} {d['freeMb'] / 1024:.1f} GB free" for d in st))
        on_box = {canonical(s.get("source", "")) for s in box_get(box, "/api/lib/list")}

    # expand playlists, normalise links, drop repeats and songs that are already on the box
    todo, seen, skipped, playlists = [], set(), [], []
    for entry in queue:
        found = expand(entry)
        single = len(found) == 1 and found[0] == entry   # a plain link (not a playlist): its line can be ticked off
        if not single:
            playlists.append(entry)
        for src in found:
            key = canonical(src)
            label = key if re.match(r"https?://", key) else Path(key).expanduser().name
            if key in seen:
                if args.file and single:
                    tick_off(args.file, entry, "listed twice")
                continue
            seen.add(key)
            if label in on_box or key in on_box:
                skipped.append(src)
                if args.file and single:
                    tick_off(args.file, entry, "already on the box")
                continue
            todo.append((entry, key, single))
    if skipped:
        say(f"Skipping {len(skipped)} song(s) already on the box.")
    if not todo:
        if args.file:
            for pl in playlists:
                tick_off(args.file, pl, "playlist done")
        say("Nothing new to add."); return
    say(f"{len(todo)} song(s) to add. Roughly {len(todo) * 3} minutes; you can leave it running.\n")

    added, failed, t_start, stopped = [], [], time.time(), False
    for i, (entry, src, single) in enumerate(todo, 1):
        say(f"[{i}/{len(todo)}] {src}")
        try:
            song_id, folder = process(src, args)
            title = json.loads((folder / "meta.json").read_text()).get("title", song_id)
            if args.only_prepare:
                say(f"  ready in {folder}")
            else:
                say("  sending to the box…")
                upload(box, song_id, folder)
                say("  ✓ on the box")
            added.append(title)
            if args.file and single:
                tick_off(args.file, entry, f"added: {title} —")
        except KeyboardInterrupt:
            say("\nStopped. Run the same command again to carry on.")
            stopped = True
            break
        except BaseException as e:   # one bad song (removed video, no sound, ...) shouldn't stop the queue
            reason = str(e).strip().splitlines()[0] if str(e).strip() else type(e).__name__
            say(f"  ✗ skipped: {reason}")
            failed.append((src, reason, entry))
        if i < len(todo):
            left = (time.time() - t_start) / i * (len(todo) - i)
            say(f"  ({len(todo) - i} to go, about {left / 60:.0f} min left)\n")

    if args.file and not stopped:   # a playlist line is ticked off once every song in it made it
        bad = {e for _, _, e in failed}
        for pl in playlists:
            if pl not in bad:
                tick_off(args.file, pl, "playlist done")

    say("\n==== Done ====")
    say(f"✓ added {len(added)}" + (f": {', '.join(added)}" if added else ""))
    if skipped:
        say(f"↷ already on the box: {len(skipped)}")
    if failed:
        say(f"✗ failed {len(failed)}:")
        for src, why, _ in failed:
            say(f"   {src}\n     {why}")
        if args.file:
            say(f"Failed links are still in {args.file}; fix or delete them and run again.")


if __name__ == "__main__":
    main()
