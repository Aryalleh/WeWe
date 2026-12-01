// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
'use strict';
const test = require('node:test');
const assert = require('node:assert');
const { Room, START_LEAD_MS } = require('../server/room');

function fakeClock(start = 1_000_000) {
  let t = start;
  const now = () => t;
  now.advance = (ms) => (t += ms);
  return now;
}

test('paused room stays at its position', () => {
  const now = fakeClock();
  const r = new Room('abc', now);
  r.seek(42);
  now.advance(10_000);
  assert.strictEqual(r.positionAt(), 42);
});

test('play schedules a shared start in the near future', () => {
  const now = fakeClock();
  const r = new Room('abc', now);
  r.seek(10);
  const st = r.play();
  assert.strictEqual(st.playing, true);
  assert.strictEqual(st.at, now() + START_LEAD_MS);
  // Before the start time, position is frozen.
  now.advance(START_LEAD_MS - 1);
  assert.strictEqual(r.positionAt(), 10);
  // After it, time advances in real time.
  now.advance(1 + 5000);
  assert.strictEqual(r.positionAt(), 15);
});

test('pause captures the current timeline position', () => {
  const now = fakeClock();
  const r = new Room('abc', now);
  r.play();
  now.advance(START_LEAD_MS + 3000);
  const st = r.pause();
  assert.strictEqual(st.playing, false);
  assert.strictEqual(st.position, 3);
});

test('rate changes affect how fast the timeline advances', () => {
  const now = fakeClock();
  const r = new Room('abc', now);
  r.play();
  now.advance(START_LEAD_MS + 2000);
  r.setRate(2);
  now.advance(1000);
  assert.strictEqual(r.positionAt(), 4);
  assert.strictEqual(r.setRate(100), null);
});

test('version increases monotonically', () => {
  const r = new Room('abc', fakeClock());
  const v0 = r.state.version;
  r.play();
  r.pause();
  r.seek(5);
  assert.strictEqual(r.state.version, v0 + 3);
});

test('buffering member pauses everyone and auto-resumes when all recover', () => {
  const now = fakeClock();
  const r = new Room('abc', now);
  r.addMember('a', 'Ann');
  r.addMember('b', 'Ben');
  r.play();
  now.advance(START_LEAD_MS + 4000);

  let st = r.setBuffering('a', true);
  assert.strictEqual(st.playing, false);
  assert.strictEqual(st.position, 4);
  assert.deepStrictEqual(r.waitingOn(), ['Ann']);

  // A second member stalls during the pause.
  assert.strictEqual(r.setBuffering('b', true), null);
  assert.strictEqual(r.setBuffering('a', false), null); // still waiting on Ben

  now.advance(2000);
  st = r.setBuffering('b', false);
  assert.strictEqual(st.playing, true);
  assert.strictEqual(st.position, 4);
  assert.strictEqual(st.at, now() + START_LEAD_MS);
});

test('a buffering member leaving releases the pause', () => {
  const now = fakeClock();
  const r = new Room('abc', now);
  r.addMember('a', 'Ann');
  r.addMember('b', 'Ben');
  r.play();
  now.advance(START_LEAD_MS + 1000);
  r.setBuffering('a', true);
  const st = r.removeMember('a');
  assert.strictEqual(st.playing, true);
});

test('manual pause during a buffering wait cancels auto-resume', () => {
  const now = fakeClock();
  const r = new Room('abc', now);
  r.addMember('a', 'Ann');
  r.play();
  now.advance(START_LEAD_MS + 1000);
  r.setBuffering('a', true);
  r.pause();
  assert.strictEqual(r.setBuffering('a', false), null);
  assert.strictEqual(r.state.playing, false);
});

test('file metadata is sanitised', () => {
  const r = new Room('abc', fakeClock());
  r.addMember('a', 'Ann');
  r.setFile('a', { name: 'x'.repeat(500), size: '12', duration: 'nope' });
  const m = r.memberList()[0];
  assert.strictEqual(m.file.name.length, 200);
  assert.strictEqual(m.file.size, 12);
  assert.strictEqual(m.file.duration, 0);
});
