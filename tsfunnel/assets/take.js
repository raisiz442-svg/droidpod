const $ = id => document.getElementById(id);
const labels = JSON.parse(document.body.dataset.labels);
const setupOnly = location.hash === '#setup';
const request = setupOnly ? '' : location.hash.slice(1);
let live = null;
let visibilityEpoch = 0;

async function post(path, data, keepalive = false) {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 12000);
  try {
    const res = await fetch('/take/' + path, {
      method: 'POST', mode: 'same-origin', credentials: 'same-origin', cache: 'no-store',
      headers: {'Content-Type': 'application/json'}, body: JSON.stringify(data),
      signal: controller.signal, redirect: 'error', keepalive,
    });
    const body = await res.json();
    if (!res.ok || body.error) throw new Error(body.error || 'failed');
    return body;
  } finally {
    clearTimeout(timeout);
  }
}

function notice(text, error = false) {
  $('notice').textContent = text;
  $('notice').hidden = !text;
  $('notice').classList.toggle('error', error);
}

function gate(panel, message, error = false) {
  $('viewer').hidden = true;
  $('gate').hidden = false;
  for (const id of ['login', 'ready', 'retry', 'direct']) $(id).hidden = id !== panel;
  notice(message, error);
}

function gateError(err) {
  switch (err.message) {
    case 'unauthorized': return gate('login', '');
    case 'server_paused': return gate('retry', labels.err_paused, true);
    case 'request_expired': return gate('direct', labels.take_expired, true);
    case 'busy': return gate('retry', labels.take_busy, true);
    default: return gate('retry', labels.take_offline, true);
  }
}

async function status() {
  gate('', labels.take_connecting);
  try {
    const info = await post('api/status', {request});
    if (info.paused) throw new Error('server_paused');
    if (info.state === 'active') throw new Error('busy');
    const reconnect = info.state === 'disconnected';
    $('request').hidden = !info.client;
    $('client').textContent = info.client || '';
    $('claim').textContent = reconnect ? labels.take_reconnect : labels.take_claim;
    $('setup').open = setupOnly;
    gate('ready', reconnect ? labels.take_check : '');
    if (setupOnly) {
      $('direct').hidden = false;
      $('start').hidden = true;
      $('register').classList.add('primary');
    }
  } catch (err) {
    gateError(err);
  }
}

// Safari versions without WebAuthn JSON helpers need the binary fields
// converted explicitly. Leave authenticator transports and algorithms intact.
function decode(value) {
  return Uint8Array.from(atob(value.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0));
}

function encode(value) {
  let bytes = '';
  for (const n of new Uint8Array(value)) bytes += String.fromCharCode(n);
  return btoa(bytes).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function options(raw, register) {
  const parse = register ? PublicKeyCredential.parseCreationOptionsFromJSON : PublicKeyCredential.parseRequestOptionsFromJSON;
  if (parse) return parse.call(PublicKeyCredential, raw);
  raw.challenge = decode(raw.challenge);
  if (register) raw.user.id = decode(raw.user.id);
  for (const key of ['excludeCredentials', 'allowCredentials']) {
    for (const c of raw[key] || []) c.id = decode(c.id);
  }
  return raw;
}

function credentialJSON(key) {
  if (key.toJSON) return key.toJSON();
  const response = {};
  for (const k of ['clientDataJSON', 'attestationObject', 'authenticatorData', 'signature', 'userHandle']) {
    if (key.response[k]) response[k] = encode(key.response[k]);
  }
  if (key.response.getTransports) response.transports = key.response.getTransports();
  return {type: key.type, id: key.id, rawId: encode(key.rawId), response,
    clientExtensionResults: key.getClientExtensionResults()};
}

async function authenticate(op) {
  const buttons = document.querySelectorAll('#gate button');
  buttons.forEach(b => b.disabled = true);
  notice(labels.take_connecting);
  try {
    if (op === 'pair') {
      const pairing_code = $('code').value.replace(/ /g, '');
      $('code').value = '';
      await post('auth/pair', {pairing_code});
    } else {
      if (!window.PublicKeyCredential || !navigator.credentials) throw new Error('unsupported');
      const {flow, publicKey} = await post('auth/' + op + '-begin', {});
      const register = op === 'register';
      const key = await navigator.credentials[register ? 'create' : 'get']({publicKey: options(publicKey, register)});
      await post('auth/' + op + '-finish', {flow, credential: credentialJSON(key)});
    }
    if (op === 'register') {
      $('setup').open = false;
      notice(labels.take_success);
    } else {
      await status();
      if (op === 'pair') $('setup').open = true;
    }
  } catch (err) {
    if (err.message === 'unauthorized') return gateError(err);
    const messages = {
      pairing_locked: labels.take_code_locked, pairing_invalid: labels.err_pairing_mismatch,
      pairing_unavailable: labels.err_pairing_unavailable, server_paused: labels.err_paused,
      too_many_passkeys: labels.take_limit, unsupported: labels.take_unsupported,
    };
    notice(messages[err.message] || labels.take_auth_failed, true);
  } finally {
    buttons.forEach(b => b.disabled = false);
  }
}

function setEditor(open) {
  $('editor').hidden = !open;
  fitEditor();
  $('keyboard').setAttribute('aria-expanded', String(open));
  if (open) $('draft').focus({preventScroll:true});
  else { $('draft').value = ''; composing = false; }
}

// Invalidate queued patches and decodes on a guard error or path change.
// The first frame on a new path must be a complete JPEG.
function resetFrames(v) {
  clearTimeout(v.transition);
  v.transition = null;
  if (v.render?.url) URL.revokeObjectURL(v.render.url);
  v.sentAt = null;
  $('latency').hidden = true;
  $('peer').hidden = true;
  v.render = {tail: Promise.resolve(), pending: 0};
  if (v.buffer) v.buffer.width = 0;
  v.buffer = null;
  v.dirty = false;
}

function hidePixels() {
  $('screen').hidden = true;
  $('screen').width = 0;
}

function clearScreen(v = live) {
  hidePixels();
  if (v) resetFrames(v);
  resetGestures();
}

function stop(v) {
  if (live !== v) return;
  live = null;
  v.controller.abort();
  closePeer(v);
  clearTimeout(v.timer);
  if ($('confirm').open) $('confirm').close();
  clearScreen(v);
  setEditor(false);
}

function disconnect(v, message) {
  if (live !== v) return;
  stop(v);
  gate('retry', message, true);
  // Losing this request is safe: the server freezes on heartbeat timeout.
  post('api/disconnect', {session: v.session}, true).catch(() => {});
}

async function claim() {
  const epoch = visibilityEpoch;
  gate('', labels.take_connecting);
  try {
    const {session, client, stun} = await post('api/claim', {request});
    live = {session, stun, seq: 0, controller: new AbortController(), sending: 0, frame: null, path: 0};
    resetFrames(live);
    if (document.hidden || epoch !== visibilityEpoch) return disconnect(live, labels.take_check);
    $('gate').hidden = true;
    $('viewer').hidden = false;
    $('warning').hidden = true;
    $('release').disabled = false;
    const action = client ? labels.take_return.replace('%s', () => client) : labels.take_end;
    $('releaseLabel').textContent = client ? labels.take_return_short : labels.take_end_short;
    $('release').setAttribute('aria-label', action);
    $('release').title = $('return').textContent = action;
    $('check').textContent = labels.take_confirm;
    $('status').textContent = labels.take_connecting;
    controls();
    stream(live);
  } catch (err) {
    gateError(err);
  }
}

async function release() {
  const v = live;
  if (!v || v.sending) return;
  v.ending = true;
  v.sending = 1;
  clearTimeout(v.timer);
  controls();
  clearScreen();
  setEditor(false);
  // Keep the stream open until the phone acknowledges the explicit return.
  if ($('confirm').open) $('confirm').close();
  gate('', labels.take_connecting);
  try {
    await post('api/release', {session: v.session});
    if (live !== v) return;
    stop(v);
    history.replaceState(null, '', '/take');
    gate('direct', labels.take_ended);
  } catch {
    if (live !== v) return;
    stop(v);
    gate('retry', labels.take_unknown, true);
    post('api/disconnect', {session: v.session}, true).catch(() => {});
  }
}

function warn(text) {
  $('warning').textContent = text;
  $('warning').hidden = !text;
}

function controls() {
  const ready = live && live.frame && !live.sending && !live.tapOnly;
  document.querySelectorAll('[data-action], #keyboard, #zoom, #send').forEach(b => b.disabled = !ready);
  $('release').disabled = !!live?.sending;
  $('return').disabled = !!live?.sending;
}

function failure(v, err, input, checkingLock = false) {
  if (live !== v) return;
  if (!input && err.message === 'stale_screenshot') {
    // A window switch discarded this capture. Keep only the last displayed
    // image briefly, with no usable geometry, patch base or pending decodes.
    v.frame = null;
    resetGestures();
    setEditor(false);
    if (v.transition) hidePixels();
    resetFrames(v);
    // A replacement JPEG may already be decoding when the timer fires.
    if (!$('screen').hidden) v.transition = setTimeout(hidePixels, 500);
    $('status').textContent = labels.take_switching;
    warn('');
    return;
  }
  switch (err.message) {
    case 'server_paused': case 'paused':
      return disconnect(v, labels.err_paused);
    case 'disconnected': case 'owner_control': case 'unauthorized':
      return disconnect(v, labels.take_check);
    case 'no_focused_field': case 'node_disabled': case 'not_editable': case 'set_text_failed':
    case 'busy': case 'blocked_notification': case 'blocked_app': case 'protected_ui': case 'screenshot_consent': case 'screen_off': case 'device_locked':
    case 'accessibility_disabled': case 'screenshot_failed': case 'stale_screenshot': case 'invalid_args':
      v.frame = null;
      clearScreen();
      setEditor(false);
      $('status').textContent = labels.take_connecting;
      warn(checkingLock ? '' : input ? labels.take_input_failed : ({
        blocked_app: labels.take_guarded,
        blocked_notification: labels.take_notification,
        protected_ui: labels.take_capture_consent,
        screenshot_consent: labels.take_capture_consent,
        screen_off: labels.take_screen_off,
        device_locked: labels.take_locked,
        accessibility_disabled: labels.take_accessibility,
      })[err.message] || labels.take_unavailable);
      return;
    default:
      return disconnect(v, input ? labels.take_unknown : labels.take_offline);
  }
}

// HTTP stays connected for the lifetime of the session. The data channel
// is an optional ordered path, authorized by the same viewer via HTTPS.
function closePeer(v) {
  const p = v.peer;
  if (!p) return;
  v.peer = null;
  $('peer').hidden = true;
  clearTimeout(p.timer);
  for (const finish of p.acks.values()) finish('unknown');
  p.channel?.close();
  p.pc.close();
}

function relay(v, p) {
  if (live !== v || v.ending || v.peer !== p) return;
  if (p.acks.size) return disconnect(v, labels.take_unknown);
  closePeer(v);
  if (v.path === 1) {
    v.path = 2;
    v.frame = null;
    clearScreen(v);
    controls();
    $('status').textContent = labels.take_connecting;
  }
  // A lost network may prevent the close notification reaching the phone.
  if (p.open) post('api/relay', {session:v.session}).catch(() => {
    if (!v.ending) disconnect(v, labels.take_check);
  });
}

function records(consume) {
  let pending = '';
  return chunk => {
    if (typeof chunk !== 'string') throw new Error('invalid_frame');
    pending += chunk;
    if (pending.length > 4 * 1024 * 1024) throw new Error('invalid_frame');
    let end;
    while ((end = pending.indexOf('\n')) >= 0) {
      const record = JSON.parse(pending.slice(0, end));
      pending = pending.slice(end + 1);
      consume(record);
    }
  };
}

// HTTPS reads and ordered RTC messages can both split or combine records.
// Each starts with two big-endian byte counts, followed by JSON and raw JPEG.
function binaryRecords(consume) {
  const decoder = new TextDecoder('utf-8', {fatal:true});
  const header = new Uint8Array(8);
  const lengths = new DataView(header.buffer);
  let target = header, used = 0, metadata;
  return chunk => {
    for (let offset = 0; offset < chunk.length;) {
      const n = Math.min(target.length - used, chunk.length - offset);
      target.set(chunk.subarray(offset, offset + n), used);
      used += n;
      offset += n;
      if (used < target.length) continue;
      used = 0;
      if (target === header) {
        metadata = lengths.getUint32(0);
        const jpeg = lengths.getUint32(4);
        if (!metadata || metadata > 16 * 1024 || jpeg > 4 * 1024 * 1024) throw new Error('invalid_frame');
        target = new Uint8Array(metadata + jpeg);
        continue;
      }
      const record = JSON.parse(decoder.decode(target.subarray(0, metadata)));
      const pixels = target.length > metadata;
      if (!record || typeof record !== 'object' || Array.isArray(record) ||
          'base64' in record || 'jpeg' in record ||
          pixels !== !('ack' in record || record.error || record.unchanged)) throw new Error('invalid_frame');
      if (pixels) record.jpeg = target.subarray(metadata);
      target = header;
      consume(record);
    }
  };
}

async function connectPeer(v) {
  if (!v.stun || !window.RTCPeerConnection) return;
  let p;
  try {
    const pc = new window.RTCPeerConnection({iceServers:[{urls:v.stun}]});
    p = v.peer = {pc, acks:new Map()};
    const channel = p.channel = pc.createDataChannel('take', {ordered:true});
    if (v.binary) channel.binaryType = 'arraybuffer';
    const active = () => live === v && !v.ending && v.peer === p;
    const fallback = () => relay(v, p);
    const expectFrame = () => {
      clearTimeout(p.timer);
      p.timer = setTimeout(fallback, 2200);
    };
    const parse = (v.binary ? binaryRecords : records)(record => {
      if (!active()) return;
      if ('ack' in record) {
        const finish = p.acks.get(record.ack);
        if (!finish) throw new Error('unknown');
        finish(record.error);
      } else {
        if (record.path !== 1) throw new Error('invalid_frame');
        expectFrame();
        receive(v, record);
      }
    });
    channel.onmessage = e => {
      if (!active()) return;
      try {
        if (v.binary && !(e.data instanceof ArrayBuffer)) throw new Error('invalid_frame');
        parse(v.binary ? new Uint8Array(e.data) : e.data);
      } catch { fallback(); }
    };
    channel.onopen = () => {
      if (!active()) return;
      p.open = true;
      expectFrame();
    };
    channel.onclose = channel.onerror = fallback;
    pc.onconnectionstatechange = () => {
      if (pc.connectionState === 'failed' || pc.connectionState === 'closed') fallback();
    };
    // Give the phone a public UDP mapping for networks where both
    // endpoints need to send connectivity checks. Never submit LAN IPs.
    const mapping = new Promise(resolve => {
      const timer = setTimeout(() => resolve(), 1200);
      pc.onicecandidate = ({candidate:c}) => {
        if (c && (c.type !== 'srflx' || c.protocol !== 'udp' || !c.address?.includes('.'))) return;
        clearTimeout(timer);
        resolve(c ? c.address + ':' + c.port : undefined);
      };
    });
    const offer = await pc.createOffer();
    if (!active()) return;
    await pc.setLocalDescription(offer);
    if (!active()) return;
    const endpoint = await mapping;
    if (!active()) return;
    // Use the original SDP, without gathered local addresses.
    const {sdp} = await post('api/rtc', {session:v.session, sdp:offer.sdp, endpoint});
    if (active()) await pc.setRemoteDescription({type:'answer', sdp});
  } catch {
    if (p && v.peer === p) closePeer(v);
  }
}

function peerInput(p, message) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => finish('unknown'), 12000);
    function finish(error) {
      clearTimeout(timer);
      p.acks.delete(message.seq);
      if (error) reject(new Error(error));
      else resolve();
    }
    p.acks.set(message.seq, finish);
    try { p.channel.send(JSON.stringify(message)); }
    catch { finish('unknown'); }
  });
}

function watchdog(v) {
  clearTimeout(v.timer);
  v.timer = setTimeout(() => disconnect(v, v.sending ? labels.take_unknown : labels.take_offline), 10000);
}

// Only a browser receiving current frames can renew the viewer. Acks
// bypass image decoding and never renew the watchdog on their own.
function receive(v, frame) {
  if (live !== v || v.ending) return;
  const path = frame.path ?? 0;
  if (path < v.path) return;
  if (path > v.path) {
    if (path === 2) {
      if (v.peer?.acks.size) return disconnect(v, labels.take_unknown);
      closePeer(v);
    }
    v.path = path;
    resetFrames(v);
  }
  watchdog(v);
  if (performance.now() - v.heartbeat >= 4000 && !v.beating) {
    v.heartbeat = performance.now();
    v.beating = true;
    post('api/heartbeat', {session:v.session}).catch(() => {
      if (!v.ending) disconnect(v, labels.take_check);
    }).finally(() => { v.beating = false; });
  }
  if (frame.error) {
    const transient = frame.error === 'screenshot_failed';
    const code = transient && frame.switching ? 'stale_screenshot' : frame.error;
    failure(v, new Error(code), false, transient && frame.checking_lock);
    controls();
    return;
  }
  const render = v.render;
  if (++render.pending > 8) throw new Error('invalid_frame');
  render.tail = render.tail.then(async () => {
    if (render !== v.render || live !== v || v.ending) return;
    await showFrame(v, frame, render);
    if (render !== v.render || live !== v || v.ending) return;
    render.pending--;
    if (path === 1) {
      v.peer.ready = true;
    } else if (!path && !v.attempted) {
      v.attempted = true;
      connectPeer(v);
    }
  }).catch(() => {
    if (render === v.render && !v.ending) disconnect(v, v.sending ? labels.take_unknown : labels.take_check);
  });
}

async function stream(v) {
  const {signal} = v.controller;
  v.heartbeat = performance.now();
  try {
    watchdog(v);
    const res = await fetch('/take/api/stream', {
      method: 'POST', mode: 'same-origin', credentials: 'same-origin', cache: 'no-store',
      headers: {'Content-Type': 'application/json'}, body: JSON.stringify({session:v.session, binary:true}),
      signal, redirect: 'error',
    });
    if (!res.ok) throw new Error((await res.json()).error);
    const reader = res.body.getReader();
    v.binary = res.headers.get('Content-Type')?.split(';', 1)[0].trim().toLowerCase() === 'application/octet-stream';
    const decoder = v.binary ? null : new TextDecoder();
    const parse = (v.binary ? binaryRecords : records)(frame => {
      if (frame.path && frame.path !== 2) throw new Error('invalid_frame');
      receive(v, frame);
    });
    while (live === v && !v.ending) {
      const {done, value} = await reader.read();
      if (live !== v || v.ending) return;
      if (done) throw new Error('disconnected');
      parse(v.binary ? value : decoder.decode(value, {stream:true}));
    }
  } catch (err) {
    if (live === v && !v.ending) disconnect(v, v.sending ? labels.take_unknown : labels.take_check);
  }
}

async function showFrame(v, frame, render) {
  // A pre-input patch may still be crossing the network. Maintain its
  // base offscreen, but only present pixels that include the latest input.
  if (!Number.isSafeInteger(frame.seq) || frame.seq > v.seq || !frame.screenshot_id) throw new Error('invalid_frame');
  const {image_width: w, image_height: h, patch_height: rows = 0, patch_y: y = 0,
    patch_width: cols = w, patch_x: x = 0} = frame;
  if (![w, h, x, y, rows, cols].every(Number.isSafeInteger) || w <= 0 || h <= 0 ||
      x < 0 || y < 0 || rows < 0 || cols <= 0 || x + cols > w || y + rows > h ||
      (!rows && (y || 'patch_width' in frame || 'patch_x' in frame)) ||
      (rows && frame.unchanged)) throw new Error('invalid_frame');
  if ((rows || frame.unchanged) && (!v.buffer || v.buffer.width !== w || v.buffer.height !== h)) {
    throw new Error('invalid_frame');
  }
  if (!frame.unchanged) {
    const image = new Image();
    try {
      if (v.binary) render.url = URL.createObjectURL(new Blob([frame.jpeg], {type:'image/jpeg'}));
      image.src = render.url || 'data:image/jpeg;base64,' + frame.base64;
      await image.decode();
    } finally {
      if (render.url && render === v.render) URL.revokeObjectURL(render.url);
      render.url = null;
    }
    if (live !== v || v.ending || render !== v.render) return;
    if (image.naturalWidth !== cols || image.naturalHeight !== (rows || h)) {
      throw new Error('invalid_frame');
    }
    if (!v.buffer) v.buffer = document.createElement('canvas');
    if (v.buffer.width !== w || v.buffer.height !== h) {
      v.buffer.width = w;
      v.buffer.height = h;
    }
    v.buffer.getContext('2d').drawImage(image, x, y);
    v.dirty = true;
  }
  if (frame.seq < v.seq) return;
  clearTimeout(v.transition);
  v.transition = null;
  if (v.dirty) {
    const screen = $('screen');
    if (screen.width !== w || screen.height !== h) {
      resetGestures();
      screen.width = v.width = w;
      screen.height = v.height = h;
      // Size the canvas itself. Letterboxing inside a stretched canvas
      // would shift the coordinates returned by getBoundingClientRect().
      screen.style.width = 'min(100%, ' + (100 * w / h) + 'cqh)';
      layoutViewer();
    }
    screen.getContext('2d').drawImage(v.buffer, 0, 0);
    screen.hidden = false;
    v.dirty = false;
  }
  // This measures the newest input through decoding its first corresponding
  // frame, including an unchanged result. It is neither a ping nor a promise
  // that the target app has finished an animation.
  const route = frame.path === 1 ? 'P2P' : frame.route === 'direct' ? labels.take_ts_direct :
    frame.route === 'relay' ? labels.take_ts_relay : '';
  if ($('peer').textContent !== route) {
    $('peer').textContent = route;
    $('latency').hidden = true;
  }
  $('peer').hidden = !route;
  if (v.sentAt != null) {
    $('latency').textContent = Math.round(performance.now() - v.sentAt) + ' ms';
    $('latency').hidden = false;
    v.sentAt = null;
  }
  v.frame = frame.screenshot_id;
  v.displayed = frame.seq;
  v.tapOnly = false;
  $('status').textContent = labels.take_live;
  warn('');
  controls();
}

async function input(action, screenshot_id = live?.frame) {
  const v = live;
  if (!v || !v.frame || !screenshot_id || v.ending || document.hidden) return;
  const tap = action.action === 'tap';
  if (v.tapOnly && !tap) return;
  if (v.sending && (!tap || !v.tapping || v.sending >= 4)) {
    warn(labels.take_input_failed);
    return;
  }
  // The phone, rather than a network round trip, orders adjacent taps.
  // Each dependent tap names the exact successful tap it must follow.
  const after = v.sending ? v.seq : undefined;
  const seq = ++v.seq;
  v.sentAt = performance.now();
  v.sending++;
  v.tapping = v.tapOnly = tap;
  if (!tap) v.frame = null;
  $('status').textContent = labels.take_sending;
  controls();
  try {
    const message = {seq, after, screenshot_id, ...action};
    if (v.peer?.ready) await peerInput(v.peer, message);
    else await post('api/input', {session:v.session, ...message});
  } catch (err) {
    if (live !== v) return;
    if (seq === v.seq) v.sentAt = null;
    if (err.message === 'busy' || err.message === 'stale_input') disconnect(v, labels.take_check);
    else if (['stale_screenshot', 'no_focused_field', 'node_disabled', 'not_editable',
              'set_text_failed', 'invalid_args'].includes(err.message)) {
      // A newer frame can arrive before this rejection. Keep the patch
      // base even when the next frame has not finished decoding yet.
      if (v.displayed < seq) v.frame = null;
      warn(labels.take_input_failed);
    } else failure(v, err, true);
  } finally {
    v.sending--;
    if (live === v) controls();
  }
}

// Gesture coordinates refer to the actual JPEG bounds after fit and zoom.
// A second pointer cancels the phone gesture and pans/zooms locally instead.
const pointers = new Map();
let gesture;
let zoom = 1, dx = 0, dy = 0;

function clamp(n, lo, hi) { return Math.max(lo, Math.min(n, hi)); }

function transform(scale, x, y) {
  zoom = clamp(scale, 1, 4);
  const image = $('screen'), stage = $('stage');
  const maxX = Math.max(0, (image.offsetWidth * zoom - stage.clientWidth) / 2);
  const maxY = Math.max(0, (image.offsetHeight * zoom - stage.clientHeight) / 2);
  dx = clamp(x, -maxX, maxX);
  dy = clamp(y, -maxY, maxY);
  image.style.transform = 'translate(' + dx + 'px,' + dy + 'px) scale(' + zoom + ')';
  $('zoom').textContent = +zoom.toFixed(1) + '×';
}

function resetGestures() {
  pointers.clear();
  gesture = null;
  transform(1, 0, 0);
}

function pinch() {
  const [a, b] = pointers.values();
  return {x: (a.clientX + b.clientX)/2, y: (a.clientY + b.clientY)/2,
    span: Math.max(1, Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY))};
}

function point(rect, e) {
  return {
    x: clamp(Math.floor((e.clientX - rect.left) * live.width / rect.width), 0, live.width - 1),
    y: clamp(Math.floor((e.clientY - rect.top) * live.height / rect.height), 0, live.height - 1),
  };
}

const stage = $('stage');
stage.oncontextmenu = e => e.preventDefault();
stage.onpointerdown = e => {
  if (!live?.frame || live.ending || (live.sending && !live.tapping) || e.button !== 0) return;
  stage.setPointerCapture(e.pointerId);
  pointers.set(e.pointerId, e);
  if (pointers.size >= 2) {
    gesture = {pinch: pinch(), dx, dy, zoom};
    return;
  }
  if (e.shiftKey && zoom > 1) {
    gesture = {pan: e, dx, dy};
    return;
  }
  const rect = $('screen').getBoundingClientRect();
  if (e.clientX < rect.left || e.clientX >= rect.right || e.clientY < rect.top || e.clientY >= rect.bottom) return;
  gesture = {rect, event: e, frame: live.frame, start: point(rect, e)};
};
stage.onpointermove = e => {
  if (!pointers.has(e.pointerId)) return;
  pointers.set(e.pointerId, e);
  if (gesture?.pan) {
    transform(zoom, gesture.dx + e.clientX - gesture.pan.clientX, gesture.dy + e.clientY - gesture.pan.clientY);
  } else if (pointers.size === 2 && gesture?.pinch) {
    const pos = pinch(), old = gesture.pinch;
    transform(gesture.zoom * pos.span / old.span, gesture.dx + pos.x - old.x, gesture.dy + pos.y - old.y);
  }
};
stage.onpointercancel = stage.onlostpointercapture = e => {
  if (pointers.delete(e.pointerId)) gesture = null;
};
stage.onpointerup = e => {
  if (!pointers.delete(e.pointerId)) return;
  const g = gesture;
  gesture = null;
  if (!g?.event || pointers.size || !live?.frame) return;
  const ms = e.timeStamp - g.event.timeStamp;
  if (Math.hypot(e.clientX - g.event.clientX, e.clientY - g.event.clientY) < 7) {
    const dot = $('touch');
    const area = stage.getBoundingClientRect();
    dot.style.left = (e.clientX - area.left) + 'px';
    dot.style.top = (e.clientY - area.top) + 'px';
    dot.animate?.([{opacity:1,transform:'scale(.5)'},{opacity:0,transform:'scale(1.5)'}], 240);
    input({action: ms >= 500 ? 'long_press' : 'tap', ...g.start}, g.frame);
  } else {
    const end = point(g.rect, e);
    input({action: 'swipe', ...g.start, x2: end.x, y2: end.y, duration_ms: clamp(Math.round(ms), 100, 1200)}, g.frame);
  }
};

$('signin').onclick = () => authenticate('login');
$('register').onclick = () => authenticate('register');
$('pair').onsubmit = e => { e.preventDefault(); authenticate('pair'); };
$('retry').onclick = status;
$('claim').onclick = claim;
$('release').onclick = () => $('confirm').showModal();
$('return').onclick = release;
$('cancel').onclick = () => $('confirm').close();
$('zoom').onclick = () => transform(zoom >= 3 ? 1 : Math.floor(zoom) + 1, 0, 0);
$('keyboard').onclick = () => setEditor($('editor').hidden);
// Compose locally. Return inserts a newline and never submits a partial IME draft.
let composing = false;
$('draft').oncompositionstart = () => { composing = true; };
$('draft').oncompositionend = () => { composing = false; };
$('send').onclick = () => {
  const text = $('draft').value;
  if (!live?.frame || composing) return;
  setEditor(false);
  input({action: 'text', text});
};
// On iOS a quick second touch can land on the row while the first
// navigation input is in flight. Cancel Safari's smart zoom on that
// inactive space without synthesizing clicks or replaying navigation.
$('nav').ontouchstart = e => {
  if (e.target === $('nav') && e.touches.length === 1) e.preventDefault();
};
$('nav').ondblclick = e => e.preventDefault();
document.querySelectorAll('[data-action]').forEach(button => {
  button.onclick = () => input({action: button.dataset.action});
});
function freeze() {
  visibilityEpoch++;
  $('code').value = '';
  if (live) disconnect(live, live.sending ? labels.take_unknown : labels.take_check);
}
window.addEventListener('pagehide', freeze);
window.addEventListener('offline', freeze);
window.addEventListener('resize', resetGestures);
// Abort a gesture if opening the editor or moving Safari's bars changed
// its coordinate space. Never send a swipe against an earlier layout.
function layoutViewer() {
  if (!live?.width) return;
  const {clientWidth:w, clientHeight:h} = $('area');
  const ratio = live.width / live.height;
  const rail = h <= 440 ? 124 : clamp(w - .45 * h, 56, 76);
  const side = Math.min((w - rail) / ratio, h);
  const bottom = Math.min(w / ratio, h - 60);
  const layout = h < 270 || bottom > side ? 'bottom' : ratio > .6 ? 'wide' : 'side';
  $('workspace').setAttribute('data-layout', layout);
}
if (window.ResizeObserver) {
  new ResizeObserver(resetGestures).observe(stage);
  new ResizeObserver(layoutViewer).observe($('area'));
}
// Safari can pan the visual viewport as well as shrink it for the keyboard.
// Its resting scale may be slightly above 1. Leave actual page zoom alone.
function fitEditor() {
  const viewport = window.visualViewport;
  const fit = viewport && live && !$('editor').hidden && Math.abs(viewport.scale - 1) < .02;
  const style = $('viewer').style;
  style.height = fit ? viewport.height + 'px' : '';
  style.top = fit ? viewport.offsetTop + 'px' : '';
}
function viewportChanged() {
  if (live && !$('editor').hidden) window.requestAnimationFrame(fitEditor);
}
window.visualViewport?.addEventListener('resize', viewportChanged);
window.visualViewport?.addEventListener('scroll', viewportChanged);
document.addEventListener('visibilitychange', () => { if (document.hidden) freeze(); });
document.querySelectorAll('.host').forEach(el => el.textContent = location.host);
if (setupOnly) $('heading').textContent = $('setupTitle').textContent;
status();
