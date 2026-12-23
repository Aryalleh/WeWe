// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
'use strict';

const crypto = require('crypto');

/**
 * STUN/TURN servers that voice chat clients use to reach each other.
 *
 *   STUN_URLS    comma-separated; defaults to two public servers
 *   TURN_URLS    comma-separated, e.g. turn:turn.example.com:3478?transport=udp
 *   TURN_SECRET  coturn's `static-auth-secret`: each client gets its own expiring login
 *   TURN_USERNAME / TURN_CREDENTIAL   a fixed login, used when TURN_SECRET is not set
 */
const DEFAULT_STUN = 'stun:stun.l.google.com:19302,stun:stun.cloudflare.com:3478';
const TURN_TTL_SEC = 24 * 3600;

const list = (s) => String(s || '').split(',').map((x) => x.trim()).filter(Boolean);

function iceServers(env = process.env, now = Date.now()) {
  const servers = [];
  const stun = list(env.STUN_URLS ?? DEFAULT_STUN);
  if (stun.length) servers.push({ urls: stun });

  const turn = list(env.TURN_URLS);
  if (turn.length && env.TURN_SECRET) {
    const username = `${Math.floor(now / 1000) + TURN_TTL_SEC}:wewe`;
    const credential = crypto.createHmac('sha1', env.TURN_SECRET).update(username).digest('base64');
    servers.push({ urls: turn, username, credential });
  } else if (turn.length && env.TURN_USERNAME && env.TURN_CREDENTIAL) {
    servers.push({ urls: turn, username: env.TURN_USERNAME, credential: env.TURN_CREDENTIAL });
  }
  return servers;
}

module.exports = { iceServers };
