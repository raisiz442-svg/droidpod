// node --test take_view.test.mjs
// Run the embedded module with deterministic network and clock stand-ins.
// No credentials, phone, network access or third-party browser package needed.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {runInNewContext} from 'node:vm';

const read = path => readFileSync(new URL(path, import.meta.url), 'utf8');
const source = read('assets/take.js');
const strings = read('i18n/en.json');
const flush = () => new Promise(resolve => setImmediate(resolve));
const frame = {image_width: 900, image_height: 1800, base64: 'mock', screenshot_id: 'seen'};
const event = (clientX, clientY, timeStamp = 0, pointerId = 1) => ({clientX, clientY, timeStamp, pointerId, button: 0});

function binaryRecord({base64, ...record}, jpeg = base64 ? Buffer.from(base64) : Buffer.alloc(0)) {
  const json = Buffer.from(JSON.stringify(record));
  const header = Buffer.alloc(8);
  header.writeUInt32BE(json.length, 0);
  header.writeUInt32BE(jpeg.length, 4);
  return Buffer.concat([header, json, jpeg]);
}

async function viewer(hash = '#invitation', replies = {}, rtc) {
  const calls = [], el = {}, events = {}, timers = new Map();
  const blobs = [], revoked = [], draws = [];
  for (const [, id] of read('assets/take.html').matchAll(/id="(\w+)"/g)) {
    el[id] = {
      style: {}, classList: {toggle() {}, add() {}}, setAttribute(key, value) { this[key] = value; }, focus() {},
      removeAttribute(k) { delete this[k]; }, setPointerCapture() {},
      getBoundingClientRect: () => ({left: 50, top: 0, right: 350, bottom: 600, width: 300, height: 600}),
      clientWidth: 400, clientHeight: 600, offsetWidth: 300, offsetHeight: 600,
      showModal() { this.open = true; }, close() { this.open = false; },
    };
  }
  const addEventListener = (name, fn) => { events[name] = fn; };
  const canvas = () => ({
    set width(w) { this.w = w; delete this.src; }, get width() { return this.w; },
    getContext() { return {drawImage: (image, x, y) => { this.src = image.src; draws.push([x,y]); }}; },
  });
  Object.defineProperties(el.screen, Object.getOwnPropertyDescriptors(canvas()));
  const document = {createElement: canvas, body: {dataset: {labels: strings}}, getElementById: id => el[id], querySelectorAll: () => [], addEventListener};
  const publicKey = {};
  const navigator = {credentials: {}};
  const api = {
    status: {state: 'pending', client: 'Pickle'}, claim: {session: 'first', client: 'Pickle'}, frame, ...replies,
  };
  let controller;
  function push(record) {
    const bytes = api.binary ? binaryRecord(record) : new TextEncoder().encode(JSON.stringify(record) + '\n');
    controller.enqueue(bytes.slice(0, 5));
    controller.enqueue(bytes.slice(5));
  }
  const fetch = async (path, opts) => {
    const op = path.split('/').pop();
    calls.push({op, ...JSON.parse(opts.body)});
    if (op === 'stream') {
      const body = new ReadableStream({start(c) { controller = c; }});
      opts.signal.addEventListener('abort', () => controller.close());
      push({...frame, seq:0});
      const headers = new Headers({'Content-Type':api.binary ? 'application/octet-stream' : 'application/x-ndjson'});
      return {ok:true, body, headers};
    }
    const data = await (api[op] || {ok: true});
    return {ok: !data.error, json: () => data};
  };
  runInNewContext(source, {
    window: {addEventListener, PublicKeyCredential: publicKey, RTCPeerConnection:rtc?.Connection,
      visualViewport:replies.viewport, requestAnimationFrame:fn => fn()}, navigator, PublicKeyCredential: publicKey,
    document, fetch, history: {replaceState() {}}, location: {hash, host: 'phone.invalid'},
    Blob, ArrayBuffer, URL: {
      createObjectURL(blob) { return 'blob:' + blobs.push(blob); },
      revokeObjectURL(url) { revoked.push(url); },
    },
    Image: class { naturalWidth = 900; naturalHeight = 1800;
      async decode() {
        if (this.src.startsWith('blob:')) {
          if (api.decodeError) throw new Error('bad_jpeg');
          if (api.decodeSize) [this.naturalWidth, this.naturalHeight] = api.decodeSize;
          if (api.decoding) await api.decoding;
        }
        if (this.src.endsWith('strip')) this.naturalHeight = 64;
        if (this.src.endsWith('slow')) await rtc.decoding;
      } },
    performance:rtc || performance, atob, btoa, AbortController, TextDecoder,
    setTimeout(fn, delay) { if (delay < 10000) timers.set(fn, delay); return fn; },
    clearTimeout(fn) { timers.delete(fn); },
  });
  await flush();
  const tick = async (ms = Infinity) => {
    for (const [fn, delay] of [...timers]) {
      if (delay <= ms) { timers.delete(fn); fn(); }
    }
    await flush();
  };
  const claim = async () => { await el.claim.onclick(); await flush(); };
  const tap = () => { el.stage.onpointerdown(event(100, 300)); el.stage.onpointerup(event(100, 300)); };
  return {events, el, calls, api, tick, claim, tap, document, navigator, push, close: () => controller.close(),
    blobs, revoked, draws, bytes: chunk => controller.enqueue(chunk)};
}

test('only status before explicit owner claim, no automatic claim on reconnect', async () => {
  const {events, el, calls, api, claim, document} = await viewer();
  assert.deepEqual(calls, [{op: 'status', request: 'invitation'}]);
  await claim();
  assert.equal(el.releaseLabel.textContent, 'Return');
  assert.equal(el.release['aria-label'], 'Return control to Pickle');
  assert.equal(el.return.textContent, 'Return control to Pickle');
  assert.equal(el.screen.hidden, false);
  el.draft.value = 'sensitive';
  document.hidden = true;
  events.visibilitychange();
  document.hidden = false;
  events.visibilitychange();
  assert.equal(el.screen.src, undefined);
  assert.equal(el.draft.value, '');
  api.status = {state: 'disconnected'};
  await el.retry.onclick();
  assert.equal(el.claim.textContent, 'Reconnect');
  assert.deepEqual(calls.map(c => c.op), ['status', 'claim', 'stream', 'disconnect', 'status']);
});

test('registration works with older binary WebAuthn methods and never claims a screen', async () => {
  const {el, calls, api, navigator} = await viewer('#setup');
  assert.equal(el.setup.open, true);
  assert.equal(el.start.hidden, true);
  assert.equal(calls[0].request, '');
  api['register-begin'] = {flow: 'f', publicKey: {user: {id: 'AQ'}, challenge: '-_8'}};
  navigator.credentials.create = async ({publicKey}) => {
    assert.deepEqual([...publicKey.challenge], [251, 255]);
    assert.deepEqual([...publicKey.user.id], [1]);
    return {id: 'AQ', type: 'public-key', rawId: publicKey.user.id, response: {attestationObject: publicKey.challenge}, getClientExtensionResults: () => ({})};
  };
  await el.register.onclick();
  assert.deepEqual(calls.map(c => c.op), ['status', 'register-begin', 'register-finish']);
  assert.equal(calls.at(-1).credential.response.attestationObject, '-_8');
});

test('a tap goes out while frames are streaming, stale pixels never replace the result', async () => {
  const {api, calls, claim, tap, push, el} = await viewer();
  await claim();
  let complete;
  api.input = new Promise(r => { complete = r; });
  tap();
  assert.deepEqual(calls.at(-1), {
    op: 'input', session: 'first', seq: 1, screenshot_id: 'seen', action: 'tap', x: 150, y: 900,
  });
  push({...frame, seq:0, base64:'before'});
  await flush();
  assert.ok(!el.screen.src.endsWith('before'));
  push({...frame, seq:1, base64:'after'});
  await flush();
  assert.ok(el.screen.src.endsWith('after'));
  complete({ok:true});
  await flush();
  assert.ok(el.screen.src.endsWith('after'));
});

test('burst taps keep their geometry and use distinct sequence numbers before new pixels', async () => {
  const {calls, claim, tap} = await viewer();
  await claim();
  tap(); tap(); tap();
  assert.deepEqual(calls.filter(c => c.op === 'input').map(c => c.after), [undefined,1,2]);
  await flush();
  assert.deepEqual(calls.filter(c => c.op === 'input').map(c => [c.seq,c.screenshot_id]),
    [[1,'seen'],[2,'seen'],[3,'seen']]);
});

for (const cause of ['offline', 'device_locked', 'unknown']) {
  test('never retry in-flight commands after ' + cause, async () => {
    const {events, el, api, calls, push, claim, tap} = await viewer();
    await claim();
    let complete;
    api.input = new Promise(r => { complete = r; });
    tap(); tap();
    if (cause === 'offline') events.offline();
    if (cause === 'device_locked') push({error:cause});
    await flush();
    complete(cause === 'unknown' ? {error:cause} : {ok:true});
    await flush();
    assert.equal(el.screen.src, undefined);
    assert.equal(calls.filter(c => c.op === 'input').length, 2);
    if (cause === 'device_locked') assert.equal(el.release.disabled, false);
  });
}

test('direct release never waits for the next frame and ignores late pixels', async () => {
  const {el, api, calls, push, claim} = await viewer('', {claim: {session: 'direct'}});
  await claim();
  assert.equal(el.releaseLabel.textContent, 'End');
  assert.equal(el.release['aria-label'], 'End control');
  assert.equal(el.return.textContent, 'End control');
  let complete;
  api.release = new Promise(r => { complete = r; });
  el.release.onclick();
  const returned = el.return.onclick();
  assert.deepEqual(calls.at(-1), {op: 'release', session: 'direct'});
  push({...frame,seq:0});
  await flush();
  complete({ok:true});
  await returned;
  assert.equal(el.screen.src, undefined);
});

test('the editor follows keyboard resize and pan, then returns to normal viewport sizing', async () => {
  const events = {};
  const viewport = {height:775, offsetTop:0, scale:1.003, addEventListener(k, fn) { events[k] = fn; }};
  const {el, claim, calls} = await viewer('', {viewport});
  await claim();
  el.editor.hidden = true;
  el.keyboard.onclick();
  viewport.height = 492;
  events.resize();
  viewport.offsetTop = 283;
  events.scroll();
  assert.equal(el.viewer.style.height, '492px');
  assert.equal(el.viewer.style.top, '283px');
  viewport.scale = 1.5;
  events.resize();
  assert.equal(el.viewer.style.height, '');
  viewport.scale = 1;
  events.resize();
  el.keyboard.onclick();
  events.scroll();
  assert.equal(el.viewer.style.height, '');
  assert.equal(el.viewer.style.top, '');
  assert.equal(calls.some(c => c.op === 'input'), false);
});

test('Korean IME sends only on explicit commit, unknown outcome never retries', async () => {
  const {el, api, calls, tick, claim} = await viewer();
  await claim();
  api.input = {error: 'unknown'};
  el.draft.oncompositionstart();
  el.draft.value = '한ㄱ';
  el.send.onclick();
  el.draft.oncompositionend();
  el.draft.value = '한글';
  el.send.onclick();
  await flush();
  await tick();
  assert.deepEqual(calls.filter(c => c.op === 'input').map(c => c.text), ['한글']);
  assert.equal(calls.at(-1).op, 'disconnect');
  assert.equal(el.draft.value, '');
});

test('pinch zoom is local, long press and swipe reach the phone', async () => {
  const {el, calls, push, claim} = await viewer();
  await claim();
  const stage = el.stage;
  stage.onpointerdown(event(100, 100));
  stage.onpointerdown(event(160, 100, 0, 2));
  stage.onpointermove(event(220, 100, 0, 2));
  stage.onpointerup(event(220, 100, 0, 2));
  stage.onpointerup(event(100, 100));
  assert.equal(el.zoom.textContent, '2×');
  stage.onpointerdown(event(150, 400));
  stage.onpointerup(event(150, 400, 650));
  await flush();
  push({...frame,seq:1});
  await flush();
  stage.onpointerdown(event(150, 400));
  stage.onpointerup(event(140, 200, 300));
  await flush();
  assert.deepEqual(calls.filter(c => c.op === 'input').map(c => c.action), ['long_press', 'swipe']);
});

test('an interrupted claim cannot show a frame after the tab becomes visible again', async () => {
  const {api, el, calls, document, events} = await viewer();
  let complete;
  api.claim = new Promise(r => { complete = r; });
  const pending = el.claim.onclick();
  document.hidden = true;
  events.visibilitychange();
  document.hidden = false;
  events.visibilitychange();
  complete({session: 'interrupted'});
  await pending;
  assert.deepEqual(calls.map(c => c.op), ['status', 'claim', 'disconnect']);
});

test('passkey sign-in requires an explicit action and then a separate confirmation', async () => {
  const {el, calls, api, navigator} = await viewer('#id', {status: {error: 'unauthorized'}});
  assert.equal(el.login.hidden, false);
  assert.deepEqual(calls.map(c => c.op), ['status']);
  api['login-begin'] = {flow: 'f', publicKey: {challenge: 'AQ'}};
  navigator.credentials.get = async () => ({toJSON: () => ({type: 'public-key', id: 'mock'})});
  api.status = {state: 'pending', client: 'Pickle'};
  await el.signin.onclick();
  assert.equal(el.ready.hidden, false);
  assert.equal(el.client.textContent, 'Pickle');
  assert.deepEqual(calls.map(c => c.op), ['status', 'login-begin', 'login-finish', 'status']);
  assert.deepEqual(calls[2].credential, {type: 'public-key', id: 'mock'});
});

test('unchanged pixels refresh the reference without replacing the visible image', async () => {
  const {el, push, calls, claim, tap} = await viewer();
  await claim();
  const before = el.screen.src;
  push({...frame, seq:0, screenshot_id:'fresh', unchanged:true, base64:undefined});
  await flush();
  assert.equal(el.screen.src, before);
  tap();
  await flush();
  assert.equal(calls.at(-1).screenshot_id, 'fresh');
});

test('apply split JPEG patches offscreen until the latest input sequence is visible', async () => {
  const {claim, el, tap, push} = await viewer();
  await claim();
  tap();
  push({...frame, seq:0, patch_y:64, patch_height:64, base64:'strip'});
  await flush();
  assert.ok(el.screen.src.endsWith('mock'));
  push({...frame, seq:1, unchanged:true, base64:undefined});
  await flush();
  assert.ok(el.screen.src.endsWith('strip'));
  push({error:'protected_ui'});
  await flush();
  assert.equal(el.screen.width, 0);
  push({...frame, seq:1, patch_y:64, patch_height:64, base64:'strip'});
  await flush();
  assert.equal(el.screen.hidden, true);
  assert.equal(el.retry.hidden, false);
});


async function peerViewer(replies = {}, candidates = []) {
  const sent = [];
  const channel = {
    send(text) { sent.push(JSON.parse(text)); },
    close() { this.closed = true; this.onclose?.(); },
  };
  const rtc = {
    time:0, now() { return this.time; },
    Connection:class {
      constructor(config) { rtc.config = config; }
      createDataChannel(label, opts) { rtc.label = label; rtc.opts = opts; return channel; }
      async createOffer() { return {type:'offer', sdp:'original'}; }
      async setLocalDescription() {
        this.localDescription = {sdp:'gathered'};
        for (const candidate of [...candidates, null]) this.onicecandidate({candidate});
      }
      async setRemoteDescription(answer) { rtc.answer = answer; }
      close() { rtc.closed = true; }
    },
  };
  const ctx = await viewer('', {claim:{session:'first', stun:'stun:test.invalid'}, rtc:{sdp:'answer'}, ...replies}, rtc);
  await ctx.claim();
  const send = (...records) => {
    if (replies.binary) {
      const data = Uint8Array.from(Buffer.concat(records.map(record => binaryRecord(record))));
      channel.onmessage({data:data.slice(0, 7).buffer});
      channel.onmessage({data:data.slice(7).buffer});
      return;
    }
    const data = records.map(record => JSON.stringify(record) + '\n').join('');
    channel.onmessage({data:data.slice(0, 7)});
    channel.onmessage({data:data.slice(7)});
  };
  const full = {...frame, seq:0, path:1, screenshot_id:'peer-frame', base64:'direct'};
  const open = async () => {
    channel.onopen();
    send(full);
    await flush();
  };
  return {...ctx, rtc, sent, channel, full, send, open};
}

test('switch input only after a direct frame, acknowledge bursts and keep HTTP heartbeat', async () => {
  const {rtc, channel, calls, tap, el, sent, full, send, push} = await peerViewer();
  assert.equal(rtc.config.iceServers[0].urls, 'stun:test.invalid');
  assert.equal(rtc.label, 'take');
  assert.equal(rtc.opts.ordered, true);
  assert.deepEqual(calls.at(-1), {op:'rtc', session:'first', sdp:'original'});
  assert.equal(rtc.answer.type, 'answer');
  assert.equal(rtc.answer.sdp, 'answer');
  channel.onopen();
  tap();
  assert.equal(calls.at(-1).op, 'input');
  await flush();
  rtc.time = 4000;
  send({...full, seq:1});
  await flush();
  assert.equal(el.peer.hidden, false);
  assert.ok(el.screen.src.endsWith('direct'));
  assert.deepEqual(calls.at(-1), {op:'heartbeat', session:'first'});
  tap(); tap();
  assert.deepEqual(sent, [
    {seq:2, screenshot_id:'peer-frame', action:'tap', x:150, y:900},
    {seq:3, after:2, screenshot_id:'peer-frame', action:'tap', x:150, y:900},
  ]);
  assert.equal(el.release.disabled, true);
  send({ack:2}, {...full, seq:3, base64:'applied'}, {ack:3});
  push({...frame, seq:3, base64:'late'});
  await flush();
  assert.equal(el.release.disabled, false);
  assert.ok(el.screen.src.endsWith('applied'));
  await el.return.onclick();
  assert.equal(rtc.closed, true);
  assert.equal(channel.closed, true);
  assert.equal(calls.at(-1).op, 'release');
});

test('guard errors reset pending JPEG decodes immediately and block new input', async () => {
  const {open, rtc, el, full, send, tap, sent, push} = await peerViewer();
  await open();
  let finish;
  rtc.decoding = new Promise(resolve => { finish = resolve; });
  send({...full, base64:'slow'}, {...full, base64:'strip', patch_height:64});
  await flush();
  send({path:1, error:'protected_ui'});
  assert.equal(el.screen.hidden, true);
  finish();
  push({...frame, seq:0});
  await flush();
  tap();
  assert.equal(sent.length, 0);
  assert.equal(el.screen.src, undefined);
  send(full);
  await flush();
  assert.ok(el.screen.src.endsWith('direct'));
});

test('stall falls back without replaying an acknowledged tap or accepting stale paths', async () => {
  const {tick, open, el, tap, send, calls, push, full, sent} = await peerViewer();
  await open();
  tap();
  send({ack:1});
  await flush();
  await tick();
  assert.deepEqual(calls.at(-1), {op:'relay', session:'first'});
  assert.equal(el.peer.hidden, true);
  push({...frame, path:2, seq:1, base64:'fallback'});
  push({...frame, seq:1, base64:'late-http'});
  send({...full, seq:1, base64:'late-direct'});
  await flush();
  assert.ok(el.screen.src.endsWith('fallback'));
  tap();
  assert.equal(sent.length, 1);
  assert.equal(calls.at(-1).op, 'input');
  assert.equal(calls.at(-1).seq, 2);
});

for (const reason of ['close', 'stall', 'error', 'relay']) {
  test('never replay an unconfirmed direct input on ' + reason, async () => {
    const {tick, open, el, tap, send, calls, push, channel, sent} = await peerViewer();
    await open();
    tap();
    if (reason === 'close') channel.close();
    if (reason === 'stall') await tick();
    if (reason === 'error') send({ack:1, error:'unknown'});
    if (reason === 'relay') push({...frame, path:2, seq:1});
    await flush();
    assert.equal(el.screen.hidden, true);
    assert.equal(el.peer.hidden, true);
    assert.equal(sent.length, 1);
    assert.equal(calls.at(-1).op, 'disconnect');
    assert.equal(calls.filter(c => c.op === 'input' || c.op === 'relay').length, 0);
  });
}

test('unavailable direct transport leaves HTTP frames and input usable', async () => {
  const {rtc, push, el, tap, calls} = await peerViewer({rtc:{error:'unavailable'}});
  assert.equal(rtc.closed, true);
  push({...frame, seq:0, base64:'http'});
  await flush();
  assert.ok(el.screen.src.endsWith('http'));
  tap();
  assert.equal(calls.at(-1).op, 'input');
  assert.equal(calls.filter(c => c.op === 'rtc').length, 1);
});

test('a delayed HTTP decode cannot replace the new direct canvas or its patch base', async () => {
  const {rtc, push, open, send, full, el} = await peerViewer();
  let finish;
  rtc.decoding = new Promise(resolve => { finish = resolve; });
  push({...frame, seq:0, base64:'slow'});
  await flush();
  await open();
  assert.ok(el.screen.src.endsWith('direct'));
  finish();
  await flush();
  send({...full, unchanged:true, base64:undefined});
  await flush();
  assert.ok(el.screen.src.endsWith('direct'));
});

test('a late answer cannot activate a viewer after Safari has gone into the background', async () => {
  let answer;
  const rtc = new Promise(resolve => { answer = resolve; });
  const {events, document, el, rtc:peer, channel, calls} = await peerViewer({rtc});
  document.hidden = true;
  events.visibilitychange();
  answer({sdp:'late'});
  await flush();
  assert.equal(peer.closed, true);
  assert.equal(channel.closed, true);
  assert.equal(peer.answer, undefined);
  assert.equal(el.screen.hidden, true);
  assert.equal(calls.at(-1).op, 'disconnect');
});


test('only a public IPv4 UDP mapping accompanies the original offer', async () => {
  const {calls} = await peerViewer({}, [
    {type:'host', protocol:'udp', address:'192.168.0.5', port:5000},
    {type:'srflx', protocol:'tcp', address:'203.0.113.1', port:5001},
    {type:'srflx', protocol:'udp', address:'2001:db8::1', port:5002},
    {type:'srflx', protocol:'udp', address:'203.0.113.1', port:5003},
    {type:'srflx', protocol:'udp', address:'203.0.113.2', port:5004},
  ]);
  assert.deepEqual(calls.at(-1), {op:'rtc', session:'first', sdp:'original', endpoint:'203.0.113.1:5003'});
});

test('tailnet only keeps all traffic on the existing HTTPS connection', async () => {
  const {calls, rtc, tap} = await peerViewer({claim:{session:'first', stun:''}});
  assert.equal(rtc.config, undefined);
  tap();
  assert.deepEqual(calls.map(c => c.op), ['status', 'claim', 'stream', 'input']);
});

test('a window switch pauses gestures until a fresh frame without a security alert', async () => {
  const {claim, calls, tick, tap, push, el} = await viewer();
  await claim();
  push({error:'screenshot_failed', switching:true});
  await flush();
  assert.equal(el.status.textContent, JSON.parse(strings).take_switching);
  assert.equal(el.warning.hidden, true);
  assert.ok(el.screen.src.endsWith('mock'));
  tap();
  assert.equal(calls.filter(c => c.op === 'input').length, 0);
  push({...frame, seq:0, base64:'new-app', screenshot_id:'new-id'});
  await flush();
  await tick();
  assert.ok(el.screen.src.endsWith('new-app'));
  tap();
  assert.equal(calls.at(-1).screenshot_id, 'new-id');
});

test('transition timeout clears only old pixels, even during a slow replacement decode', async () => {
  const {open, rtc, send, el, tick, full} = await peerViewer();
  await open();
  let finish;
  rtc.decoding = new Promise(resolve => { finish = resolve; });
  send({path:1, error:'stale_screenshot'}, {...full, base64:'slow'});
  await flush();
  await tick(500);
  assert.equal(el.screen.src, undefined);
  finish();
  await flush();
  assert.ok(el.screen.src.endsWith('slow'));
});

test('real guards immediately hide a transitioning screen and explain the reason', async () => {
  const {claim, push, el, tap, calls} = await viewer();
  await claim();
  for (const [error, label] of Object.entries({
    blocked_app:'take_guarded', blocked_notification:'take_notification',
    protected_ui:'take_capture_consent', screenshot_consent:'take_capture_consent', device_locked:'take_locked',
    screen_off:'take_screen_off', accessibility_disabled:'take_accessibility',
    screenshot_failed:'take_unavailable',
  })) {
    push({error:'stale_screenshot'});
    push({error});
    await flush();
    assert.equal(el.screen.src, undefined);
    assert.equal(el.warning.textContent, JSON.parse(strings)[label]);
    tap();
    push({...frame, seq:0});
    await flush();
    assert.equal(el.warning.hidden, true);
  }
  assert.equal(calls.filter(c => c.op === 'input').length, 0);
});


test('a pending keyguard check hides pixels immediately and never replays input', async () => {
  const {open, send, el, tap, sent, full} = await peerViewer();
  await open();
  const checking = {path:1, error:'screenshot_failed', checking_lock:true};
  send(checking);
  assert.equal(el.screen.src, undefined);
  assert.equal(el.warning.hidden, true);
  tap();
  assert.equal(sent.length, 0);
  send(full);
  await flush();
  assert.equal(el.screen.hidden, false);
  assert.equal(el.warning.hidden, true);
  send(checking, {path:1, error:'device_locked'});
  assert.equal(el.screen.src, undefined);
  assert.equal(el.warning.textContent, JSON.parse(strings).take_locked);
  tap();
  assert.equal(sent.length, 0);
});


test('a tap on the disabled navigation row cannot send a second command', async () => {
  const {claim, calls, el} = await viewer();
  await claim();
  let prevented = 0;
  const event = {touches:[{}], preventDefault() { prevented++; }};
  el.nav.ontouchstart({...event, target:el.keyboard});
  assert.equal(prevented, 0);
  el.nav.ontouchstart({...event, target:el.nav});
  el.nav.ondblclick(event);
  assert.equal(prevented, 2);
  assert.equal(calls.filter(c => c.op === 'input').length, 0);
});

test('binary HTTPS reassembles arbitrary chunks and decodes only changed rectangles', async () => {
  const {claim, calls, bytes, api, el, draws, blobs, revoked, tap} = await viewer('', {binary:true});
  await claim();
  assert.deepEqual(calls.at(-1), {op:'stream', session:'first', binary:true});
  assert.equal(el.screen.src, 'blob:1');
  assert.deepEqual(revoked, ['blob:1']);
  const jpeg = Buffer.from([255,216,0,10,255,217]);
  api.decodeSize = [128, 64];
  const patch = binaryRecord({...frame, seq:0, patch_x:32, patch_y:128, patch_width:128, patch_height:64}, jpeg);
  for (const byte of patch) bytes(Uint8Array.of(byte));
  await flush();
  assert.deepEqual(draws.at(-2), [32,128]);
  assert.equal(el.screen.src, 'blob:2');
  assert.equal(blobs[1].type, 'image/jpeg');
  assert.deepEqual(Buffer.from(await blobs[1].arrayBuffer()), jpeg);
  bytes(Buffer.concat([
    binaryRecord({...frame, seq:0, patch_width:128, patch_height:64}, jpeg),
    binaryRecord({...frame, base64:undefined, seq:0, screenshot_id:'최신', unchanged:true}),
  ]));
  await flush();
  assert.deepEqual(draws.at(-2), [0,0]);
  assert.equal(el.screen.src, 'blob:3');
  assert.deepEqual(revoked, ['blob:1', 'blob:2', 'blob:3']);
  tap();
  assert.equal(calls.at(-1).screenshot_id, '최신');
});

test('binary RTC accepts split acknowledgements, hides obsolete pixels and resumes binary HTTPS', async () => {
  const {channel, open, send, tap, sent, full, api, el, push, calls, revoked} = await peerViewer({binary:true});
  assert.equal(channel.binaryType, 'arraybuffer');
  await open();
  assert.equal(el.peer.hidden, false);
  tap();
  send({ack:1}, {...full, seq:1});
  await flush();
  assert.equal(sent.length, 1);
  assert.equal(el.release.disabled, false);
  let finish;
  api.decoding = new Promise(resolve => { finish = resolve; });
  send({...full, seq:1});
  await flush();
  send({path:1, error:'device_locked'});
  assert.equal(el.screen.src, undefined);
  assert.deepEqual(revoked, ['blob:1', 'blob:2', 'blob:3', 'blob:4']);
  finish();
  await flush();
  assert.equal(el.screen.src, undefined);
  channel.close();
  assert.equal(calls.at(-1).op, 'relay');
  push({...frame, path:2, seq:1});
  await flush();
  assert.equal(el.screen.src, 'blob:5');
  assert.deepEqual(revoked, ['blob:1', 'blob:2', 'blob:3', 'blob:4', 'blob:5']);
  tap();
  assert.equal(calls.at(-1).op, 'input');
  assert.equal(calls.at(-1).seq, 2);
});

test('malformed binary RTC during a tap freezes control without replay', async () => {
  const {channel, open, tap, calls, sent, el} = await peerViewer({binary:true});
  await open();
  tap();
  channel.onmessage({data:'{"ack":1}\n'});
  await flush();
  assert.equal(sent.length, 1);
  assert.equal(el.screen.src, undefined);
  assert.equal(calls.at(-1).op, 'disconnect');
  assert.ok(!calls.some(c => c.op === 'input' || c.op === 'relay'));
});

test('invalid binary framing clears the viewer before allocating or decoding more images', async () => {
  for (const bad of [
    Buffer.alloc(8),
    Buffer.from([0,0,64,1,0,0,0,0]),
    Buffer.from([0,0,0,2,0,64,0,1]),
    binaryRecord({...frame, seq:0}, Buffer.alloc(0)),
    binaryRecord({...frame, seq:0, unchanged:true}),
    binaryRecord({error:'device_locked'}, Buffer.of(1)),
  ]) {
    const {claim, bytes, calls, el, blobs} = await viewer('', {binary:true});
    await claim();
    bytes(bad);
    await flush();
    assert.equal(el.screen.src, undefined);
    assert.equal(calls.at(-1).op, 'disconnect');
    assert.equal(blobs.length, 1);
  }
});

test('reject out-of-bounds rectangles and revoke blob URLs on size or decode failure', async () => {
  for (const patch of [
    {patch_x:-1}, {patch_x:800}, {patch_y:1750}, {patch_width:0},
    {patch_height:0}, {patch_x:1.5}, {patch_width:100}, {decodeError:true},
  ]) {
    const {claim, push, api, el, calls, blobs, revoked} = await viewer('', {binary:true});
    await claim();
    api.decodeSize = [128,64];
    api.decodeError = patch.decodeError;
    push({...frame, seq:0, patch_width:128, patch_height:64, ...patch});
    await flush();
    assert.equal(el.screen.src, undefined);
    assert.equal(calls.at(-1).op, 'disconnect');
    assert.equal(blobs.length, revoked.length);
  }
});

test('time the latest input to its matching frame, ignoring old frames and clearing on lock', async () => {
  const {rtc, el, tap, push} = await peerViewer({claim:{session:'first', stun:''}});
  push({...frame, route:'relay', seq:0});
  await flush();
  assert.equal(el.peer.textContent, 'TS Relay');
  assert.equal(el.latency.hidden, true);
  rtc.time = 100;
  tap();
  rtc.time = 200;
  tap();
  rtc.time = 250;
  push({...frame, route:'relay', seq:1});
  await flush();
  assert.equal(el.latency.hidden, true);
  rtc.time = 480;
  push({...frame, route:'relay', seq:2});
  await flush();
  assert.equal(el.latency.textContent, '280 ms');
  assert.equal(el.latency.hidden, false);
  push({...frame, route:'direct', seq:2});
  await flush();
  assert.equal(el.peer.textContent, 'TS Direct');
  assert.equal(el.latency.hidden, true);
  push({error:'device_locked'});
  await flush();
  assert.equal(el.peer.hidden, true);
});

test('fit the phone to the available height and switch to a strip for a wide image', async () => {
  const {el, claim, push, api} = await viewer('', {binary:true});
  el.area.clientWidth = 430;
  el.area.clientHeight = 775;
  await claim();
  api.decodeSize = [540, 1200];
  push({...frame, seq:0, image_width:540, image_height:1200});
  await flush();
  assert.equal(el.workspace['data-layout'], 'side');
  assert.equal(el.screen.style.width, 'min(100%, 45cqh)');
  api.decodeSize = [1200, 540];
  push({...frame, seq:0, image_width:1200, image_height:540});
  await flush();
  assert.equal(el.workspace['data-layout'], 'bottom');
  assert.equal(el.screen.width, 1200);
  assert.equal(el.screen.height, 540);
});

test('canceling the compact return button keeps the session and screen', async () => {
  const {el, claim, calls} = await viewer();
  await claim();
  el.release.onclick();
  assert.equal(el.confirm.open, true);
  assert.equal(el.return.textContent, 'Return control to Pickle');
  el.cancel.onclick();
  assert.equal(el.confirm.open, false);
  assert.equal(el.screen.hidden, false);
  assert.equal(calls.some(c => c.op === 'release'), false);
});

for (const binary of [false,true]) {
  test('late text refusal preserves the new frame and patch base, binary=' + binary, async () => {
    const {el, api, push, claim, calls, tap} = await viewer('', {binary});
    await claim();
    let finish;
    api.input = new Promise(resolve => { finish = resolve; });
    el.draft.value = 'edit';
    el.send.onclick();
    await flush();
    push({...frame, seq:1, screenshot_id:'updated'});
    await flush();
    finish({error:'no_focused_field'});
    await flush();
    push({...frame, seq:1, screenshot_id:'current', base64:undefined, unchanged:true});
    await flush();
    assert.equal(el.screen.hidden, false);
    assert.ok(!calls.some(c => c.op === 'disconnect'));
    api.input = {ok:true};
    tap();
    assert.equal(calls.at(-1).screenshot_id, 'current');
  });
}

test('code and passkey sign-in need no remember choice', async () => {
  const {el, calls, api, navigator} = await viewer('', {status:{error:'unauthorized'}});
  assert.equal(el.remember, undefined);
  el.code.value = '123 456';
  el.pair.onsubmit({preventDefault() {}});
  await flush();
  assert.deepEqual(calls.find(c => c.op === 'pair'), {op:'pair', pairing_code:'123456'});
  api['login-begin'] = {flow:'f', publicKey:{challenge:'AQ'}};
  navigator.credentials.get = async () => ({toJSON: () => ({id:'mock'})});
  await el.signin.onclick();
  assert.deepEqual(calls.find(c => c.op === 'login-finish'), {
    op:'login-finish', flow:'f', credential:{id:'mock'},
  });
});
