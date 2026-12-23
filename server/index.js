// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
'use strict';

const http = require('http');
const https = require('https');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { WebSocketServer } = require('ws');
const { Room } = require('./room');
const { iceServers } = require('./ice');

const PORT = process.env.PORT ? Number(process.env.PORT) : 3000;
const HOST = process.env.HOST || '0.0.0.0';
const PUBLIC_DIR = path.join(__dirname, '..', 'public');

// Android App Links: lets https://<host>/r/<room> open the WeWe app directly.
// The fingerprint is the SHA-256 of the APK signing certificate (public, not a secret).
// Override with ANDROID_CERT_SHA256 (comma-separated) if you sign with a different key.
const ANDROID_PACKAGE = process.env.ANDROID_PACKAGE || 'app.wewe';
const ANDROID_CERT_SHA256 = (
  process.env.ANDROID_CERT_SHA256 ||
  '2C:A2:50:7A:1B:17:67:42:65:10:82:DF:17:29:A4:AE:FD:83:C2:C8:E6:97:5B:10:B9:BF:96:03:87:AD:85:99'
)
  .split(',')
  .map((s) => s.trim().toUpperCase())
  .filter(Boolean);

const ASSET_LINKS = JSON.stringify([
  {
    relation: ['delegate_permission/common.handle_all_urls'],
    target: {
      namespace: 'android_app',
      package_name: ANDROID_PACKAGE,
      sha256_cert_fingerprints: ANDROID_CERT_SHA256,
    },
  },
]);

// Optional: put the APK at public/wewe.apk (or set APK_PATH) to serve it at /wewe.apk.
const APK_PATH = process.env.APK_PATH || path.join(PUBLIC_DIR, 'wewe.apk');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.json': 'application/json',
  '.ico': 'image/x-icon',
  '.apk': 'application/vnd.android.package-archive',
};

function serveStatic(req, res) {
  const url = new URL(req.url, 'http://x');
  if (url.pathname === '/healthz') {
    res.writeHead(200, { 'content-type': 'text/plain' });
    return res.end('ok');
  }
  if (url.pathname === '/.well-known/assetlinks.json') {
    res.writeHead(200, { 'content-type': 'application/json', 'cache-control': 'public, max-age=3600' });
    return res.end(ASSET_LINKS);
  }
  if (url.pathname === '/wewe.apk') {
    return fs.stat(APK_PATH, (err, st) => {
      if (err) {
        res.writeHead(404, { 'content-type': 'text/plain' });
        return res.end('The Android app is not available for download on this server yet.');
      }
      res.writeHead(200, {
        'content-type': MIME['.apk'],
        'content-length': st.size,
        'content-disposition': 'attachment; filename="WeWe.apk"',
      });
      fs.createReadStream(APK_PATH).pipe(res);
    });
  }
  if (url.pathname === '/app-available') {
    return fs.stat(APK_PATH, (err) => {
      res.writeHead(err ? 404 : 204);
      res.end();
    });
  }
  let rel;
  try {
    rel = decodeURIComponent(url.pathname);
  } catch {
    res.writeHead(400);
    return res.end();
  }
  // Room links like /r/abc123 serve the app shell.
  if (rel === '/' || rel.startsWith('/r/')) rel = '/index.html';
  if (rel === '/download' || rel === '/download/') rel = '/download.html';
  const file = path.normalize(path.join(PUBLIC_DIR, rel));
  if (!file.startsWith(PUBLIC_DIR)) {
    res.writeHead(403);
    return res.end();
  }
  fs.readFile(file, (err, data) => {
    if (err) {
      res.writeHead(404, { 'content-type': 'text/plain' });
      return res.end('Not found');
    }
    res.writeHead(200, {
      'content-type': MIME[path.extname(file)] || 'application/octet-stream',
      'cache-control': 'no-cache',
    });
    res.end(data);
  });
}

// HTTPS directly in Node: set TLS_CERT and TLS_KEY to PEM file paths (e.g. from Let's Encrypt:
// /etc/letsencrypt/live/<domain>/fullchain.pem and privkey.pem). Without them, plain HTTP
// (use that behind a reverse proxy that terminates TLS).
const TLS_CERT = process.env.TLS_CERT;
const TLS_KEY = process.env.TLS_KEY;
const server =
  TLS_CERT && TLS_KEY
    ? https.createServer({ cert: fs.readFileSync(TLS_CERT), key: fs.readFileSync(TLS_KEY) }, serveStatic)
    : http.createServer(serveStatic);
const wss = new WebSocketServer({ server, path: '/ws', maxPayload: 64 * 1024 });

/** @type {Map<string, Room>} */
const rooms = new Map();

const ROOM_ID_RE = /^[a-z0-9-]{3,40}$/i;

function send(ws, msg) {
  if (ws.readyState === ws.OPEN) ws.send(JSON.stringify(msg));
}

function broadcast(room, msg, except) {
  const data = JSON.stringify(msg);
  for (const client of wss.clients) {
    if (client.roomId === room.id && client !== except && client.readyState === client.OPEN) {
      client.send(data);
    }
  }
}

function broadcastState(room, by, reason) {
  broadcast(room, {
    t: 'state',
    state: room.state,
    serverNow: Date.now(),
    by,
    reason,
    waitingOn: room.waitingOn(),
  });
}

function broadcastMembers(room) {
  broadcast(room, { t: 'members', members: room.memberList() });
}

wss.on('connection', (ws) => {
  ws.id = crypto.randomUUID();
  ws.isAlive = true;
  ws.on('pong', () => (ws.isAlive = true));
  // A malformed frame (e.g. unmasked, from a proxy reload or a bad client) emits 'error'.
  // Without a listener Node treats it as uncaught and the whole server, every room, goes down.
  ws.on('error', (err) => {
    console.warn(`ws ${ws.id} error: ${err.code || err.message}`);
    ws.terminate();
  });

  ws.on('message', (raw) => {
    let msg;
    try {
      msg = JSON.parse(raw);
    } catch {
      return;
    }
    if (!msg || typeof msg.t !== 'string') return;

    // Clock sync works before joining, so the client can calibrate early.
    if (msg.t === 'ping') {
      return send(ws, { t: 'pong', c: msg.c, s: Date.now() });
    }

    if (msg.t === 'join') {
      if (ws.roomId) return;
      const roomId = String(msg.room || '');
      if (!ROOM_ID_RE.test(roomId)) return send(ws, { t: 'error', error: 'Invalid room id' });
      const name = String(msg.name || 'Guest').trim().slice(0, 40) || 'Guest';
      let room = rooms.get(roomId);
      if (!room) {
        room = new Room(roomId);
        rooms.set(roomId, room);
      }
      ws.roomId = roomId;
      ws.name = name;
      room.addMember(ws.id, name, { voice: msg.voice === true, camera: msg.camera === true });
      send(ws, {
        t: 'welcome',
        id: ws.id,
        room: roomId,
        state: room.state,
        serverNow: Date.now(),
        members: room.memberList(),
        iceServers: iceServers(),
      });
      broadcast(room, { t: 'chat', system: true, text: `${name} joined`, at: Date.now() }, ws);
      broadcastMembers(room);
      return;
    }

    const room = rooms.get(ws.roomId);
    if (!room) return;

    switch (msg.t) {
      case 'control': {
        let st = null;
        let label = '';
        if (msg.action === 'play') {
          st = room.play();
          label = 'played';
        } else if (msg.action === 'pause') {
          st = room.pause(Number(msg.position));
          label = 'paused';
        } else if (msg.action === 'seek') {
          st = room.seek(Number(msg.position));
          label = 'seeked';
        } else if (msg.action === 'rate') {
          st = room.setRate(Number(msg.rate));
          label = 'changed speed';
        }
        if (st) broadcastState(room, ws.name, label);
        break;
      }
      case 'buffering': {
        const st = room.setBuffering(ws.id, !!msg.buffering);
        if (st) broadcastState(room, ws.name, st.playing ? 'resumed' : 'buffering');
        broadcastMembers(room);
        break;
      }
      case 'file': {
        room.setFile(ws.id, msg.file);
        broadcastMembers(room);
        break;
      }
      case 'ready': {
        room.setReady(ws.id, msg.ready);
        broadcastMembers(room);
        break;
      }
      case 'mic': {
        room.setMic(ws.id, msg.on);
        broadcastMembers(room);
        break;
      }
      case 'cam': {
        room.setCam(ws.id, msg.on);
        broadcastMembers(room);
        break;
      }
      case 'rtc': {
        // Voice and camera signaling: passed on to one member of the same room, unread.
        // The audio and video never go through this server.
        if (!msg.data || typeof msg.data !== 'object') break;
        for (const client of wss.clients) {
          if (client !== ws && client.id === msg.to && client.roomId === room.id) {
            send(client, { t: 'rtc', from: ws.id, data: msg.data });
            break;
          }
        }
        break;
      }
      case 'chat': {
        const text = String(msg.text || '').trim().slice(0, 500);
        if (text) broadcast(room, { t: 'chat', from: ws.name, fromId: ws.id, text, at: Date.now() });
        break;
      }
      case 'reaction': {
        const emoji = String(msg.emoji || '').slice(0, 8);
        if (emoji) broadcast(room, { t: 'reaction', from: ws.name, emoji });
        break;
      }
      case 'resync': {
        send(ws, { t: 'state', state: room.state, serverNow: Date.now(), waitingOn: room.waitingOn() });
        break;
      }
    }
  });

  ws.on('close', () => {
    const room = rooms.get(ws.roomId);
    if (!room) return;
    const st = room.removeMember(ws.id);
    if (room.isEmpty) {
      rooms.delete(room.id);
      return;
    }
    if (st) broadcastState(room, ws.name, 'resumed');
    broadcast(room, { t: 'chat', system: true, text: `${ws.name} left`, at: Date.now() });
    broadcastMembers(room);
  });
});

// Drop dead connections so they don't hold a room in a buffering pause.
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, 15000);
wss.on('close', () => clearInterval(heartbeat));

server.listen(PORT, HOST, () => {
  console.log(`WeWe listening on ${TLS_CERT && TLS_KEY ? 'https' : 'http'}://${HOST}:${server.address().port}`);
});

module.exports = { server, wss, rooms };
