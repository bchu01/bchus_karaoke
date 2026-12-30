# Bchu’s Karaoke

**A new brain for an old Popsical Remix II karaoke machine.** The box's own software only plays Popsical's catalogue. This replaces it with an app that plays any karaoke video on YouTube, plus an offline song library with AI-separated vocals, a phone remote, real hardware mic controls, Japanese-style pitch bars and a singing score. The wireless mics still come through the same speaker, and nothing on the box is rooted.

Built with [Claude Code](https://claude.com/claude-code). The story of how it came together is in [PROJECT_SUMMARY.md](PROJECT_SUMMARY.md), and as an illustrated write-up: [**project story (PDF)**](docs/bchus-karaoke-story.pdf).

## Features

**On the TV**
- **YouTube karaoke:** search and queue any song (YouTube Data API v3, with a 7-day search cache so repeat searches don't use the ~100/day free quota). Captions are forced off so they don't cover the video's lyrics.
- **My Songs:** an offline library stored on the box or a USB drive. A Mac script splits each song into backing track and vocals with AI (Demucs), so every song has **Vocals Off / Guide / Full** and a level slider, plus synced lyrics from LRCLIB. These play with no internet.
- **Pitch bars:** the song's melody scrolls across the top of the screen with a dot for the note you're singing (any octave counts), like Japanese karaoke machines. The melody is worked out from the AI-separated vocal track.
- **Singing score:** after each song, a score card with Singing, In tune, Steady and Melody ratings. Pitch detection (YIN) runs live on the box, and nothing is recorded.
- **Queues for both YouTube and My Songs**, with favourites, history, best scores and recent searches.
- **Hardware mic mixer:** mic volume, echo, reverb and presets, using the box's own mixer service.
- **Manual picture sync** for My Songs, built around the box's limits (its video player only seeks to keyframes and ignores speed changes).
- Auto-starts when the box turns on. The mic's own buttons drive the menu, and there's on-screen volume.

**On your phone**
- Scan the QR code on the TV to search, queue, skip, pause, reorder, switch vocals and change mic settings. The app runs its own small web server on the box.

## How it works

```
 Mac                                   Popsical Remix II (Android 7.1, Amlogic S905X)
 ───                                   ──────────────────────────────────────────────
 tools/add_song.py                     Android app (Java)
   yt-dlp / your music file              MainActivity ── WebView ── web/index.html (TV UI, Chrome 52)
   Demucs on the Mac GPU (vocals)        NativeVideo  (My Songs video, native player behind the page)
   ffmpeg (AAC stems, 720p video)        PitchBars    (pitch bars + melody grading, own layer)
   melody.py (melody → pitch bars)       StemPlayer   (decodes and mixes music + vocals in sync)
   LRCLIB (synced lyrics)                ScoreRecorder(mic pitch detection, score, dropout check)
        │  HTTP upload over Wi-Fi        Mixer        (Loostone mic service: volume/echo/reverb)
        └──────────────────────────────► RemoteServer (phone remote + song uploads, port 8080)
                                         Library      (songs on internal storage or USB)
```

Things found along the way, all in [docs/DEVELOPER_NOTES.md](docs/DEVELOPER_NOTES.md):
- The box mixes the wireless mics into its sound output in hardware, for any app. The app only adjusts the mixer through Popsical's own system service, found by decompiling it.
- The built-in browser engine is Chrome 52 (2016), so the web code sticks to ES2016.
- **Performance:** profiling showed the box is limited by its graphics chip, not its CPU. Playing My Songs video in a native player behind a transparent WebView, instead of a `<video>` in the page, took the TV from 36 to 60 fps. Running Demucs on the Mac GPU made adding a song 5× faster (82 s → 16 s).

## Setup

You need a Popsical Remix II (or a similar Android TV box) and a Mac on the same Wi-Fi.

1. **Enable ADB on the box:** plug in a USB keyboard to reach Android settings, tap *Build number* 7 times, turn on debugging, then:
   ```bash
   adb connect <box-ip>:5555
   ```
2. **Build and install** (needs JDK 17 and the Android command-line tools):
   ```bash
   cd android && ./gradlew assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```
3. **YouTube search:** paste a free YouTube Data API v3 key in the app's *Setup* tab. Pasted YouTube links work without one.
4. **My Songs (optional):** run `tools/setup_mac.sh` once to install ffmpeg, yt-dlp and Demucs, then:
   ```bash
   python3 tools/add_song.py ~/Music/song.mp3 --title "Title" --artist "Artist"
   python3 tools/add_song.py -f tools/queue.txt     # many at once (copy tools/queue.example.txt)
   ```

## Repository layout

| Path | What it is |
|---|---|
| `android/` | The Android app (Java, Gradle) |
| `web/index.html` | TV interface (runs in the app's WebView) |
| `web/remote.html` | Phone remote |
| `tools/add_song.py` | Adds songs to My Songs: AI vocal split, lyrics, melody, upload |
| `tools/melody.py` | Works out the sung melody from a vocal track, for the pitch bars |
| `docs/DEVELOPER_NOTES.md` | Detailed notes, hardware findings and version history |
| `docs/bchus-karaoke-story.pdf` | Illustrated project story |

## A note on content

YouTube's terms don't allow downloading most videos. The YouTube mode streams through YouTube's official embedded player. For My Songs, use music you own.
