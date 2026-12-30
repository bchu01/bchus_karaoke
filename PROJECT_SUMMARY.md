# Bchu’s Karaoke: giving an old Popsical karaoke box a new brain

## The short version
I had a **Popsical Remix II** karaoke machine that wasn't getting used. Its own software is locked to Popsical's song catalogue, so I replaced it with my own app. I connected to the box over Wi-Fi with **ADB** (Android's developer tool) and installed an app that plays **any karaoke video on YouTube**. My wireless mics still play through the same speaker. I built the app by vibe-coding with **Claude** (Claude Code), and it now does a lot more than the original: a phone remote, a singing score, mic effects and favourites.

## What's inside the box
Taking the machine apart in software turned up:
- **It's an Android TV box underneath.** It runs Android 7.1 on an Amlogic S905X chip, with Popsical's own home screen on top that hides the normal Android settings.
- **HDMI is output only.** The box sends picture and sound to the TV; nothing comes back in.
- **The mics are mixed in hardware.** A built-in wireless mic receiver (made by Loostone) feeds a karaoke mixer chip that blends the mics into whatever the box is playing. That means *any* app's audio gets the mics on top for free; I didn't have to route mic audio myself.
- **Popsical's mic settings are a reusable system service.** Mic volume, echo and reverb are controlled by a background service on the box. I found it by unpacking Popsical's apps and reading how they work, and my app calls the same service, so my Mic tab really changes the hardware.

## Getting in: what ADB is and how I used it over Wi-Fi
**ADB (Android Debug Bridge)** is Google's official tool for developers to control an Android device from a computer. It lets you install apps, run commands, read logs and take screenshots. Normally you plug the device in with USB, but ADB can also work **over the network**. That suited this box, which has no screen of its own and sits next to a TV.

How I got access:
1. **Got past Popsical's home screen.** I plugged a USB keyboard into the box and used shortcuts to open the hidden Android settings. (A built-in "WebView Browser Tester" app also helped me test early web versions.)
2. **Turned on Developer options and debugging.** These are standard Android settings: tap "Build number" 7 times to unlock Developer options, then enable debugging.
3. **Connected from my Mac over Wi-Fi.** The box listens for ADB on port 5555 on my home network:
   ```bash
   adb connect 192.168.0.112:5555
   ```
   (`192.168.0.112` was the box's address on my Wi-Fi.) After that, my Mac could control the box wirelessly. Nothing needed rooting or hacking, and no cables were left plugged in.
4. **Installed my own app:**
   ```bash
   adb install -r OpenOke.apk
   ```
   I used the same command for every update: build on the Mac, push over Wi-Fi, and the new version is on the TV a few seconds later.

ADB over Wi-Fi was also how I tested and debugged. I could take screenshots of the TV from my laptop, read the app's logs, and fix things like **unpaired mics** by sending the box's own mic-pairing command without opening Popsical's software.

## The app: Bchu’s Karaoke
A full-screen Android app that runs on the box and starts automatically when it powers on.

**Features**
- **YouTube karaoke:** search any song and queue it up. Uses the official YouTube API (free tier, about 100 searches a day).
- **Phone remote:** scan the QR code on the TV to search, queue, skip and pause from your phone. The app runs its own small web server on the box.
- **Hardware mic controls:** mic volume, echo, reverb and presets (Dry / Good / Karaoke / Pro), using the box's real mixer.
- **Singing score:** after each song you get a score card with *Singing*, *In tune* and *Steady* ratings, plus a live note display while you sing. Pitch detection runs on the box (the YIN algorithm); nothing is recorded.
- **Favourites, history and recent searches**, with your best score per song.
- **Quota saver:** search results are cached for 7 days, so repeated searches don't use up the daily YouTube limit.
- **Auto-start on boot**, and the mic's buttons control the app.

**Something I tried and cut:** software auto-tune. It worked (it detected your note and snapped it to the right pitch, even to the song's key), but it added about 150 ms of delay and sounded glitchy, so I removed it. Sometimes the right call is shipping less.

## How it was built
I **vibe-coded the whole thing with Claude** (Claude Code on my Mac). I described what I wanted ("play YouTube, keep my mics working, add a phone remote, score my singing") and Claude:
- worked out how the box worked by reading its Android system and decompiling Popsical's apps,
- wrote the Android app (Java) and the TV and phone interfaces (HTML/JavaScript; the box's browser engine is from 2016, so the code had to stay old-school compatible),
- set up the Android build tools on my Mac, built the app, installed it over ADB, and tested it on the real box with screenshots and logs.

My part was steering the work: choosing features, testing with real mics and singing, and deciding what to keep or cut.

**Tech:** Android (Java, WebView), HTML/CSS/JavaScript, YouTube IFrame Player and Data APIs, ADB over Wi-Fi, Gradle, ZXing (QR codes), YIN pitch detection.

## Result
An unused karaoke machine now has an open YouTube catalogue, a phone remote, real mic effects and a scoring game, all on the original hardware with no extra devices.
