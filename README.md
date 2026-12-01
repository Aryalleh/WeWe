# 🍿 WeWe

Watch movies together with long-distance partners and friends, in sync, even
when someone's internet is bad.

Streaming watch parties break when one person's connection can't keep up. WeWe
doesn't stream anything. **Each person downloads the movie to their own device
first** and opens it in the room. The server only shares a tiny *timeline*
("position 1:02:13 started playing at server time T"). Every device plays its
own local copy and follows that timeline.

## How it works

```
 Ann's laptop                 WeWe server                 Ben's phone
 ┌───────────────┐   ~100 B   ┌──────────────────┐   ~100 B ┌───────────────┐
 │ local movie   │ ◀────────▶ │ room timeline:   │ ◀──────▶ │ local movie   │
 │ + clock sync  │  WebSocket │ {playing, pos,   │          │ + clock sync  │
 │ + drift fix   │            │  at, rate}       │          │ + drift fix   │
 └───────────────┘            └──────────────────┘          └───────────────┘
```

1. **Central time mapping.** The room holds one timeline:
   `position(t) = pos + (t − at) × rate` while playing. Play, pause, seek and
   speed changes only edit that mapping.
2. **Clock sync.** Each client pings the server continuously and estimates
   `serverClock − localClock` NTP-style, using the fastest round trips. So even
   if someone's system clock is minutes off, everyone agrees on "now".
3. **Scheduled starts.** Play and seek take effect ~600 ms in the future, so
   everyone starts on the same frame whatever their latency.
4. **Drift correction.** Every 250 ms each player compares its position to the
   timeline. Small drift (40–750 ms) is fixed by nudging playback speed by up
   to ±8%, which you can't see. Larger drift triggers a seek.
5. **Bad connections.** If someone's connection drops, their movie keeps
   playing locally, and the timeline still tells them where to be once they're
   back. If a device actually stalls (slow disk or decoder), the room pauses for
   everyone and resumes when that person catches up.
6. **Same-movie check.** Each file is fingerprinted (size plus a SHA-256 of
   its first and last 2 MB) and compared. Different encodes with the same
   length are fine. A different length gets a warning.

Also included: chat, emoji reactions, subtitles (.srt/.vtt loaded locally),
playback speed, invite links, keyboard shortcuts (space, ←/→, f, m), and
automatic reconnect.

## Run it

```bash
npm install
npm start            # http://localhost:3000  (PORT=8080 npm start to change)
npm test
```

Open the site, enter a name, leave the room code empty to create a room, then
click **🔗 Invite** and send the link. Everyone picks their local copy of the
movie and anyone can press play.

### Hosting

For people in different places, the server has to be reachable from the
internet. Any Node host works (Fly.io, Render, Railway, a VPS). Serve it over
**HTTPS**: browsers need a secure context for the SHA-256 file fingerprint
(there's a fallback otherwise), and WebSockets switch to `wss://`
automatically. The server only relays small JSON messages, so the smallest
instance is plenty.

## Android app

`android/` is a native Kotlin player built on
[Media3 / ExoPlayer](https://developer.android.com/media/media3) with
Watch Together built in. Android and web users can be in the same room.

**Player**
- Video library grouped by folder, with thumbnails and resume progress, plus
  *Open file* and "Open with WeWe" from any file manager
- Full-screen gestures: swipe left side for brightness, right side for
  volume, sideways to seek; double-tap the left/right edge for ±10 s, the
  middle to play/pause; pinch to crop or fit
- Screen lock, aspect ratio (fit / crop / stretch), rotate, auto-orientation
  from the video's shape, playback speed, audio and subtitle track picker,
  external subtitles (.srt / .vtt / .ass), resume where you left off
- Plays far more formats than browsers: MKV, MP4, WebM, AVI, multi-audio,
  embedded subtitles

**Watch Together** (👥 button in the player)
- Enter your name, a room code (empty creates one) and the server address.
  Share the invite with the share button.
- Same sync engine as the web client (`sync/SyncCore.kt` mirrors
  `public/sync-core.js`): NTP-style clock sync, scheduled starts,
  speed-nudge drift correction, auto-pause when someone stalls, and the same
  file fingerprint, so a phone and a laptop recognise the same movie.
- Side panel with who's watching (and whether they have the same file),
  chat and emoji reactions.

### Build

Needs JDK 17+ and the Android SDK (Android Studio includes both):

```bash
cd android
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # sync logic unit tests
```

Or open `android/` in Android Studio and press Run. CI also builds the APK
on every push (Actions → CI → artifact `wewe-android-apk`). The release
build is signed with the debug key so it installs as-is. Use your own
keystore before publishing to the Play Store.

### Invite links open the app

The app's default server is **https://wewe.aryalleh.ir:8443** (set as
`weweServer` in `android/app/build.gradle.kts`). Invite links like
`https://wewe.aryalleh.ir:8443/r/movie-night` open WeWe directly via Android
App Links. The app asks you to pick your copy of the movie, then joins the room
automatically. For this to work:

1. **Run the server on port 8443 with HTTPS:**
   ```bash
   PORT=8443 \
   TLS_CERT=/etc/letsencrypt/live/wewe.aryalleh.ir/fullchain.pem \
   TLS_KEY=/etc/letsencrypt/live/wewe.aryalleh.ir/privkey.pem \
   npm start
   ```
   (Or run plain HTTP behind a reverse proxy that terminates TLS on 8443.)
2. **Serve `assetlinks.json` on port 443 too.** Android verifies App Links
   only at `https://wewe.aryalleh.ir/.well-known/assetlinks.json` (default
   port, valid certificate, no redirects), even though the app uses 8443.
   Either run a second copy of the server on 443, or have whatever already
   serves 443 return the same JSON (`curl https://wewe.aryalleh.ir:8443/.well-known/assetlinks.json`
   shows it). Without this, links open the room page, and its *Open in WeWe
   app* button still launches the app.
3. **Sign release builds with the WeWe release key.** Put
   `wewe-release.jks` and `keystore.properties` in `android/` (both are
   gitignored), or for CI add repository secrets `WEWE_KEYSTORE_BASE64`
   (`base64 -w0 wewe-release.jks`) and `WEWE_KEYSTORE_PASSWORD`. **Back
   the key up.** If it's lost, existing installs can't be updated. If you
   ever change it, set `ANDROID_CERT_SHA256` on the server to the new
   fingerprint.
4. Optional: copy the APK to `public/wewe.apk`. The server then offers
   it at `/wewe.apk`, and Android visitors to a room page see *Open in WeWe
   app* / *Download the Android app*.

Check verification on a phone with
`adb shell pm get-app-links app.wewe` (it should say `verified`).

**Server address in the app:** defaults to `https://wewe.aryalleh.ir:8443`. For
local testing, change it in the join dialog: the emulator reaches your
computer at `http://10.0.2.2:3000`. A phone on the same Wi-Fi uses your computer's
LAN IP, e.g. `192.168.1.20:3000`. Over the internet, use your hosted HTTPS
address.

## File formats (web)

Playback uses the browser's own decoder. **MP4 (H.264 + AAC)** and **WebM**
work everywhere. MKV works in Chrome/Edge if the codecs inside are supported.
HEVC/H.265 depends on the device's hardware support. If a file won't play,
remux or convert it, e.g.
`ffmpeg -i in.mkv -c:v libx264 -c:a aac out.mp4`.

## Project layout

```
server/index.js      HTTP static server + WebSocket rooms
server/room.js       Room timeline / buffering logic (pure, unit tested)
public/sync-core.js  Clock sync + drift math (shared with tests)
public/app.js        Browser client
public/index.html, style.css
test/                node:test unit tests
android/             Android app (Kotlin, Media3)
  app/src/main/java/app/wewe/
    library/         Video library
    player/          Player screen, gestures, Watch Together panel
    sync/            Sync engine + WebSocket client
```
