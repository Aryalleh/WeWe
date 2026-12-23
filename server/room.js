// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
'use strict';

/**
 * A Room owns the single source of truth for playback: a timeline mapping
 * from server wall-clock time to a position in the movie.
 *
 *   paused:  position(t) = state.position
 *   playing: position(t) = state.position + max(0, t - state.at) / 1000 * state.rate
 *
 * `state.at` may be slightly in the future when playback starts. That gives every
 * client a short lead time so they all press "play" at the same instant,
 * whatever their network latency.
 */

const START_LEAD_MS = 600;

class Room {
  constructor(id, now = Date.now) {
    this.id = id;
    this.now = now;
    this.members = new Map(); // memberId -> member
    this.state = { playing: false, position: 0, at: now(), rate: 1, version: 0 };
    this.autoPause = new Set(); // memberIds currently buffering that caused an auto-pause
    this.resumeAfterBuffering = false;
  }

  positionAt(t = this.now()) {
    const s = this.state;
    if (!s.playing) return s.position;
    return s.position + (Math.max(0, t - s.at) / 1000) * s.rate;
  }

  /** `voice`, `camera`: what this client can receive, so others may send it WebRTC offers for it. */
  addMember(id, name, { voice = false, camera = false } = {}) {
    const member = { id, name, file: null, buffering: false, ready: false, lastPosition: 0, voice: !!voice, mic: false, camera: !!camera, cam: false };
    this.members.set(id, member);
    return member;
  }

  removeMember(id) {
    this.members.delete(id);
    // Someone leaving while buffering shouldn't keep everyone frozen.
    return this.clearBuffering(id);
  }

  get isEmpty() {
    return this.members.size === 0;
  }

  _set(patch) {
    this.state = { ...this.state, ...patch, version: this.state.version + 1 };
    return this.state;
  }

  play() {
    const now = this.now();
    this.autoPause.clear();
    this.resumeAfterBuffering = false;
    return this._set({ playing: true, position: this.positionAt(now), at: now + START_LEAD_MS });
  }

  pause(position) {
    const now = this.now();
    this.autoPause.clear();
    this.resumeAfterBuffering = false;
    const pos = Number.isFinite(position) ? Math.max(0, position) : this.positionAt(now);
    return this._set({ playing: false, position: pos, at: now });
  }

  seek(position) {
    if (!Number.isFinite(position)) return null;
    const now = this.now();
    const pos = Math.max(0, position);
    if (this.state.playing) {
      return this._set({ position: pos, at: now + START_LEAD_MS });
    }
    return this._set({ position: pos, at: now });
  }

  setRate(rate) {
    if (!Number.isFinite(rate) || rate < 0.25 || rate > 4) return null;
    const now = this.now();
    return this._set({ position: this.positionAt(now), at: now, rate });
  }

  /**
   * A member reports it is stalling (e.g. slow disk, decoding hiccup).
   * The room pauses for everyone and resumes automatically once all
   * stalled members recover. Returns the new state if it changed.
   */
  setBuffering(id, buffering) {
    const m = this.members.get(id);
    if (!m) return null;
    m.buffering = !!buffering;
    if (buffering) {
      if (this.state.playing) {
        const now = this.now();
        this.resumeAfterBuffering = true;
        this.autoPause.add(id);
        return this._set({ playing: false, position: this.positionAt(now), at: now });
      }
      if (this.resumeAfterBuffering) this.autoPause.add(id);
      return null;
    }
    return this.clearBuffering(id);
  }

  clearBuffering(id) {
    if (!this.autoPause.delete(id)) return null;
    if (this.autoPause.size === 0 && this.resumeAfterBuffering) {
      this.resumeAfterBuffering = false;
      const now = this.now();
      return this._set({ playing: true, at: now + START_LEAD_MS });
    }
    return null;
  }

  setFile(id, file) {
    const m = this.members.get(id);
    if (!m) return;
    if (!file || typeof file !== 'object') {
      m.file = null;
      return;
    }
    m.file = {
      name: String(file.name || '').slice(0, 200),
      size: Number(file.size) || 0,
      duration: Number(file.duration) || 0,
    };
  }

  setReady(id, ready) {
    const m = this.members.get(id);
    if (m) m.ready = !!ready;
  }

  setMic(id, on) {
    const m = this.members.get(id);
    if (m) m.mic = m.voice && !!on;
  }

  setCam(id, on) {
    const m = this.members.get(id);
    if (m) m.cam = m.camera && !!on;
  }

  memberList() {
    return [...this.members.values()].map((m) => ({
      id: m.id,
      name: m.name,
      file: m.file,
      buffering: m.buffering,
      ready: m.ready,
      voice: m.voice,
      mic: m.mic,
      camera: m.camera,
      cam: m.cam,
    }));
  }

  waitingOn() {
    return [...this.autoPause].map((id) => this.members.get(id)?.name).filter(Boolean);
  }
}

module.exports = { Room, START_LEAD_MS };
