// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
/*
 * Voice and camera. Both go directly between devices over WebRTC; the server only
 * passes on the connection messages.
 *
 * Microphone and camera are two separate channels that work the same way. Whoever turns
 * one on opens one send-only connection to every other member, and closes them all when it
 * goes off. The others just answer, so nobody has to do anything to hear or see, and two
 * sides never make offers for the same connection. Camera messages carry `media: 'cam'`;
 * voice messages carry nothing extra, which is what app 0.4 speaks.
 * android/.../sync/VoiceChat.kt speaks the same protocol.
 */
(() => {
  'use strict';
  const RETRY_MS = 3000;
  const CONNECT_TIMEOUT_MS = 20000;

  const KINDS = {
    mic: {
      canReceive: (m) => m.voice,
      // Echo cancellation keeps the movie's own sound out of the call.
      constraints: { audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true } },
      tag: {},
    },
    cam: {
      canReceive: (m) => m.camera,
      constraints: { video: { facingMode: 'user', width: { ideal: 640 }, height: { ideal: 480 }, frameRate: { ideal: 20, max: 30 } } },
      tag: { media: 'cam' },
      // Every member gets their own copy, so keep each one small.
      encodings: [{ maxBitrate: 500_000 }],
    },
  };

  /**
   * @param {'mic' | 'cam'} kind
   * @param {object} o
   * @param {(msg: object) => void} o.send           sends a message to the server
   * @param {(stream: MediaStream | null) => void} o.onChange  mine was turned on (its stream) or off
   * @param {(memberId: string) => void} o.onUnreachable       no connection to this member could be made
   * @param {(peer: object, track: MediaStreamTrack) => void} o.onTrack  a member's sound or picture arrived
   * @param {(peer: object) => void} o.onEnd         ...and is gone again
   */
  function createChannel(kind, { send, onChange, onUnreachable, onTrack, onEnd }) {
    const { canReceive, constraints, tag, encodings } = KINDS[kind];
    let iceServers = [];
    let myId = null;
    let members = [];
    let mine = null; // MediaStream while mine is on
    let pending = false;
    const outgoing = new Map(); // memberId -> peer receiving mine
    const incoming = new Map(); // memberId -> peer I receive
    const warned = new Set();

    function createPeer(map, id, sid) {
      const pc = new RTCPeerConnection({ iceServers });
      const peer = { id, sid, pc, queue: [], ready: false, closed: false, timer: null };
      pc.addEventListener('icecandidate', ({ candidate }) => {
        if (!candidate || !candidate.candidate || peer.closed) return;
        signal(peer, {
          kind: 'ice',
          candidate: candidate.candidate,
          sdpMid: candidate.sdpMid,
          sdpMLineIndex: candidate.sdpMLineIndex,
        });
      });
      closePeer(map, id);
      map.set(id, peer);
      return peer;
    }

    function closePeer(map, id) {
      const peer = map.get(id);
      if (!peer) return;
      map.delete(id);
      peer.closed = true;
      clearTimeout(peer.timer);
      peer.pc.close();
      if (map === incoming) onEnd(peer);
    }

    const closeAll = (map) => { for (const id of [...map.keys()]) closePeer(map, id); };
    const signal = (peer, data) => send({ t: 'rtc', to: peer.id, data: { sid: peer.sid, ...tag, ...data } });

    async function setRemote(peer, type, sdp) {
      await peer.pc.setRemoteDescription({ type, sdp });
      peer.ready = true;
      for (const c of peer.queue.splice(0)) addCandidate(peer, c);
    }

    function addCandidate(peer, c) {
      if (!peer.ready) return peer.queue.push(c);
      peer.pc
        .addIceCandidate({ candidate: c.candidate, sdpMid: c.sdpMid, sdpMLineIndex: c.sdpMLineIndex })
        .catch(() => {}); // one unusable route; the others are still tried
    }

    // ---- Sending ----
    function call(id) {
      const peer = createPeer(outgoing, id, Math.random().toString(36).slice(2));
      const failed = () => {
        if (peer.closed) return;
        if (!warned.has(id)) {
          warned.add(id);
          onUnreachable(id);
        }
        closePeer(outgoing, id);
        setTimeout(syncOutgoing, RETRY_MS);
      };
      peer.timer = setTimeout(failed, CONNECT_TIMEOUT_MS);
      peer.pc.addEventListener('connectionstatechange', () => {
        if (peer.pc.connectionState === 'connected') {
          clearTimeout(peer.timer);
          warned.delete(id);
        } else if (peer.pc.connectionState === 'failed') failed();
      });
      peer.pc.addTransceiver(mine.getTracks()[0], {
        direction: 'sendonly',
        streams: [mine],
        ...(encodings && { sendEncodings: encodings }),
      });
      peer.pc
        .setLocalDescription()
        .then(() => !peer.closed && signal(peer, { kind: 'offer', sdp: peer.pc.localDescription.sdp }))
        .catch(failed);
    }

    /** Matches outgoing connections to who is in the room right now. */
    function syncOutgoing() {
      const receivers = new Set(mine ? members.filter((m) => canReceive(m) && m.id !== myId).map((m) => m.id) : []);
      for (const id of [...outgoing.keys()]) if (!receivers.has(id)) closePeer(outgoing, id);
      for (const id of receivers) if (!outgoing.has(id)) call(id);
    }

    function stop() {
      if (!mine) return;
      for (const t of mine.getTracks()) t.stop();
      mine = null;
      closeAll(outgoing);
      send({ t: kind, on: false });
      onChange(null);
    }

    /** Turns mine on or off. Rejects if the browser gives no microphone or camera. */
    async function toggle() {
      if (pending) return;
      if (mine) return stop();
      if (!navigator.mediaDevices?.getUserMedia || !window.RTCPeerConnection) {
        throw new DOMException('Needs HTTPS and a browser with WebRTC', 'NotSupportedError');
      }
      pending = true;
      try {
        mine = await navigator.mediaDevices.getUserMedia(constraints);
      } finally {
        pending = false;
      }
      mine.getTracks()[0].addEventListener('ended', stop); // unplugged or permission revoked
      warned.clear();
      send({ t: kind, on: true });
      onChange(mine);
      syncOutgoing();
    }

    // ---- Receiving ----
    async function answer(from, { sid, sdp }) {
      const peer = createPeer(incoming, from, sid);
      peer.pc.addEventListener('track', ({ track }) => !peer.closed && onTrack(peer, track));
      try {
        await setRemote(peer, 'offer', sdp);
        await peer.pc.setLocalDescription();
        if (!peer.closed) signal(peer, { kind: 'answer', sdp: peer.pc.localDescription.sdp });
      } catch {
        if (!peer.closed) closePeer(incoming, from);
      }
    }

    // ---- Messages from the server ----
    function onSignal(from, data) {
      if (data.kind === 'offer') return void answer(from, data);
      const peer = [outgoing.get(from), incoming.get(from)].find((p) => p && p.sid === data.sid);
      if (!peer) return; // about a connection that's already gone
      if (data.kind === 'answer') setRemote(peer, 'answer', data.sdp).catch(() => {});
      else if (data.kind === 'ice') addCandidate(peer, data);
    }

    /** I (re)joined: everyone's ids are new, so all connections start over. */
    function onWelcome(id, servers) {
      myId = id;
      iceServers = servers || [];
      closeAll(incoming);
      closeAll(outgoing);
      if (mine) send({ t: kind, on: true });
    }

    function onMembers(list) {
      members = list;
      const sending = new Set(list.filter((m) => m[kind]).map((m) => m.id));
      for (const id of [...incoming.keys()]) if (!sending.has(id)) closePeer(incoming, id);
      syncOutgoing();
    }

    return { toggle, onSignal, onWelcome, onMembers };
  }

  /**
   * @param {object} o
   * @param {(msg: object) => void} o.send
   * @param {(on: boolean) => void} o.onMic    my mic was turned on or off
   * @param {(on: boolean) => void} o.onCam    my camera was turned on or off
   * @param {(memberId: string | null, stream: MediaStream | null) => void} o.onVideo
   *   a picture to show, or null once it's gone; memberId is null for my own camera
   * @param {(memberId: string, kind: 'mic' | 'cam') => void} o.onUnreachable
   * @param {(audio: HTMLAudioElement) => void} o.onBlocked  the browser refused to play a voice
   */
  function createVoice({ send, onMic, onCam, onVideo, onUnreachable, onBlocked }) {
    let volume = 1; // of everyone's voices, 0..1
    const audios = new Set();
    const mic = createChannel('mic', {
      send,
      onChange: (stream) => onMic(!!stream),
      onUnreachable: (id) => onUnreachable(id, 'mic'),
      onTrack(peer, track) {
        const audio = document.createElement('audio');
        audio.autoplay = true;
        audio.volume = volume;
        audio.srcObject = new MediaStream([track]);
        document.body.appendChild(audio); // Safari only plays attached elements reliably
        peer.audio = audio;
        audios.add(audio);
        audio.play().catch((err) => err.name === 'NotAllowedError' && !peer.closed && onBlocked(audio));
      },
      onEnd(peer) {
        if (!peer.audio) return;
        audios.delete(peer.audio);
        peer.audio.srcObject = null;
        peer.audio.remove();
      },
    });
    const cam = createChannel('cam', {
      send,
      onChange(stream) {
        onVideo(null, stream);
        onCam(!!stream);
      },
      onUnreachable: (id) => onUnreachable(id, 'cam'),
      onTrack: (peer, track) => onVideo(peer.id, new MediaStream([track])),
      onEnd: (peer) => onVideo(peer.id, null),
    });

    return {
      toggleMic: mic.toggle,
      toggleCam: cam.toggle,
      setVolume(v) {
        volume = v;
        for (const a of audios) a.volume = v;
      },
      onSignal(from, data) {
        if (!window.RTCPeerConnection || !data) return;
        (data.media === 'cam' ? cam : mic).onSignal(from, data);
      },
      onWelcome(id, servers) { mic.onWelcome(id, servers); cam.onWelcome(id, servers); },
      onMembers(list) { mic.onMembers(list); cam.onMembers(list); },
    };
  }

  window.createVoice = createVoice;
})();
