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
6. **Same-movie check.** Only the running time is compared, so different
   codecs, resolutions and file sizes are fine. Lengths within ±5 s count as
   the same movie. A bigger difference shows a pop-up to the people involved
   ("Watch anyway" / "Pick another file"), and they can still watch
   together after dismissing it.

Also included: voice chat, cameras, separate volumes for the movie and voices, text chat, emoji reactions, subtitles (.srt/.vtt loaded locally),
playback speed, invite links, keyboard shortcuts (space, ←/→, f, m, v, c), and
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
**HTTPS** (WebSockets switch to `wss://` automatically). The server only relays small JSON messages, so the smallest
instance is plenty.

### Voice chat

Tap 🎤 to talk; everyone in the room hears you, on the web and in the app, without
doing anything. Tap it again to turn your microphone off. Browsers only allow the
microphone on **HTTPS** pages (or `localhost`). Use headphones if others hear the
movie through your microphone.

The audio goes directly between devices over WebRTC, not through the WeWe server.
Each speaker sends to every listener, which suits small groups (up to about 6 people).

Cameras (📷) work the same way, over their own connections. On an upright phone they share a
strip as wide as the screen and a third of its height; sideways and in fullscreen they sit
beside the movie, never over it. Each camera uses up to 0.5 Mbit/s per
viewer. 🔊 sets the volume of the movie and of the voices separately; voices can be boosted to 300 %.
The same menu turns off noise cancelling, or the movie getting quieter while someone talks.

Some networks, mobile data in particular, block direct connections. Then WeWe says
"Can't connect your voice to …", and you need a TURN relay such as
[coturn](https://github.com/coturn/coturn):

```bash
sudo apt install -y coturn
# in /etc/turnserver.conf:
#   use-auth-secret
#   static-auth-secret=<long random string>
#   realm=wewe.aryalleh.ir
# open UDP+TCP 3478 and UDP 49152-65535 in the firewall, then restart coturn
```

and tell the WeWe server about it with environment variables:

| Variable | Meaning |
| --- | --- |
| `TURN_URLS` | e.g. `turn:wewe.aryalleh.ir:3478?transport=udp,turn:wewe.aryalleh.ir:3478?transport=tcp` |
| `TURN_SECRET` | the same string as `static-auth-secret` |
| `TURN_USERNAME`, `TURN_CREDENTIAL` | a fixed login instead of `TURN_SECRET` |
| `STUN_URLS` | replaces the default public STUN servers (Google, Cloudflare) |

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
  ±5 s movie-length check with a "lengths don't match" pop-up.
- Side panel with chat, emoji reactions and voice. Tap *Watching* to see who's
  there and whether they have the same file. New messages also pop up over the
  movie, also next to the open panel when the phone is sideways.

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

The app's default server is **https://wewe.aryalleh.ir** (port 443, set as
`weweServer` in `android/app/build.gradle.kts`). Invite links like
`https://wewe.aryalleh.ir/r/movie-night` open WeWe directly via Android App
Links. The app asks you to pick your copy of the movie, then joins the room
automatically. For this to work:

1. **Run the server on port 443 with HTTPS:**
   ```bash
   sudo PORT=443 \
     TLS_CERT=/etc/letsencrypt/live/wewe.aryalleh.ir/fullchain.pem \
     TLS_KEY=/etc/letsencrypt/live/wewe.aryalleh.ir/privkey.pem \
     npm start
   ```
   For a permanent setup, use `deploy/wewe.service` (systemd, restarts on
   failure, binds 443 without running as root); setup steps are in that file.
   Or run plain HTTP on another port behind a reverse proxy (nginx, Caddy)
   that terminates TLS on 443.
2. **Check it:** `https://wewe.aryalleh.ir/.well-known/assetlinks.json` must
   return the JSON directly (valid certificate, no redirects). Android checks
   it when the app is installed.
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

**Server address in the app:** defaults to `https://wewe.aryalleh.ir`. For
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

## License

This project is **source-available**, not open source.

Licensed under the [PolyForm Noncommercial License 1.0.0](./LICENSE).

### You may
- Read, study, and modify the code
- Use it for personal projects, learning, and hobby use
- Use it for non-commercial research and education

### You may NOT (without a commercial license)
- Use it in or for a business, company, startup, or any for-profit activity
- Use it in a product or service that is sold, subscribed to, or monetized
- Use it internally at a company, even if you don't sell it
- Offer it as a hosted service (SaaS) or resell/redistribute it commercially

This applies to companies, organizations, contractors, and universities
when the use is commercial or part of a paid or sponsored commercial project.

### Commercial licensing
Need to use this commercially? Contact me for a commercial license via my
GitHub profile: https://github.com/Aryalleh

Unlicensed commercial use is a copyright violation, and I reserve the right
to enforce my rights.

Copyright (c) 2026 Aryalleh. All rights reserved except as granted above.
