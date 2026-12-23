// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
/* WeWe client: local playback that follows the room's shared timeline. */
(() => {
  'use strict';
  const { ClockSync, expectedPosition, correction, formatTime, srtToVtt, durationsMatch, lengthMismatches, DURATION_TOLERANCE } = window.SyncCore;

  const $ = (id) => document.getElementById(id);
  const video = $('video');

  // ---------- App state ----------
  const app = {
    ws: null,
    myId: null,
    roomId: null,
    name: null,
    state: null, // room playback state from server
    members: [],
    myFile: null, // { name, size, duration }
    ackedMismatches: new Set(), // length warnings the user already dismissed
    clock: new ClockSync(),
    seekingUntil: 0, // ignore drift checks briefly after a hard seek
    startTimer: null,
    bufferingTimer: null,
    reportedBuffering: false,
    reconnectDelay: 500,
    userSeeking: false,
    blocked: false, // autoplay blocked by browser
  };

  // Phones: too little room for the participants list and the chat at once.
  const compact = matchMedia('(max-width: 820px) and (orientation: portrait), (max-height: 520px)');

  // ---------- Landing ----------
  const params = new URLSearchParams(location.search);
  const pathRoom = location.pathname.startsWith('/r/') ? decodeURIComponent(location.pathname.slice(3)) : '';
  $('roomInput').value = pathRoom || params.get('room') || '';
  try { $('nameInput').value = localStorage.getItem('wewe:name') || ''; } catch {}

  // On Android, offer to continue in the app. If App Links are verified, tapping the
  // invite link already opened the app; this covers browsers that didn't hand it off.
  if (/Android/i.test(navigator.userAgent)) {
    $('androidBox').classList.remove('hidden');
    $('openApp').addEventListener('click', (e) => {
      e.preventDefault();
      const room = $('roomInput').value.trim().toLowerCase().replace(/[^a-z0-9-]/g, '-');
      const path = room.length >= 3 ? `/r/${encodeURIComponent(room)}` : '/';
      const fallback = encodeURIComponent(location.origin + '/download');
      location.href = `intent://${location.host}${path}#Intent;scheme=https;package=app.wewe;S.browser_fallback_url=${fallback};end`;
    });
  }

  function randomRoom() {
    const words = ['popcorn', 'velvet', 'reel', 'matinee', 'cinema', 'starlit', 'encore', 'nacho', 'sofa', 'midnight'];
    const w = words[Math.floor(Math.random() * words.length)];
    return `${w}-${Math.random().toString(36).slice(2, 7)}`;
  }

  $('joinBtn').addEventListener('click', join);
  for (const id of ['nameInput', 'roomInput']) {
    $(id).addEventListener('keydown', (e) => e.key === 'Enter' && join());
  }

  function join() {
    const name = $('nameInput').value.trim() || 'Guest';
    let room = $('roomInput').value.trim().toLowerCase().replace(/[^a-z0-9-]/g, '-');
    if (room.length < 3) room = randomRoom();
    try { localStorage.setItem('wewe:name', name); } catch {}
    app.name = name;
    app.roomId = room;
    history.replaceState(null, '', `/r/${encodeURIComponent(room)}`);
    $('roomName').textContent = room;
    $('landing').classList.add('hidden');
    $('roomScreen').classList.remove('hidden');
    connect();
  }

  // ---------- Networking ----------
  function connect() {
    const proto = location.protocol === 'https:' ? 'wss' : 'ws';
    const ws = new WebSocket(`${proto}://${location.host}/ws`);
    app.ws = ws;
    setConn('Connecting…', 'warn');

    ws.addEventListener('open', () => {
      app.reconnectDelay = 500;
      // Burst of pings for fast clock calibration, then keep sampling.
      for (let i = 0; i < 8; i++) setTimeout(ping, i * 120);
      send({ t: 'join', room: app.roomId, name: app.name, voice: true, camera: true });
    });
    ws.addEventListener('message', (e) => {
      let msg;
      try { msg = JSON.parse(e.data); } catch { return; }
      handle(msg);
    });
    ws.addEventListener('close', () => {
      if (app.ws !== ws) return;
      setConn('Disconnected. Reconnecting…', 'bad');
      setTimeout(connect, app.reconnectDelay);
      app.reconnectDelay = Math.min(app.reconnectDelay * 2, 8000);
    });
  }

  function send(msg) {
    if (app.ws && app.ws.readyState === WebSocket.OPEN) app.ws.send(JSON.stringify(msg));
  }

  function ping() {
    send({ t: 'ping', c: Date.now() });
  }
  setInterval(ping, 3000);

  function setConn(text, cls) {
    const el = $('connStatus');
    el.textContent = text;
    el.className = `small ${cls || ''}`;
  }

  function handle(msg) {
    switch (msg.t) {
      case 'pong': {
        app.clock.addSample(msg.c, msg.s, Date.now());
        updateConnLabel();
        break;
      }
      case 'welcome': {
        app.myId = msg.id;
        voice.onWelcome(msg.id, msg.iceServers);
        setMembers(msg.members);
        applyState(msg.state);
        // Re-announce the local file after a reconnect.
        if (app.myFile) {
          send({ t: 'file', file: app.myFile });
          send({ t: 'ready', ready: true });
        }
        addChat({ system: true, text: `You joined "${msg.room}". Share the invite link with your people.` });
        break;
      }
      case 'state': {
        applyState(msg.state);
        if (msg.by && msg.reason) {
          if (msg.reason === 'buffering') showBanner(`⏳ Waiting for ${msg.waitingOn?.join(', ') || msg.by}…`);
          else if (msg.reason === 'resumed') showBanner('▶ Everyone caught up. Resuming', 1800);
          else showBanner(`${msg.by} ${msg.reason}${msg.reason === 'seeked' ? ` to ${formatTime(msg.state.position)}` : ''}`, 1800);
        }
        break;
      }
      case 'members':
        setMembers(msg.members);
        break;
      case 'chat':
        addChat(msg);
        popChat(msg);
        break;
      case 'rtc':
        voice.onSignal(msg.from, msg.data);
        break;
      case 'reaction':
        floatReaction(msg.emoji, msg.from);
        break;
      case 'error':
        setConn(msg.error, 'bad');
        break;
    }
  }

  function updateConnLabel() {
    const c = app.clock;
    if (!c.calibrated) return setConn('Syncing clocks…', 'warn');
    const quality = c.rtt < 150 ? 'ok' : c.rtt < 400 ? 'warn' : 'bad';
    setConn(`● Connected · latency ${Math.round(c.rtt)} ms`, quality);
  }

  // ---------- Applying the shared timeline ----------
  const serverNow = () => app.clock.serverNow(Date.now());

  function applyState(state) {
    if (!state) return;
    if (app.state && state.version < app.state.version) return; // stale
    app.state = state;
    $('rate').value = String(state.rate || 1);
    clearTimeout(app.startTimer);
    if (!hasVideo()) return renderControls();

    const target = expectedPosition(state, serverNow());
    if (!state.playing) {
      video.pause();
      if (Math.abs(video.currentTime - target) > 0.05) hardSeek(target);
    } else {
      const wait = state.at - serverNow();
      if (wait > 0) {
        // Scheduled start: park on the start frame, then begin together.
        video.pause();
        if (Math.abs(video.currentTime - state.position) > 0.05) hardSeek(state.position);
        app.startTimer = setTimeout(() => startPlayback(), wait);
      } else {
        if (Math.abs(video.currentTime - target) > 0.25) hardSeek(target);
        startPlayback();
      }
    }
    renderControls();
  }

  function startPlayback() {
    if (!app.state?.playing || !hasVideo()) return;
    video.playbackRate = app.state.rate || 1;
    const p = video.play();
    if (p && p.catch) {
      p.then(() => {
        app.blocked = false;
        $('unlockOverlay').classList.add('hidden');
      }).catch((err) => {
        if (err && err.name === 'NotAllowedError') {
          app.blocked = true;
          $('unlockOverlay').classList.remove('hidden');
        }
      });
    }
  }

  function hardSeek(t) {
    const dur = video.duration;
    if (Number.isFinite(dur) && t > dur) t = dur;
    app.seekingUntil = performance.now() + 1500;
    video.currentTime = Math.max(0, t);
  }

  video.addEventListener('seeked', () => {
    app.seekingUntil = performance.now() + 300;
  });

  // Drift correction loop: keeps local playback glued to the shared timeline.
  setInterval(() => {
    const s = app.state;
    if (!s || !hasVideo() || app.userSeeking) return;
    const now = serverNow();
    let target = expectedPosition(s, now);
    const dur = video.duration;
    if (Number.isFinite(dur)) target = Math.min(target, dur);
    const drift = video.currentTime - target;
    showDrift(s.playing && now >= s.at ? drift : null);

    if (!s.playing) {
      if (!video.paused) video.pause();
      // Line up on the same frame while paused.
      if (Math.abs(drift) > 0.05 && !video.seeking && performance.now() >= app.seekingUntil) hardSeek(target);
      return;
    }
    if (now < s.at) return; // waiting for scheduled start
    if (performance.now() < app.seekingUntil || video.seeking) return;
    if (Number.isFinite(dur) && target >= dur) return; // movie over

    if (video.paused && !app.blocked && !video.ended) startPlayback();

    const base = s.rate || 1;
    const c = correction(drift, base);
    if (c.action === 'seek') {
      // Seek slightly ahead to compensate for seek latency.
      hardSeek(target + 0.1);
      video.playbackRate = base;
    } else if (Math.abs(video.playbackRate - c.rate) > 0.001) {
      video.playbackRate = c.rate;
    }
  }, 250);

  function showDrift(drift) {
    const el = $('syncInfo');
    if (drift == null) return (el.textContent = '');
    const ms = Math.round(drift * 1000);
    const abs = Math.abs(ms);
    el.textContent = abs < 60 ? '● in sync' : `${ms > 0 ? '+' : ''}${ms} ms`;
    el.className = `small ${abs < 60 ? 'ok' : abs < 400 ? 'warn' : 'bad'}`;
  }

  // Local stall detection: if *my* playback stalls, pause the room for everyone.
  video.addEventListener('waiting', () => {
    clearTimeout(app.bufferingTimer);
    app.bufferingTimer = setTimeout(() => {
      if (app.state?.playing && (video.readyState < 3) && !app.reportedBuffering) {
        app.reportedBuffering = true;
        send({ t: 'buffering', buffering: true });
      }
    }, 900);
  });
  const recovered = () => {
    clearTimeout(app.bufferingTimer);
    if (app.reportedBuffering) {
      app.reportedBuffering = false;
      send({ t: 'buffering', buffering: false });
    }
  };
  video.addEventListener('canplay', recovered);
  video.addEventListener('playing', recovered);

  // ---------- Local file handling ----------
  const hasVideo = () => !!video.src && video.readyState >= 1;

  $('fileInput').addEventListener('change', (e) => {
    const f = e.target.files[0];
    if (f) loadFile(f);
    e.target.value = '';
  });
  $('changeFile').addEventListener('click', () => $('fileInput').click());

  const overlay = $('fileOverlay');
  overlay.addEventListener('dragover', (e) => { e.preventDefault(); overlay.classList.add('dragging'); });
  overlay.addEventListener('dragleave', () => overlay.classList.remove('dragging'));
  overlay.addEventListener('drop', (e) => {
    e.preventDefault();
    overlay.classList.remove('dragging');
    const f = e.dataTransfer.files[0];
    if (f) loadFile(f);
  });

  async function loadFile(file) {
    if (video.src) URL.revokeObjectURL(video.src);
    video.src = URL.createObjectURL(file);
    send({ t: 'ready', ready: false });
    showBanner(`Loading ${file.name}…`);

    const meta = await new Promise((resolve) => {
      const ok = () => { cleanup(); resolve(true); };
      const fail = () => { cleanup(); resolve(false); };
      const cleanup = () => { video.removeEventListener('loadedmetadata', ok); video.removeEventListener('error', fail); };
      video.addEventListener('loadedmetadata', ok);
      video.addEventListener('error', fail);
    });
    if (!meta) {
      showBanner(`⚠ Your browser can't play this file. Try MP4 (H.264/AAC) or WebM.`, 6000);
      overlay.classList.remove('hidden');
      return;
    }
    overlay.classList.add('hidden');
    app.myFile = { name: file.name, size: file.size, duration: video.duration };
    send({ t: 'file', file: app.myFile });
    send({ t: 'ready', ready: true });
    showBanner(`✓ ${file.name} ready`, 1800);
    applyState(app.state);
    setMembers(app.members); // re-check lengths against everyone with my new file
  }

  // Subtitles
  $('subInput').addEventListener('change', async (e) => {
    const f = e.target.files[0];
    e.target.value = '';
    if (!f) return;
    let text = await f.text();
    if (!/^﻿?WEBVTT/.test(text)) text = srtToVtt(text);
    for (const t of video.querySelectorAll('track')) { URL.revokeObjectURL(t.src); t.remove(); }
    const track = document.createElement('track');
    track.kind = 'subtitles';
    track.label = f.name;
    track.default = true;
    track.src = URL.createObjectURL(new Blob([text], { type: 'text/vtt' }));
    video.appendChild(track);
    track.track.mode = 'showing';
    showBanner(`Subtitles loaded: ${f.name}`, 1800);
  });

  // ---------- Controls (these send intents to the server, they don't play locally) ----------
  const currentPos = () => (app.state ? expectedPosition(app.state, serverNow()) : 0);

  function togglePlay() {
    if (!app.state) return;
    if (!app.myFile) return showBanner('Pick your movie file first', 2000);
    if (app.state.playing) send({ t: 'control', action: 'pause', position: video.currentTime });
    else send({ t: 'control', action: 'play' });
  }
  function seekTo(t) {
    const dur = video.duration || 0;
    send({ t: 'control', action: 'seek', position: Math.max(0, Math.min(t, dur || t)) });
  }

  $('playBtn').addEventListener('click', togglePlay);
  video.addEventListener('click', togglePlay);
  video.addEventListener('dblclick', toggleFullscreen);
  $('back10').addEventListener('click', () => seekTo(currentPos() - 10));
  $('fwd10').addEventListener('click', () => seekTo(currentPos() + 10));
  $('rate').addEventListener('change', (e) => send({ t: 'control', action: 'rate', rate: Number(e.target.value) }));

  // Two volumes: the movie's and everyone's voices. Both are remembered on this device.
  const volBtn = $('volBtn');
  volBtn.addEventListener('click', () => volBtn.setAttribute('aria-expanded', String(volBtn.getAttribute('aria-expanded') !== 'true')));
  function volumeSlider(id, apply) {
    const slider = $(id);
    try { slider.value = localStorage.getItem(`wewe:${id}`) ?? '1'; } catch {}
    const show = (v) => { $(`${id}Pct`).textContent = `${Math.round(v * 100)}%`; apply(v); };
    show(Number(slider.value));
    slider.addEventListener('input', () => {
      show(Number(slider.value));
      try { localStorage.setItem(`wewe:${id}`, slider.value); } catch {}
    });
  }
  function rememberedCheckbox(id, apply) {
    const box = $(id);
    try { box.checked = localStorage.getItem(`wewe:${id}`) !== 'off'; } catch {}
    apply(box.checked);
    box.addEventListener('change', () => {
      apply(box.checked);
      try { localStorage.setItem(`wewe:${id}`, box.checked ? 'on' : 'off'); } catch {}
    });
  }

  // The movie gets quieter while someone talks, so their words come through.
  const movie = { volume: 1, dip: true, talking: false, timer: null };
  function fadeMovie() {
    clearInterval(movie.timer);
    movie.timer = setInterval(() => {
      const target = movie.volume * (movie.dip && movie.talking ? 0.35 : 1);
      const step = target < video.volume ? 0.2 : 0.04; // down fast, back up gently
      const diff = target - video.volume;
      if (Math.abs(diff) <= step) { video.volume = target; clearInterval(movie.timer); }
      else video.volume += Math.sign(diff) * step;
    }, 30);
  }
  volumeSlider('volume', (v) => { movie.volume = v; video.muted = false; fadeMovie(); });
  rememberedCheckbox('dipMovie', (on) => { movie.dip = on; fadeMovie(); });
  $('fsBtn').addEventListener('click', toggleFullscreen);

  const seek = $('seek');
  seek.addEventListener('input', () => {
    app.userSeeking = true;
    const dur = video.duration || 0;
    $('time').textContent = `${formatTime((seek.value / 1000) * dur)} / ${formatTime(dur)}`;
  });
  seek.addEventListener('change', () => {
    app.userSeeking = false;
    seekTo((seek.value / 1000) * (video.duration || 0));
  });

  $('unlockBtn').addEventListener('click', () => {
    app.blocked = false;
    $('unlockOverlay').classList.add('hidden');
    applyState(app.state);
  });

  function toggleFullscreen() {
    const el = $('playerWrap');
    if (document.fullscreenElement) document.exitFullscreen();
    else el.requestFullscreen?.();
  }

  document.addEventListener('keydown', (e) => {
    if ($('roomScreen').classList.contains('hidden')) return;
    if (['INPUT', 'TEXTAREA', 'SELECT'].includes(document.activeElement?.tagName) && document.activeElement.type !== 'range') return;
    if (e.code === 'Space') { e.preventDefault(); togglePlay(); }
    else if (e.key === 'ArrowLeft') { e.preventDefault(); seekTo(currentPos() - 10); }
    else if (e.key === 'ArrowRight') { e.preventDefault(); seekTo(currentPos() + 10); }
    else if (e.key === 'f') toggleFullscreen();
    else if (e.key === 'v') toggleMic();
    else if (e.key === 'c' && !e.ctrlKey && !e.metaKey) toggleCam();
    else if (e.key === 'm') video.muted = !video.muted;
  });

  function renderControls() {
    const playing = !!app.state?.playing;
    $('playBtn').textContent = playing ? '❚❚' : '▶';
    const dur = video.duration;
    const pos = hasVideo() ? video.currentTime : currentPos();
    if (!app.userSeeking) {
      $('time').textContent = `${formatTime(pos)} / ${formatTime(dur)}`;
      seek.value = Number.isFinite(dur) && dur > 0 ? String(Math.round((pos / dur) * 1000)) : '0';
    }
  }
  setInterval(renderControls, 250);

  // Auto-hide controls while watching.
  let idleTimer;
  const wrap = $('playerWrap');
  const wake = () => {
    wrap.classList.remove('idle');
    clearTimeout(idleTimer);
    idleTimer = setTimeout(() => app.state?.playing && wrap.classList.add('idle'), 2500);
  };
  wrap.addEventListener('mousemove', wake);
  wrap.addEventListener('touchstart', wake, { passive: true });

  // ---------- Members ----------
  const membersToggle = $('membersToggle');
  const showMembers = (show) => membersToggle.setAttribute('aria-expanded', String(show));
  showMembers(!compact.matches);
  compact.addEventListener('change', () => showMembers(!compact.matches));
  membersToggle.addEventListener('click', () => showMembers(membersToggle.getAttribute('aria-expanded') !== 'true'));

  function setMembers(list) {
    app.members = list;
    voice.onMembers(list);
    const talking = list.filter((m) => m.mic).map((m) => m.name);
    membersToggle.textContent = `WATCHING · ${list.length}${talking.length ? ` · 🎤 ${talking.join(', ')}` : ''}`;
    const ul = $('members');
    ul.innerHTML = '';
    const mine = app.myFile;
    for (const m of list) {
      const li = document.createElement('li');
      const isMe = m.id === app.myId;
      let status;
      if (!m.file) status = '<span class="warn">○ no file yet</span>';
      else if (isMe || !mine) status = `<span class="${m.ready ? 'ok' : 'warn'}">● ${m.ready ? 'ready' : 'loading'}</span>`;
      else if (durationsMatch(mine.duration, m.file.duration)) status = '<span class="ok">✓ same movie</span>';
      else status = `<span class="bad">⚠ length differs by ${formatTime(Math.round(Math.abs(m.file.duration - mine.duration)))}</span>`;
      if (m.buffering) status += ' <span class="warn">· buffering</span>';
      li.innerHTML = `
        <div class="name"></div>
        <div class="small">${status}</div>
        ${m.file ? '<div class="file"></div>' : ''}`;
      li.querySelector('.name').textContent = m.name;
      if (m.mic) li.querySelector('.name').append(' 🎤');
      if (m.cam) li.querySelector('.name').append(' 📷');
      if (isMe) li.querySelector('.name').insertAdjacentHTML('beforeend', ' <span class="me">(you)</span>');
      if (m.file) li.querySelector('.file').textContent = m.file.name;
      ul.appendChild(li);
    }
    checkLengths();
  }

  // ---------- Movie length check ----------
  // Only the running time is compared, so different codecs/qualities are fine.
  // A difference over the tolerance shows a pop-up once; users can still watch together.
  const lengthDialog = $('lengthDialog');
  let pendingAcks = [];
  const ackKey = (m, mine) => `${m.id}|${Math.round(m.file.duration)}|${Math.round(mine.duration)}`;

  function checkLengths() {
    const mine = app.myFile;
    if (!mine || lengthDialog.open) return;
    const fresh = lengthMismatches(mine.duration, app.members, app.myId).filter((m) => !app.ackedMismatches.has(ackKey(m, mine)));
    if (!fresh.length) return;
    pendingAcks = fresh.map((m) => ackKey(m, mine));
    const list = $('lengthList');
    list.innerHTML = '';
    for (const m of fresh) {
      const diff = m.file.duration - mine.duration;
      const li = document.createElement('li');
      li.textContent = `${m.name}: ${formatTime(m.file.duration)} (${formatTime(Math.round(Math.abs(diff)))} ${diff > 0 ? 'longer' : 'shorter'} than yours)`;
      list.appendChild(li);
    }
    $('lengthMine').textContent = formatTime(mine.duration);
    $('lengthTolerance').textContent = DURATION_TOLERANCE;
    lengthDialog.showModal();
  }

  function ackLengths() {
    for (const k of pendingAcks) app.ackedMismatches.add(k);
    pendingAcks = [];
    lengthDialog.close();
  }
  $('lengthIgnore').addEventListener('click', ackLengths);
  $('lengthRepick').addEventListener('click', () => { ackLengths(); $('fileInput').click(); });
  lengthDialog.addEventListener('cancel', () => { for (const k of pendingAcks) app.ackedMismatches.add(k); pendingAcks = []; });

  // ---------- Voice & camera ----------
  const memberName = (id) => app.members.find((m) => m.id === id)?.name || 'someone';
  const voice = window.createVoice({
    send,
    onMic(on) {
      for (const b of document.querySelectorAll('.mic-btn')) {
        b.setAttribute('aria-pressed', String(on));
        b.title = `Turn ${on ? 'off' : 'on'} your microphone (v)`;
      }
      const deaf = app.members.filter((m) => !m.voice).map((m) => m.name);
      if (!on) showBanner('Microphone off', 1500);
      else if (deaf.length) showBanner(`🎤 Mic on. ${deaf.join(', ')} can't hear you until they update WeWe`, 5000);
      else showBanner('🎤 Mic on. Everyone in the room can hear you', 2500);
    },
    onCam(on) {
      for (const b of document.querySelectorAll('.cam-btn')) {
        b.setAttribute('aria-pressed', String(on));
        b.title = `Turn ${on ? 'off' : 'on'} your camera (c)`;
      }
      const blind = app.members.filter((m) => !m.camera).map((m) => m.name);
      if (!on) showBanner('Camera off', 1500);
      else if (blind.length) showBanner(`📷 Camera on. ${blind.join(', ')} can't see you until they update WeWe`, 5000);
      else showBanner('📷 Camera on. Everyone in the room can see you', 2500);
    },
    onVideo: showCam,
    onTalking(on) { movie.talking = on; fadeMovie(); },
    onUnreachable: (id, kind) =>
      showBanner(`⚠ Can't connect your ${kind === 'cam' ? 'camera' : 'voice'} to ${memberName(id)}. Still trying…`, 5000),
    onBlocked(audio) {
      showBanner('🔊 Tap anywhere to hear the others', 5000);
      document.addEventListener('click', () => audio.play().catch(() => {}), { once: true });
    },
  });

  async function toggleMedia(toggle, device) {
    try {
      await toggle();
    } catch (err) {
      const why = {
        NotAllowedError: `Allow ${device} access for this site in your browser, then try again`,
        NotFoundError: `No ${device} found`,
        NotSupportedError: `The ${device} needs an HTTPS address and an up-to-date browser`,
      }[err.name];
      showBanner(`⚠ ${why || `Couldn't start the ${device}`}`, 5000);
    }
  }
  volumeSlider('voiceVolume', voice.setVolume);
  rememberedCheckbox('noiseCancel', (on) => toggleMedia(() => voice.setNoiseCancelling(on), 'microphone'));

  const toggleMic = () => toggleMedia(voice.toggleMic, 'microphone');
  const toggleCam = () => toggleMedia(voice.toggleCam, 'camera');
  for (const b of document.querySelectorAll('.mic-btn')) b.addEventListener('click', toggleMic);
  for (const b of document.querySelectorAll('.cam-btn')) b.addEventListener('click', toggleCam);

  const cams = $('cams');
  const camTiles = new Map(); // memberId, or null for mine -> tile

  /** Adds, replaces or (without a stream) removes someone's picture. */
  function showCam(id, stream) {
    camTiles.get(id)?.remove();
    camTiles.delete(id);
    if (stream) {
      const tile = document.createElement('div');
      tile.className = id === null ? 'cam mine' : 'cam';
      const v = document.createElement('video');
      v.muted = true; // voices come over their own connection
      v.autoplay = true;
      v.playsInline = true;
      v.srcObject = stream;
      const name = document.createElement('span');
      name.textContent = id === null ? 'You' : memberName(id);
      tile.append(v, name);
      camTiles.set(id, tile);
      cams.appendChild(tile);
      v.play().catch(() => {});
    }
    const n = camTiles.size;
    cams.classList.toggle('hidden', n === 0);
    cams.style.setProperty('--cols', n <= 3 ? Math.max(n, 1) : Math.ceil(n / 2));
    $('roomScreen').classList.toggle('with-cams', n > 0);
  }

  // Only the player goes fullscreen, so the cameras move into it and back out.
  document.addEventListener('fullscreenchange', () => {
    if (document.fullscreenElement) wrap.appendChild(cams);
    else $('stage').after(cams);
    for (const v of cams.querySelectorAll('video')) v.play().catch(() => {}); // moving pauses them
  });

  // ---------- Chat & reactions ----------
  /** Shows a message over the movie, for when the chat itself is hidden or small. */
  function popChat(msg) {
    if (msg.system || !(compact.matches || document.fullscreenElement)) return;
    const pops = $('chatPops');
    const div = document.createElement('div');
    const b = document.createElement('b');
    b.textContent = msg.from + ': ';
    div.append(b, msg.text);
    pops.appendChild(div);
    while (pops.children.length > 3) pops.firstChild.remove();
    setTimeout(() => div.remove(), 4500);
  }

  function addChat(msg) {
    const chat = $('chat');
    const div = document.createElement('div');
    if (msg.system) {
      div.className = 'sys';
      div.textContent = msg.text;
    } else {
      div.className = 'msg';
      const b = document.createElement('b');
      b.textContent = msg.from + ': ';
      div.append(b, document.createTextNode(msg.text));
    }
    const atBottom = chat.scrollTop + chat.clientHeight >= chat.scrollHeight - 20;
    chat.appendChild(div);
    if (atBottom) chat.scrollTop = chat.scrollHeight;
  }

  $('chatForm').addEventListener('submit', (e) => {
    e.preventDefault();
    const input = $('chatInput');
    const text = input.value.trim();
    if (text) send({ t: 'chat', text });
    input.value = '';
  });

  for (const btn of document.querySelectorAll('[data-emoji]')) {
    btn.addEventListener('click', () => send({ t: 'reaction', emoji: btn.dataset.emoji }));
  }

  function floatReaction(emoji, from) {
    const el = document.createElement('div');
    el.className = 'float';
    el.style.left = `${10 + Math.random() * 80}%`;
    el.textContent = emoji;
    const small = document.createElement('small');
    small.textContent = from;
    el.appendChild(small);
    $('reactions').appendChild(el);
    setTimeout(() => el.remove(), 2700);
  }

  // ---------- Misc UI ----------
  let bannerTimer;
  function showBanner(text, ms) {
    const b = $('banner');
    b.textContent = text;
    b.classList.remove('hidden');
    clearTimeout(bannerTimer);
    if (ms) bannerTimer = setTimeout(() => b.classList.add('hidden'), ms);
  }

  $('copyLink').addEventListener('click', async () => {
    const link = `${location.origin}/r/${encodeURIComponent(app.roomId)}`;
    try {
      await navigator.clipboard.writeText(link);
      showBanner('Invite link copied', 1500);
    } catch {
      prompt('Copy this invite link:', link);
    }
  });
})();
