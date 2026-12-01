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

## File formats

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
```
