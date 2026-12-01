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
