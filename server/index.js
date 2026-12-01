'use strict';

const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { WebSocketServer } = require('ws');
const { Room } = require('./room');

const PORT = Number(process.env.PORT) || 3000;
const HOST = process.env.HOST || '0.0.0.0';
const PUBLIC_DIR = path.join(__dirname, '..', 'public');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.json': 'application/json',
  '.ico': 'image/x-icon',
};

function serveStatic(req, res) {
  const url = new URL(req.url, 'http://x');
  if (url.pathname === '/healthz') {
    res.writeHead(200, { 'content-type': 'text/plain' });
    return res.end('ok');
  }
  let rel = decodeURIComponent(url.pathname);
  // Room links like /r/abc123 serve the app shell.
  if (rel === '/' || rel.startsWith('/r/')) rel = '/index.html';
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

const server = http.createServer(serveStatic);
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
      room.addMember(ws.id, name);
      send(ws, {
        t: 'welcome',
        id: ws.id,
        room: roomId,
        state: room.state,
        serverNow: Date.now(),
        members: room.memberList(),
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
  console.log(`WeWe listening on http://localhost:${PORT}`);
});

module.exports = { server, wss, rooms };
