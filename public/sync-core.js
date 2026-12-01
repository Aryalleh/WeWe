// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
/*
 * Pure sync math shared by the browser client and the tests.
 * Works as a browser global (window.SyncCore) and as a CommonJS module.
 */
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.SyncCore = factory();
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  /**
   * Estimates offset = serverClock - localClock from NTP-style ping samples.
   * The samples with the lowest round-trip times have the least queuing
   * noise, so the estimate uses the median offset among the fastest third.
   */
  class ClockSync {
    constructor(maxSamples = 30) {
      this.maxSamples = maxSamples;
      this.samples = [];
      this.offset = 0;
      this.rtt = Infinity;
    }

    /** t0 = local send time, ts = server time, t1 = local receive time */
    addSample(t0, ts, t1) {
      const rtt = t1 - t0;
      if (!(rtt >= 0)) return;
      const offset = ts - (t0 + rtt / 2);
      this.samples.push({ rtt, offset });
      if (this.samples.length > this.maxSamples) this.samples.shift();
      const best = [...this.samples]
        .sort((a, b) => a.rtt - b.rtt)
        .slice(0, Math.max(1, Math.ceil(this.samples.length / 3)));
      const offsets = best.map((s) => s.offset).sort((a, b) => a - b);
      this.offset = offsets[Math.floor(offsets.length / 2)];
      this.rtt = best[0].rtt;
    }

    get calibrated() {
      return this.samples.length >= 5;
    }

    serverNow(localNow) {
      return localNow + this.offset;
    }
  }

  /** Expected movie position (seconds) at the given server time. */
  function expectedPosition(state, serverNow) {
    if (!state) return 0;
    if (!state.playing) return state.position;
    return state.position + (Math.max(0, serverNow - state.at) / 1000) * (state.rate || 1);
  }

  /**
   * Decides how to correct local playback toward the expected position.
   * drift = local - expected (seconds; positive means we're ahead).
   *  - big drift: hard seek
   *  - small drift: nudge playbackRate so we glide back unnoticed
   *  - tiny drift: leave it alone
   */
  const HARD_SEEK = 0.75;
  const DEAD_ZONE = 0.04;
  const MAX_NUDGE = 0.08;

  function correction(drift, baseRate = 1) {
    const abs = Math.abs(drift);
    if (abs > HARD_SEEK) return { action: 'seek' };
    if (abs < DEAD_ZONE) return { action: 'none', rate: baseRate };
    const nudge = Math.min(MAX_NUDGE, abs * 0.5);
    return { action: 'nudge', rate: baseRate * (drift > 0 ? 1 - nudge : 1 + nudge) };
  }

  /**
   * "Same movie" check: only the running time matters (codec, quality and file size
   * don't). Copies within ±5 s of each other are considered the same movie.
   */
  const DURATION_TOLERANCE = 5;

  function durationsMatch(a, b) {
    if (!(a > 0) || !(b > 0)) return true; // unknown yet: don't warn
    return Math.abs(a - b) <= DURATION_TOLERANCE;
  }

  /** Other members whose movie length differs from mine by more than the tolerance. */
  function lengthMismatches(myDuration, members, myId) {
    return members.filter(
      (m) => m.id !== myId && m.file && m.file.duration > 0 && !durationsMatch(myDuration, m.file.duration),
    );
  }

  function formatTime(sec) {
    if (!Number.isFinite(sec) || sec < 0) sec = 0;
    const h = Math.floor(sec / 3600);
    const m = Math.floor((sec % 3600) / 60);
    const s = Math.floor(sec % 60);
    const mm = String(m).padStart(h ? 2 : 1, '0');
    const ss = String(s).padStart(2, '0');
    return h ? `${h}:${mm}:${ss}` : `${mm}:${ss}`;
  }

  /** Converts SubRip (.srt) text to WebVTT. */
  function srtToVtt(srt) {
    const body = srt
      .replace(/^﻿/, '')
      .replace(/\r\n?/g, '\n')
      .replace(/(\d{2}:\d{2}:\d{2}),(\d{3})/g, '$1.$2');
    return 'WEBVTT\n\n' + body;
  }

  return {
    ClockSync, expectedPosition, correction, formatTime, srtToVtt,
    durationsMatch, lengthMismatches, DURATION_TOLERANCE, HARD_SEEK, DEAD_ZONE,
  };
});
