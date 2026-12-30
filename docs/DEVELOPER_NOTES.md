# OpenOke — YouTube karaoke for the Popsical Remix II (shown on the box as "Bchu’s Karaoke")

## How the Remix II works (from the official quick guide)
- It's an **Android TV box** (Android 7.x on older units, 11 on newer) with the **wireless mic receiver built in**. The mics pair straight to the box. There's no separate receiver.
- Rear ports: 3.5 mm AUX out · HDMI **out** · optical out · 2× USB-A · DC in.
- **No HDMI input.** A laptop can't send video *through* it, so the mics can only reach the speaker through software running **on the box**.
- The mic's D-pad, Enter, and Back keys act as the box's remote, so they drive any app as arrow, Enter, and Back keys.

## What's here (v4.3)
- **Performance pass (v4.4, measured on the box and Mac):**
  - **My Songs video now plays in a native Android player behind the page** (`NativeVideo.java`) instead of a `<video>` inside it. The page went from 36 to 60 fps during a song, slow frames from 50 to 17 ms, app CPU from 29% to 13%. The page is see-through over the stage while it plays.
  - **Pitch bars are drawn natively** on their own layer (`PitchBars.java`, 30 fps), which also does the grading. Drawn inside the page they halved the frame rate.
  - **Adding songs is ~5× faster:** Demucs runs on the Mac GPU (MPS) with a fix for its too-wide layers, falling back to the CPU if needed; the video encode runs during the AI step, and the audio encodes run in parallel (82 s → 16 s per song).
  - Smaller wins: melody extraction 3× faster, pitch detector 4.7×, audio mixer up to 58× (both were already under 1% of a core), and the TV page only repaints lyrics when they change.
  - WebView debugging is on (reachable only over adb) so the page can be profiled from the Mac.
- **New in v4.3:**
  - **Pitch bars (My Songs):** the song's melody scrolls across the top of the TV as bars, with a dot for the note you're singing (green when you're on it; any octave counts). Notes you hit turn gold. The score card adds a **Melody** rating, which counts for 55% of the score. The melody is worked out on the Mac from the AI-separated vocals (`tools/melody.py`, under a second per song) and saved as `melody.json`. New songs get one automatically; `python3 tools/add_song.py --melody` adds them to older songs. Turn the bars on or off with **Pitch bars** on the TV or phone.
  - **My Songs queue:** picking a song while another plays adds it to **Up next** (TV and phone, with **+ Queue**, ↑ Next, ✕ and **Skip**). After a song and its score card, the next one starts.
  - **YouTube queue fix:** a song queued while nothing is playing now always starts, including when the last song ended without the player saying so, after switching back from My Songs, or when the box opened the app before Wi-Fi was up (the YouTube player script is retried until it loads).
  - **Mic cutting out:** the Music level slider now also sets My Songs' music (it used to play at full level), leaving room for the mic. The box has a hardware compressor on the whole mix that squashes the sound when music and mic together get too loud, and apps can't change it (it needs root). The score card now also reports when the mic signal itself drops out before reaching the mixer, which points to the wireless link (batteries, distance).

- `web/index.html`: the TV screen. YouTube search and queue, full-screen player, D-pad navigation, plus:
  - **Saved** tab: favourites (☆ on the Queue tab, or press F) and play history.
  - **Mic** tab: the box's real mic mixer, with mic volume, echo, reverb and the Dry/Good/Karaoke/Pro presets (Popsical's own values).
  - **Phone** tab: a QR code for the phone remote. It also shows on the idle screen.
- **New in v3.0:**
  - **Auto-start:** OpenOke opens ~12 s after the box turns on (Setup → Options to turn off).
  - **Singing score:** after each song (30 s or longer), a score card with Singing / In tune / Steady ratings, and a live note badge while you sing. Your best score per song shows in History. The mic is analysed live and never recorded to disk. It rates pitch accuracy against musical notes, not against the song's melody.
  - **Search history:** the last 8 searches appear as buttons on the TV and phone.
  - **Quota saver:** searches are cached for 7 days and shared by the TV and phones, so repeats are free. The app counts today's real searches against the ~100/day free limit.
- **New in v3.5–4.0:**
  - **Volume from the screen:** with the menu hidden, ▲/▼ (or the remote's volume keys) change the box's volume and show a bar. Also in the Mic tab and on the phone (🔉 🔊).
  - **No YouTube captions** over the lyrics.
  - **Smoother YouTube playback:** Setup → *Smooth video (720p)* draws the player smaller and scales it up, so YouTube sends 720p instead of 1080p, which this chip handles more easily. **⟲ Resync** (Queue tab, phone, or the R key) lines the picture back up with the sound, and *Auto-resync after a hiccup* does it automatically after a stall.
  - **My Songs:** a separate offline library stored on the box (or a USB drive in it), switched with the **YouTube / My Songs** buttons at the top of the menu. Vocals are separated by AI, so each song has a **Vocals: Off / Guide / Full** control and a level slider. Synced lyrics are shown when the video doesn't already have them. The singing score works here too. The box plays these songs with no internet, YouTube or Mac.
- **Adding songs to My Songs (from this Mac):**
  1. Once: `tools/setup_mac.sh`. It installs ffmpeg, yt-dlp and Demucs (Meta's free vocal-separation AI) into `tools/.venv`.
  2. Each song: `python3 tools/add_song.py "<YouTube link or music file>"`. The script downloads the song, separates the vocals (about a minute), fetches synced lyrics from LRCLIB, converts the files to 720p video and AAC audio, and copies them to the box over Wi-Fi. The box address is remembered; change it with `--box <ip>`.
  3. **Many songs at once:** put links in `tools/queue.txt`, one per line (YouTube playlist links work too), then run `python3 tools/add_song.py -f tools/queue.txt` and leave it running (~3 min per song). Songs already on the box are skipped, one broken link doesn't stop the rest, and each finished line is ticked off as a `# ✓` comment, so you can add more links and run it again any time. Several links on the command line work too.
  4. Also: `--list`, `--delete <id>`, `--resend <id>`. A copy of every processed song stays in `songs-processed/`.
  - **Picture sync (v4.2), manual by default:** under *Picture sync* on the TV and phone, ◀ 0.1 s / ◀◀ 1 s freeze the picture for that long (picture ahead of the music), ▶ 0.1 s / 1 s ▶▶ pause the music for that long so the picture catches up (picture behind). With the menu hidden, the remote's ◀ / ▶ do 0.1 s. Quick presses add up. **⟲ Snap to music** lines them up in one go, the heading shows the measured gap (e.g. "picture 0.3 s behind"), and **Auto-fix** (off by default) does it by itself. Each song starts with the music waiting for the video, so it begins in sync. Why not jump the video? The box's video player can only jump to keyframes (8 s apart in these files) and ignores speed changes, so jumps used to land up to 8 s off.
  - **Search My Songs:** type part of a title or artist in the search box above the song list, on the TV or the phone. Every word has to match; capitals and accents don't matter.
  - Lyric videos work best, because the words are already on screen. YouTube's terms don't allow downloading most videos; music you own is always fine.
  - Box side: `Library.java` (storage, internal or USB), `StemPlayer.java` (decodes and mixes the music and vocals tracks in sync), and the upload/list routes in `RemoteServer.java`.
- **Auto-tune:** tried in v3.1–3.3 (software pitch correction, snap-to-key, before/after test) and removed in v3.4 because it was too glitchy and added ~150 ms delay. That code is kept in `versions/v8-key-snap-test`.
- `web/remote.html`: the phone remote, served by the app at `http://<box-ip>:8080/`. Search and queue, skip/pause/restart, favourites, history, reorder the queue, and mic settings.
- `android/`: the app around the web page.
  - `Mixer.java` calls the box's Loostone service (`android.hardware.IPopsicalService`).
  - `RemoteServer.java` is the phone-remote web server. It searches YouTube using the key saved on the TV.
  - `MainActivity.java` ties them together; the mic's Back key toggles the menu.
  - `SearchService.java` is the cached YouTube search with the daily count.
  - `ScoreRecorder.java` is the singing score (YIN pitch detection on the MIC input).
  - `BootReceiver.java` handles auto-start.

## Build and install
1. Install Android Studio and open the `android/` folder. Build → Build APK.
2. Copy the APK to a USB stick, plug it into the Remix II, and open it with a file manager. You may need to allow "unknown sources." Or use `adb install` if the box has ADB enabled.
3. In the app, go to **Setup** and paste a YouTube Data API v3 key so search works. Pasted YouTube links work without a key.

## What we found on a real Remix II (Dec 2026)
- **Hardware:** Android 7.1.2 on an Amlogic S905X. The built-in browser engine is Chrome 52 (2016), so the app is written for that.
- **Mics:** a Loostone receiver inside the box (`com.lscm.micdongle`). It talks to the receiver chip over a direct hardware link (`/dev/mic_i2c`) and uses a kernel karaoke mixer (`/sys/class/pmkaraoke`).
- **The box mixes the mics into its sound output by itself, for any app.** OpenOke only adjusts the box's mixer settings and never touches the audio itself.
- **If the mics go silent everywhere,** they've lost pairing. From a Mac with adb, `adb shell content update --uri content://com.lscm.effect/pair --bind type:s:start` puts the box into pairing mode. Then switch the mics on.
- **The mic's power button sends Back.** In OpenOke, Back shows or hides the menu; holding Back exits.

## Reinstall from this Mac
```
adb connect <box-ip>:5555
adb install -r OpenOke.apk
```

## Updating
Build with `JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew assembleDebug` in `android/`, then run `adb install -r` (see above). Build on this Mac: the box only accepts updates signed with this Mac's debug key.
