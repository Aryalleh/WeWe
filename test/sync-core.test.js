// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
'use strict';
const test = require('node:test');
const assert = require('node:assert');
const { ClockSync, expectedPosition, correction, formatTime, srtToVtt, durationsMatch, lengthMismatches } = require('../public/sync-core');

test('clock sync recovers offset despite noisy, asymmetric samples', () => {
  const trueOffset = 5000; // server is 5s ahead
  const c = new ClockSync();
  let local = 0;
  for (let i = 0; i < 30; i++) {
    const up = 20 + (i % 7) * 40; // jittery uplink
    const down = 20 + ((i * 3) % 5) * 30;
    const t0 = local;
    const ts = t0 + up + trueOffset;
    const t1 = t0 + up + down;
    c.addSample(t0, ts, t1);
    local += 1000;
  }
  assert.ok(c.calibrated);
  assert.ok(Math.abs(c.offset - trueOffset) <= 15, `offset ${c.offset}`);
  assert.strictEqual(c.rtt, 40);
});

test('expectedPosition follows the timeline mapping', () => {
  const st = { playing: true, position: 10, at: 1000, rate: 1 };
  assert.strictEqual(expectedPosition(st, 500), 10); // scheduled start not reached
  assert.strictEqual(expectedPosition(st, 3000), 12);
  assert.strictEqual(expectedPosition({ ...st, rate: 2 }, 3000), 14);
  assert.strictEqual(expectedPosition({ ...st, playing: false }, 99999), 10);
});

test('correction: dead zone, nudge, and hard seek', () => {
  assert.strictEqual(correction(0.01).action, 'none');
  const ahead = correction(0.2);
  assert.strictEqual(ahead.action, 'nudge');
  assert.ok(ahead.rate < 1);
  const behind = correction(-0.2);
  assert.ok(behind.rate > 1);
  assert.ok(behind.rate <= 1.08 + 1e-9);
  assert.strictEqual(correction(2).action, 'seek');
  assert.strictEqual(correction(-2).action, 'seek');
});

test('formatTime', () => {
  assert.strictEqual(formatTime(0), '0:00');
  assert.strictEqual(formatTime(65), '1:05');
  assert.strictEqual(formatTime(3725), '1:02:05');
  assert.strictEqual(formatTime(NaN), '0:00');
});

test('srtToVtt converts timestamps', () => {
  const vtt = srtToVtt('1\r\n00:00:01,500 --> 00:00:03,000\r\nHi\r\n');
  assert.ok(vtt.startsWith('WEBVTT'));
  assert.ok(vtt.includes('00:00:01.500 --> 00:00:03.000'));
});

test('durationsMatch: within ±5 s is the same movie, regardless of codec/quality', () => {
  assert.ok(durationsMatch(6000, 6000));
  assert.ok(durationsMatch(6000, 6005));
  assert.ok(durationsMatch(6000, 5995));
  assert.ok(!durationsMatch(6000, 6005.5));
  assert.ok(!durationsMatch(6000, 5700));
  assert.ok(durationsMatch(0, 5700)); // my length unknown yet
});

test('lengthMismatches lists only other members with a too-different movie', () => {
  const members = [
    { id: 'me', file: { duration: 6000 } },
    { id: 'a', file: { duration: 6003 } },
    { id: 'b', file: { duration: 5400 } },
    { id: 'c', file: null },
  ];
  assert.deepStrictEqual(lengthMismatches(6000, members, 'me').map((m) => m.id), ['b']);
});
