// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
'use strict';
const test = require('node:test');
const assert = require('node:assert');

process.env.PORT = '0';
process.env.HOST = '127.0.0.1';
const { server, wss } = require('../server/index');

const base = () => `http://127.0.0.1:${server.address().port}`;

test.before(() => new Promise((r) => (server.listening ? r() : server.once('listening', r))));
test.after(() => {
  wss.close();
  server.close();
});

test('serves Android asset links for App Links verification', async () => {
  const res = await fetch(base() + '/.well-known/assetlinks.json');
  assert.strictEqual(res.status, 200);
  assert.match(res.headers.get('content-type'), /application\/json/);
  const [entry] = await res.json();
  assert.deepStrictEqual(entry.relation, ['delegate_permission/common.handle_all_urls']);
  assert.strictEqual(entry.target.package_name, 'app.wewe');
  assert.match(entry.target.sha256_cert_fingerprints[0], /^([0-9A-F]{2}:){31}[0-9A-F]{2}$/);
});

test('room links serve the web app', async () => {
  const res = await fetch(base() + '/r/movie-night');
  assert.strictEqual(res.status, 200);
  assert.match(await res.text(), /WeWe/);
});

test('malformed paths do not crash the server', async () => {
  const res = await fetch(base() + '/%E0%A4%A');
  assert.strictEqual(res.status, 400);
});

test('serves the landing page at /download', async () => {
  for (const p of ['/download', '/download/']) {
    const res = await fetch(base() + p);
    assert.strictEqual(res.status, 200);
    assert.match(res.headers.get('content-type'), /text\/html/);
    const html = await res.text();
    assert.match(html, /releases\/latest\/download\/WeWe\.apk/);
  }
  const css = await fetch(base() + '/download.css');
  assert.strictEqual(css.status, 200);
});

test('a malformed WebSocket frame closes only that connection, not the server', async () => {
  const net = require('node:net');
  const port = server.address().port;
  const sock = net.connect(port, '127.0.0.1');
  await new Promise((r) => sock.once('connect', r));
  sock.write(
    'GET /ws HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n' +
      'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n',
  );
  await new Promise((r) => sock.once('data', r)); // 101 Switching Protocols
  sock.write(Buffer.from([0x81, 0x02, 0x68, 0x69])); // text frame "hi" without the required mask
  await new Promise((r) => sock.once('close', r));
  const res = await fetch(base() + '/');
  assert.strictEqual(res.status, 200);
});
