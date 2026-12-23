// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
/*
 * Voice chat. Audio goes directly between devices over WebRTC; the server only
 * passes on the connection messages.
 *
 * Whoever turns their mic on opens one send-only connection to every other member,
 * and closes them all when the mic goes off. Listeners just answer, so nobody has to
 * do anything to hear, and two sides never make offers for the same connection.
 * android/.../sync/VoiceChat.kt speaks the same protocol.
 */
(() => {
  'use strict';
  const RETRY_MS = 3000;
  const CONNECT_TIMEOUT_MS = 20000;

  /**
   * @param {object} o
   * @param {(msg: object) => void} o.send       sends a message to the server
   * @param {(on: boolean) => void} o.onMic      my mic was turned on or off
   * @param {(memberId: string) => void} o.onUnreachable  no connection to this member could be made
   * @param {(audio: HTMLAudioElement) => void} o.onBlocked  the browser refused to play a voice
   */
  function createVoice({ send, onMic, onUnreachable, onBlocked }) {
    let iceServers = [];
    let myId = null;
    let members = [];
    let mic = null; // MediaStream while my mic is on
    let pending = false;
    const outgoing = new Map(); // memberId -> peer hearing me
    const incoming = new Map(); // memberId -> peer I hear
    const warned = new Set();

    function createPeer(map, id, sid) {
      const pc = new RTCPeerConnection({ iceServers });
      const peer = { id, sid, pc, map, queue: [], ready: false, closed: false, timer: null, audio: null };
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
      if (peer.audio) {
        peer.audio.srcObject = null;
        peer.audio.remove();
      }
    }

    const closeAll = (map) => { for (const id of [...map.keys()]) closePeer(map, id); };
    const signal = (peer, data) => send({ t: 'rtc', to: peer.id, data: { sid: peer.sid, ...data } });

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

    // ---- Talking ----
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
      peer.pc.addTransceiver(mic.getAudioTracks()[0], { direction: 'sendonly', streams: [mic] });
      peer.pc
        .setLocalDescription()
        .then(() => !peer.closed && signal(peer, { kind: 'offer', sdp: peer.pc.localDescription.sdp }))
        .catch(failed);
    }

    /** Matches outgoing connections to who is in the room right now. */
    function syncOutgoing() {
      const listeners = new Set(mic ? members.filter((m) => m.voice && m.id !== myId).map((m) => m.id) : []);
      for (const id of [...outgoing.keys()]) if (!listeners.has(id)) closePeer(outgoing, id);
      for (const id of listeners) if (!outgoing.has(id)) call(id);
    }

    function stopMic() {
      if (!mic) return;
      for (const t of mic.getTracks()) t.stop();
      mic = null;
      closeAll(outgoing);
      send({ t: 'mic', on: false });
      onMic(false);
    }

    /** Turns my mic on or off. Rejects if the browser gives no microphone. */
    async function toggleMic() {
      if (pending) return;
      if (mic) return stopMic();
      if (!navigator.mediaDevices?.getUserMedia || !window.RTCPeerConnection) {
        throw new DOMException('Voice needs HTTPS and a browser with WebRTC', 'NotSupportedError');
      }
      pending = true;
      try {
        // Echo cancellation keeps the movie's own sound out of the call.
        mic = await navigator.mediaDevices.getUserMedia({
          audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true },
        });
      } finally {
        pending = false;
      }
      mic.getAudioTracks()[0].addEventListener('ended', stopMic); // unplugged or permission revoked
      warned.clear();
      send({ t: 'mic', on: true });
      onMic(true);
      syncOutgoing();
    }

    // ---- Listening ----
    async function answer(from, { sid, sdp }) {
      const peer = createPeer(incoming, from, sid);
      peer.pc.addEventListener('track', ({ track }) => {
        const audio = document.createElement('audio');
        audio.autoplay = true;
        audio.srcObject = new MediaStream([track]);
        document.body.appendChild(audio); // Safari only plays attached elements reliably
        peer.audio = audio;
        audio.play().catch((err) => err.name === 'NotAllowedError' && !peer.closed && onBlocked(audio));
      });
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
      if (!window.RTCPeerConnection || !data) return;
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
      if (mic) send({ t: 'mic', on: true });
    }

    function onMembers(list) {
      members = list;
      const talking = new Set(list.filter((m) => m.mic).map((m) => m.id));
      for (const id of [...incoming.keys()]) if (!talking.has(id)) closePeer(incoming, id);
      syncOutgoing();
    }

    return { toggleMic, onSignal, onWelcome, onMembers };
  }

  window.createVoice = createVoice;
})();
