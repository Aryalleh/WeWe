// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
'use strict';
const test = require('node:test');
const assert = require('node:assert');
const crypto = require('node:crypto');
const WebSocket = require('ws');
const { iceServers } = require('../server/ice');

process.env.PORT = '0';
process.env.HOST = '127.0.0.1';
const { server, wss } = require('../server/index');

test.before(() => new Promise((r) => (server.listening ? r() : server.once('listening', r))));
test.after(() => {
  for (const c of wss.clients) c.terminate();
  wss.close();
  server.close();
});

async function join(room, name, extra = { voice: true }) {
  const ws = new WebSocket(`ws://127.0.0.1:${server.address().port}/ws`);
  const seen = [];
  const waiting = [];
  ws.on('message', (raw) => {
    const msg = JSON.parse(raw);
    seen.push(msg);
    for (const w of [...waiting]) if (w.match(msg)) { waiting.splice(waiting.indexOf(w), 1); w.resolve(msg); }
  });
  const next = (match) => new Promise((resolve) => waiting.push({ match, resolve }));
  const send = (m) => ws.send(JSON.stringify(m));
  await new Promise((r) => ws.once('open', r));
  const welcome = next((m) => m.t === 'welcome');
  send({ t: 'join', room, name, ...extra });
  return { send, next, seen, id: (await welcome).id, welcome: await welcome };
}

test('voice signaling reaches only the addressed member of the same room', async () => {
  const ann = await join('voice-a', 'Ann');
  const ben = await join('voice-a', 'Ben');
  const cat = await join('voice-a', 'Cat');
  const eve = await join('voice-b', 'Eve');
  assert.ok(Array.isArray(ann.welcome.iceServers));

  const got = ben.next((m) => m.t === 'rtc');
  eve.send({ t: 'rtc', to: ben.id, data: { kind: 'offer', sid: 'evil' } });
  // Eve's pong proves the server already handled her message.
  const pong = eve.next((m) => m.t === 'pong');
  eve.send({ t: 'ping', c: 1 });
  await pong;
  ann.send({ t: 'rtc', to: ben.id, data: 'junk' });
  ann.send({ t: 'rtc', to: ben.id, data: { kind: 'offer', sid: 's1' } });
  assert.deepStrictEqual(await got, { t: 'rtc', from: ann.id, data: { kind: 'offer', sid: 's1' } });
  assert.ok(!cat.seen.some((m) => m.t === 'rtc'));
});

test('members show who has their mic on and who supports voice', async () => {
  const ann = await join('voice-c', 'Ann');
  const old = await join('voice-c', 'Old', {});
  const update = old.next((m) => m.t === 'members' && m.members.some((x) => x.mic));
  old.send({ t: 'mic', on: true }); // ignored: this client can't do voice
  ann.send({ t: 'mic', on: true });
  const { members } = await update;
  assert.deepStrictEqual(members.map((m) => [m.name, m.voice, m.mic]), [['Ann', true, true], ['Old', false, false]]);
});

test('members show who has their camera on; clients without camera support stay off', async () => {
  const ann = await join('cam-a', 'Ann', { voice: true, camera: true });
  const old = await join('cam-a', 'Old'); // voice only, like app 0.4.1
  const update = old.next((m) => m.t === 'members' && m.members.some((x) => x.cam));
  old.send({ t: 'cam', on: true });
  ann.send({ t: 'cam', on: true });
  const { members } = await update;
  assert.deepStrictEqual(members.map((m) => [m.name, m.camera, m.cam, m.mic]), [['Ann', true, true, false], ['Old', false, false, false]]);
});

test('ICE servers: STUN by default, expiring TURN logins from a shared secret', () => {
  assert.strictEqual(iceServers({}).length, 1);
  assert.deepStrictEqual(iceServers({ STUN_URLS: '' }), []);
  const [, turn] = iceServers({ TURN_URLS: 'turn:t.example:3478, turns:t.example:5349', TURN_SECRET: 's3' }, 1_000_000);
  assert.deepStrictEqual(turn.urls, ['turn:t.example:3478', 'turns:t.example:5349']);
  assert.strictEqual(turn.username, '87400:wewe');
  assert.strictEqual(turn.credential, crypto.createHmac('sha1', 's3').update('87400:wewe').digest('base64'));
});
