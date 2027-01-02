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
    const classes = new Set();
    el[id] = {
      classes,
      replaceChildren(...children) { this.children = children; }, style: {}, classList: {toggle() {}, add: name => classes.add(name), remove: name => classes.delete(name)}, setAttribute(key, value) { this[key] = value; }, focus() {},
      removeAttribute(k) { delete this[k]; }, setPointerCapture() {},
      getBoundingClientRect: () => ({left: 50, top: 0, right: 350, bottom: 600, width: 300, height: 600}),
      clientWidth: 400, clientHeight: 600, offsetWidth: 300, offsetHeight: 600,
      showModal() { this.open = true; }, close() { this.open = false; },
    };
  }
  const addEventListener = (name, fn) => { events[name] = fn; };
  const canvas = () => ({
    replaceChildren(...children) { this.children = children; },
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
    const payload = JSON.parse(opts.body);
    if (op === 'dialog') { payload.dialogOp = payload.op; delete payload.op; }
    if (op === 'file') { payload.fileOp = payload.op; delete payload.op; }
    if (op === 'tab') { payload.tabOp = payload.op; delete payload.op; }
    calls.push({op, ...payload});
    if ((op === 'stream' || op === 'watch') && !api[op]) {
      const body = new ReadableStream({start(c) { controller = c; }});
      opts.signal.addEventListener('abort', () => controller.close());
      push({...api.frame, seq:0});
      const headers = new Headers({'Content-Type':api.binary ? 'application/octet-stream' : 'application/x-ndjson'});
      return {ok:true, body, headers};
    }
    const data = await (api[op] || {ok: true});
    return {ok: !data.error, json: () => data};
  };
  runInNewContext(source, {
    window: {addEventListener, PublicKeyCredential: publicKey, RTCPeerConnection:rtc?.Connection,
      visualViewport:replies.viewport, requestAnimationFrame:fn => fn()}, navigator, PublicKeyCredential: publicKey,
    document, fetch, URLSearchParams, history: {replaceState() {}}, location: {hash, host: 'phone.invalid'},
    VideoDecoder:replies.decoder, EncodedVideoChunk:replies.decoder && class { constructor(init) { Object.assign(this, init); } },
    AudioContext:replies.AudioContext, Blob, ArrayBuffer, URL: {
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
    setTimeout(fn, delay) { timers.set(fn, delay); return fn; },
    clearTimeout(fn) { timers.delete(fn); },
  });
  await flush();
  const tick = async (ms = 9999) => {
    for (const [fn, delay] of [...timers]) {
      if (delay <= ms) { timers.delete(fn); fn(); }
    }
    await flush();
  };
  const claim = async () => { await el.claim.onclick(); await flush(); };
  const tap = () => { el.stage.onpointerdown(event(100, 300)); el.stage.onpointerup(event(100, 300)); };
  return {events, el, calls, api, timers, tick, claim, tap, document, navigator, push, close: () => controller.close(),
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
  assert.match(el.notice.textContent, /Automatic return may still run/);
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
  assert.equal(el.releaseLabel.textContent, 'Return');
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
  assert.deepEqual(calls.map(c => c.op), ['status', 'spaces', 'claim', 'stream', 'input']);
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

test('a managed tab has its own consent, controls and return warning', async () => {
  const status = {state: 'pending', client: 'Pickle', target: 'browser', page: 'p2'};
  const {el, calls, claim} = await viewer('#invitation', {status});
  assert.match(el.privacy.textContent, /DroidPod Browser · p2/);
  assert.equal(el.home.hidden, true);
  assert.equal(el.recents.hidden, true);
  await claim();
  assert.match(el.check.textContent, /returning this space/);
  assert.deepEqual(calls.find(c => c.op === 'claim'), {op: 'claim', request: 'invitation', target:'browser'});
});

const webFrame = {...frame, id:1, screenshot_id:'1', page:'p1', document:9, origin:'https://shop.example.org',
  tabs_version:1, tab_count:2, version:0, seq:0};
function browserViewer(extra = {}) {
  return viewer('#web', {frame:webFrame, tabs:{tabs:[{label:'p1'}, {label:'p2'}], tabs_version:1, tab_count:2, offset:0}, status:{state:'pending', target:'browser', page:'p1',
    origin:webFrame.origin, client:'Pickle'}, claim:{target:'browser', session:'web', client:'Pickle'}, ...extra});
}

test('site prompt text is inert, tied to one document and answered once', async () => {
  const dialog = {kind:'prompt', origin:'', message:'<img onerror=alert()>', value:'initial'};
  const {claim, el, calls, push} = await browserViewer({binary:true, dialog});
  await claim();
  const request = {page:'p1', origin:webFrame.origin, unchanged:true, dialog:'one', dialog_document:9};
  push(request);
  await flush();
  assert.equal(el.siteDialog.open, true);
  assert.equal(el.siteText.textContent, dialog.message);
  assert.equal(el.siteValue.value, 'initial');
  el.siteValue.value = 'reply';
  el.siteValue.reportValidity = () => true;
  await el.siteOK.onclick();
  push(request);
  await flush();
  assert.equal(el.siteDialog.open, false);
  assert.deepEqual(calls.filter(c => c.op === 'dialog'), [
    {op:'dialog', session:'web', page:'p1', document:9, dialog:'one', dialogOp:'show'},
    {op:'dialog', session:'web', page:'p1', document:9, dialog:'one', dialogOp:'accept', text:'reply'},
  ]);
});

test('selection sends only row indices and a stale prompt disappears', async () => {
  const dialog = {kind:'select', labels:['one','two'], selected:[0], multiple:true};
  const {claim, el, calls, push} = await browserViewer({dialog});
  await claim();
  const request = {page:'p1', unchanged:true, dialog:'first', dialog_document:9};
  push(request);
  await flush();
  assert.equal(el.siteOptions.children[0].selected, true);
  el.siteOptions.selectedOptions = [el.siteOptions.children[1]];
  await el.siteOK.onclick();
  assert.equal(calls.find(c => c.dialogOp === 'accept').text, '1');
  push({...request, dialog:'second'});
  await flush();
  assert.equal(el.siteDialog.open, true);
  push({page:'p1', unchanged:true});
  await flush();
  assert.equal(el.siteDialog.open, false);
  assert.equal(el.siteOptions.children.length, 0);
});

test('remote playback needs a gesture and stops when the selected tab changes', async () => {
  const played = [];
  let closed = 0;
  class AudioContext {
    state = 'running';
    currentTime = 1;
    async resume() {}
    async close() { closed++; }
    createBuffer(channels, length, rate) {
      assert.deepEqual([channels,length,rate], [1,2,16000]);
      const samples = new Float32Array(length);
      return {duration:length/rate, getChannelData:() => samples};
    }
    createBufferSource() {
      return {connect() {}, start() { played.push([...this.buffer.getChannelData()]); }};
    }
  }
  const {claim, el, calls, push} = await browserViewer({AudioContext, binary:true});
  await claim();
  const pcm = {page:'p1', unchanged:true, sound:true, audio:'AEAAwA=='};
  push(pcm);
  await flush();
  assert.deepEqual(played, []);
  await el.webSound.onclick();
  // The sound POST completed before the last silent stream record arrived.
  push({page:'p1', unchanged:true, version:0, tabs_version:1});
  await flush();
  assert.equal(closed, 0);
  push(pcm);
  await flush();
  assert.deepEqual(played, [[.5,-.5]]);
  assert.deepEqual(calls.find(c => c.dialogOp === 'sound'),
    {op:'dialog',session:'web',page:'p1',document:9,dialogOp:'sound'});
  push({page:'p2', unchanged:true, tabs_version:2});
  await flush();
  assert.equal(closed, 1);
  assert.equal(el.webSound['aria-pressed'], 'false');
});

test('a pending media request cannot let a busy tab command blank the last picture', async () => {
  let complete;
  const dialog = new Promise(resolve => { complete = resolve; });
  const {claim, el, calls, push} = await browserViewer({dialog, tab:{error:'busy', version:0}});
  await claim();
  const pdf = el.webPDF.onclick();
  await flush();
  assert.equal(el.webBack.disabled, true);
  await el.webBack.onclick();
  assert.equal(calls.some(c => c.op === 'tab'), false);
  complete({ok:true});
  await pdf;
  push({page:'p1', unchanged:true, version:0, tabs_version:1});
  await flush();
  assert.equal(el.screen.hidden, false);
  assert.equal(el.webBack.disabled, false);
});

test('sound startup cannot follow a navigation before the first PCM packet', async () => {
  let closed = 0;
  class AudioContext {
    async resume() {}
    async close() { closed++; }
  }
  const {claim, el, push} = await browserViewer({AudioContext});
  await claim();
  await el.webSound.onclick();
  push({...webFrame, id:2, document:10});
  await flush();
  assert.equal(closed, 1);
  assert.equal(el.webSound['aria-pressed'], 'false');
});

test('right click and PDF dispatch target only the current browser picture', async () => {
  const {claim, el, calls} = await browserViewer();
  await claim();
  el.stage.oncontextmenu({...event(200,300), preventDefault() {}});
  await flush();
  const click = calls.find(c => c.kind === 'context');
  assert.deepEqual([click.page,click.document,click.x,click.y], ['p1',9,450,900]);
  await el.webPDF.onclick();
  assert.deepEqual(calls.find(c => c.dialogOp === 'pdf'),
    {op:'dialog',session:'web',page:'p1',document:9,dialogOp:'pdf'});
});

const chooser = {id:'first', document:9, accept:'.apk', multiple:false, max_bytes:512 << 20, max_files:1};
const fileFrame = {page:webFrame.page, origin:webFrame.origin, unchanged:true, chooser};

test('idle browser frame opens a chooser, explicit send transfers bounded chunks before selection', async () => {
  const {claim, el, calls, push} = await browserViewer({binary:true});
  await claim();
  push(fileFrame);
  await flush();
  assert.equal(el.fileDialog.open, true);
  assert.equal(el.fileSite.textContent, webFrame.origin);
  assert.equal(el.filePicker.accept, '.apk');
  assert.equal(el.filePicker.multiple, false);
  assert.equal(el.fileSend.disabled, true);
  const bytes = Buffer.alloc(512 * 1024 + 13, 255);
  const file = Object.assign(new Blob([bytes]), {name:'app.apk'});
  el.filePicker.files = [file];
  el.filePicker.onchange();
  push(fileFrame);
  await flush();
  assert.equal(el.fileSend.disabled, false);
  assert.equal(calls.filter(c => c.op === 'file').length, 0);
  await el.fileSend.onclick();
  const sent = calls.filter(c => c.op === 'file');
  assert.deepEqual(sent.map(c => c.fileOp), ['chunk','chunk','select']);
  assert.ok(sent.every(c => c.page === 'p1' && c.document === 9 && c.session === 'web' && c.chooser === 'first'));
  assert.equal(sent[1].offset, 512 * 1024);
  assert.equal(sent[1].name, file.name);
  assert.equal(sent[2].count, 1);
  assert.deepEqual(Buffer.concat(sent.slice(0,2).map(c => Buffer.from(c.data,'base64url'))), bytes);
  push(fileFrame);
  await flush();
  assert.equal(el.fileDialog.open, false);
  assert.equal(el.filePicker.value, '');
});

test('cancel while staging, oversize rejection and document changes cannot submit a file', async () => {
  const {claim, el, calls, push, api} = await browserViewer({frame:{...webFrame,chooser}});
  await claim();
  el.filePicker.files = [{name:'large.apk', size:chooser.max_bytes + 1}];
  el.filePicker.onchange();
  assert.equal(el.fileError.hidden, false);
  assert.equal(el.fileSend.disabled, true);
  let resume;
  api.file = new Promise(resolve => { resume = resolve; });
  el.filePicker.files = [Object.assign(new Blob(['test']), {name:'small.apk'})];
  el.filePicker.onchange();
  const sending = el.fileSend.onclick();
  await flush();
  el.fileCancel.onclick();
  resume({ok:true});
  await sending;
  assert.deepEqual(calls.filter(c => c.op === 'file').map(c => c.fileOp), ['chunk','cancel']);
  push({...fileFrame, chooser:{...chooser,id:'second'}});
  await flush();
  assert.equal(el.fileDialog.open, true);
  push({...webFrame, document:10, id:2});
  await flush();
  assert.equal(el.fileDialog.open, false);
  assert.equal(calls.filter(c => c.fileOp === 'select').length, 0);
});

test('browser consent, changing origin, tabs and explicit return of the selected page', async () => {
  const {claim, el, calls, push, api} = await browserViewer();
  assert.equal(el.site.textContent, webFrame.origin);
  assert.match(el.privacy.textContent, /shared cookies/);
  assert.equal(el.client.textContent, 'Pickle');
  assert.deepEqual(calls.map(c => c.op), ['status']);
  await claim();
  assert.equal(calls[1].origin, webFrame.origin);
  assert.equal(el.browserBar.hidden, false);
  assert.equal(el.origin.textContent, webFrame.origin);
  assert.equal(el.giveBack.textContent, 'Return control to Pickle');
  assert.ok(el.home.hidden && el.back.hidden && el.recents.hidden && el.release.hidden);
  assert.equal(el.tabs.children.length, 2);
  push({...webFrame, id:2, origin:'https://sign.example.org', document:10});
  await flush();
  assert.equal(el.origin.textContent, 'https://sign.example.org');
  el.tabs.value = 'p2';
  api.tab = {...webFrame, page:'p2', version:1};
  await el.tabs.onchange();
  assert.deepEqual(calls.findLast(c => c.op === 'tab'), {op:'tab', session:'web', tabOp:'select', page:'p2'});
  push({...webFrame, id:3, page:'p2', version:1, document:11});
  push({...webFrame, id:2, version:0});
  await flush();
  assert.equal(el.tabs.value, 'p2');
  el.giveBack.onclick();
  await el.return.onclick();
  assert.deepEqual(calls.at(-1), {op:'release',session:'web',page:'p2'});
  assert.equal(el.screen.hidden, true);
});

test('browser Korean composition commits once and never sends phone replacement text', async () => {
  const {claim, el, calls, events} = await browserViewer();
  await claim();
  const d = el.draft;
  d.oncompositionstart();
  d.oncompositionupdate({data:'ㅎ'});
  d.oncompositionupdate({data:'한'});
  d.oninput({data:'한',isComposing:true});
  d.oncompositionend({data:'한'});
  d.oninput({data:'한'});
  await flush();
  d.oncompositionstart();
  d.oncompositionupdate({data:'ㄱ'});
  d.oncompositionend({data:''});
  await flush();
  d.oncompositionstart();
  d.oncompositionupdate({data:'글'});
  d.onblur();
  await flush();
  events.keydown({key:'Enter', preventDefault(){}});
  await flush();
  const inputs = calls.filter(c => c.op === 'input');
  assert.deepEqual(inputs.map(m => m.kind), ['compose','compose','commit','compose','cancel_composing','compose','finish_composing','key']);
  assert.equal(inputs[2].text, '한');
  assert.equal(inputs.at(-1).key, 'enter');
  assert.ok(inputs.every((m,i) => m.session === 'web' && m.page === 'p1' && m.document === 9 && m.seq === i+1 && !m.action));
});

test('browser zoom preserves viewport and maps touches, mouse and wheel to CSS pixels', async () => {
  const {claim, el, calls} = await browserViewer();
  await claim();
  el.zoom.onclick();
  assert.match(el.screen.style.transform, /scale\(2\)/);
  el.screen.getBoundingClientRect = () => ({left:-100,top:-300,width:600,height:1200,right:500,bottom:900});
  for (const pointerType of ['touch','mouse']) {
    const e = {...event(200,300),pointerType};
    el.stage.onpointerdown(e);
    el.stage.onpointermove(e);
    el.stage.onpointerup(e);
    await flush();
  }
  el.stage.onwheel({...event(200,300),deltaX:0,deltaY:10,preventDefault(){}});
  await flush();
  const inputs = calls.filter(c => c.op === 'input');
  assert.deepEqual(inputs.map(c => c.kind), ['touch','touch','touch','mouse','mouse','mouse','wheel']);
  assert.equal(inputs.at(-1).dy, 15);
  assert.ok(inputs.every(c => c.x === 450 && c.y === 900));
  assert.ok(!calls.some(c => c.op === 'resize'));
});

test('browser disconnect discards queued input, reconnect is explicit and end never returns', async () => {
  const {claim, el, events, api, calls, tap} = await browserViewer();
  await claim();
  let done;
  api.input = new Promise(resolve => {done = resolve;});
  tap();
  events.offline();
  done({ok:true});
  await flush();
  assert.equal(el.screen.hidden, true);
  assert.equal(calls.filter(c => c.op === 'input').length, 1);
  assert.equal(calls.at(-1).op, 'disconnect');
  api.status.state = 'disconnected';
  await el.retry.onclick();
  assert.match(el.notice.textContent, /space stays on hold/);
  assert.equal(el.claim.textContent, 'Reconnect');
  assert.equal(el.recover.hidden, false);
  assert.equal(calls.filter(c => c.op === 'claim').length, 1);
  api.claim.session = 'next';
  await claim();
  el.endTask.onclick();
  assert.match(el.check.textContent,/close all its tabs.*Other spaces/);
  await el.return.onclick();
  assert.deepEqual(calls.at(-1), {op:'end',session:'next'});
  assert.ok(!calls.some(c => c.op === 'release'));
});

test('owner starts from the direct page and can end a lost hold without claiming', async () => {
  const {el, calls, api} = await viewer('', {status:{state:'idle'}, browser:{request:'new'}, spaces:{spaces:[{space_id:'s1',name:'orders',state:'ready'}]}});
  assert.equal(el.chooseBrowser.hidden,false);
  api.status = {state:'pending',target:'browser',page:'p1',origin:webFrame.origin,client:'Pickle'};
  await el.chooseBrowser.onclick();
  assert.equal(el.spaces.children[0].children[0].textContent, 'orders');
  await el.spaces.children[0].onclick();
  assert.deepEqual(calls.at(-2), {op:'browser',space_id:'s1'});
  assert.deepEqual(calls.at(-1), {op:'status',request:'new'});
  assert.equal(el.site.textContent,webFrame.origin);
  api.status = {state:'disconnected',target:'browser',lost:true};
  await el.retry.onclick();
  assert.equal(el.claim.hidden,true);
  el.recover.onclick();
  await el.return.onclick();
  assert.deepEqual(calls.at(-1), {op:'end',request:'new'});
  assert.ok(!calls.some(c => c.op === 'claim'));
});

test('browser drops superseded frames and stops queued input on stale_input', async () => {
  const {claim, push, api, el, calls, tap} = await browserViewer({binary:true});
  await claim();
  let complete;
  api.decoding = new Promise(r => { complete = r; });
  push({...webFrame, id:2, origin:'https://old.example.org'});
  await flush();
  push({...webFrame,id:3,origin:'https://middle.example.org'});
  push({...webFrame,id:4,origin:'https://new.example.org'});
  await flush();
  complete();
  await flush();
  assert.equal(el.origin.textContent,'https://new.example.org');
  api.input = {error:'stale_input'};
  tap();
  await flush();
  assert.equal(calls.filter(c => c.op === 'input').length,1);
  assert.equal(el.warning.textContent, JSON.parse(strings).take_browser_stale_input);
  assert.equal(el.viewer.hidden,false);
});

test('200 wheel events at 60 Hz coalesce while the first ack is delayed', async () => {
  let ack;
  const {claim, el, calls} = await browserViewer({input:new Promise(r => { ack = r; })});
  await claim();
  for (let i = 0; i < 200; i++) {
    el.stage.onwheel({...event(100+i, 200+i, i*1000/60), deltaX:-1, deltaY:2, preventDefault(){}});
    await flush();
  }
  assert.equal(calls.filter(c => c.op === 'input').length, 1);
  ack({ok:true});
  await flush();
  assert.deepEqual(calls.filter(c => c.op === 'input').map(c => [c.kind,c.seq,c.dx,c.dy,c.x,c.y]), [
    ['wheel',1,-3,6,150,600], ['wheel',2,-597,1194,747,1197],
  ]);
  assert.ok(!calls.some(c => c.op === 'disconnect'));
  assert.equal(el.viewer.hidden, false);
});

const edits = calls => calls.filter(c => c.op === 'input').map(c => [c.kind, c.text ?? c.key]);

test('standard Korean composition commits each syllable once even with a trailing input', async () => {
  const {claim, el:{draft}, calls} = await browserViewer();
  await claim();
  for (const updates of [['ㅎ','하','한'],['ㄱ','그','글']]) {
    draft.oncompositionstart();
    for (const data of updates) {
      draft.value = data;
      draft.oncompositionupdate({data});
      draft.oninput({data,isComposing:true});
      await flush();
    }
    draft.oncompositionend({data:updates.at(-1)});
    draft.oninput({data:updates.at(-1)});
    await flush();
  }
  assert.deepEqual(edits(calls), [
    ['compose','ㅎ'],['compose','하'],['compose','한'],['commit','한'],
    ['compose','ㄱ'],['compose','그'],['compose','글'],['commit','글'],
  ]);
  assert.equal(draft.value, '');
});

test('WebKit Korean input without composition events replaces only the unfinished syllable', async () => {
  const {claim, el:{draft}, calls} = await browserViewer();
  await claim();
  for (const value of ['ㅎ','하','한','한글','한글 ']) {
    draft.value = value;
    draft.oninput({data:value.at(-1),inputType:'insertText'});
    assert.equal(draft.value, value.endsWith(' ') ? '' : value);
    await flush();
  }
  assert.deepEqual(edits(calls), [
    ['compose','ㅎ'],['compose','하'],['compose','한'],['commit','한'],['compose','글'],['commit','글 '],
  ]);
  assert.equal(edits(calls).filter(([k]) => k === 'commit').map(([,s]) => s).join(''), '한글 ');
});

test('WebKit Korean preedit ends on blur, Enter and deletion', async () => {
  const {claim, el:{draft}, events, calls} = await browserViewer();
  await claim();
  for (const boundary of ['blur','enter','delete']) {
    draft.value = '한';
    draft.oninput({data:null});
    if (boundary === 'blur') draft.onblur();
    if (boundary === 'enter') events.keydown({key:'Enter',target:draft,preventDefault(){}});
    if (boundary === 'delete') {
      draft.value = '';
      draft.oninput({inputType:'deleteContentBackward'});
    }
    assert.equal(draft.value, '');
    await flush();
  }
  assert.deepEqual(edits(calls), [
    ['compose','한'],['commit','한'],['compose','한'],['commit','한'],['key','enter'],
    ['compose','한'],['cancel_composing',undefined],
  ]);
});

test('confirmation and toolbar wrap the full origin including the rightmost domain at 390px', async () => {
  const origin = 'https://accounts.google.com.signin.v3.identifier.session-check.example.net';
  const {claim, el} = await browserViewer({status:{state:'pending',target:'browser',page:'p1',origin},
    frame:{...webFrame,origin}});
  el.gate.clientWidth = el.browserBar.clientWidth = 390;
  assert.equal(el.site.textContent, origin);
  await claim();
  assert.equal(el.origin.textContent, origin);
  const rules = read('assets/take.css').match(/#site,\s*#origin\s*\{([^}]+)\}/)[1];
  assert.match(rules, /overflow-wrap:\s*anywhere/);
  assert.match(rules, /word-break:\s*break-word/);
  assert.match(rules, /white-space:\s*normal/);
  assert.doesNotMatch(rules, /overflow(-x)?:|ellipsis|nowrap|line-clamp|max-height/);
});

test('history changes preserve queued edits and composition but changing tabs discards them', async () => {
  for (const page of ['p1','p2']) {
    let ack;
    const {claim, el:{draft}, calls, push} = await browserViewer({input:new Promise(r => { ack = r; })});
    await claim();
    draft.oncompositionstart();
    draft.oncompositionupdate({data:'ㅎ'});
    draft.oncompositionupdate({data:'하'});
    draft.value = '하';
    push({...webFrame,id:2,page,document:10});
    await flush();
    assert.equal(draft.value, page === 'p1' ? '하' : '');
    draft.oncompositionupdate({data:'한'});
    draft.oncompositionend({data:'한'});
    ack({ok:true});
    await flush();
    const inputs = calls.filter(c => c.op === 'input').map(c => [c.kind,c.text,c.document]);
    assert.deepEqual(inputs, page === 'p1' ? [
      ['compose','ㅎ',9],['compose','하',9],['compose','한',10],['commit','한',10],
    ] : [['compose','ㅎ',9]]);
  }
});

test('stale_input clears a WebKit draft without committing it into a new field', async () => {
  const {claim, el:{draft}, calls} = await browserViewer({input:{error:'stale_input'}});
  await claim();
  draft.value = '한';
  draft.oninput({data:'한'});
  await flush();
  draft.onblur();
  assert.equal(draft.value, '');
  assert.deepEqual(edits(calls), [['compose','한']]);
});

test('busy on New Tab keeps the viewer on the current tab, before or after dispatch', async () => {
  for (const version of [0, 1]) {
    const {claim, el, calls, push, tap} = await browserViewer({tab:{error:'busy', version}});
    await claim();
    el.address.value = 'https://example.org';
    await el.openTab.onsubmit({preventDefault(){}});
    assert.equal(el.viewer.hidden, false);
    assert.equal(el.warning.hidden, false);
    assert.equal(el.warning.textContent, JSON.parse(strings).take_input_failed);
    assert.equal(el.reload.disabled, false);
    push({...webFrame, id:2, version});
    await flush();
    assert.equal(el.screen.hidden, false);
    tap();
    await flush();
    assert.equal(calls.filter(c => c.op === 'input' && c.page === 'p1').length, 2);
    assert.equal(calls.filter(c => c.op === 'tab').length, 1);
    assert.ok(!calls.some(c => c.op === 'disconnect'));
  }
});

test('idle frames announce a failed wake only once until the warning changes', async () => {
  const {claim, el, push} = await browserViewer();
  await claim();
  const writes = [];
  Object.defineProperty(el.warning, 'textContent', {
    get() { return writes.at(-1) || ''; },
    set(value) { writes.push(value); },
  });
  const idle = {unchanged:true, seq:0, version:0, page:'p1', wake_failed:true};
  push(idle);
  push(idle);
  await flush();
  assert.deepEqual(writes, [JSON.parse(strings).take_browser_navigation_failed]);
  push({...webFrame, id:2});
  await flush();
  assert.equal(el.warning.hidden, true);
  assert.equal(writes.at(-1), '');
});

test('tab navigation can outlast 20s and reports load errors without dropping the viewer', async () => {
  for (const error of ['navigation_failed','navigation_timeout']) {
    let finish;
    const {claim, el, calls, push, timers, tick, tap} = await browserViewer({tab:new Promise(r => { finish = r; })});
    await claim();
    el.address.value = 'https://slow.example.org';
    const changing = error === 'navigation_failed' ? el.openTab.onsubmit({preventDefault(){}}) : el.reload.onclick();
    await tick(25000);
    assert.equal(el.viewer.hidden, false);
    assert.equal(timers.size, 2); // Both the request and frame watchdog must still be pending.
    finish({error});
    await changing;
    push({...webFrame,id:2,version:1,document:10});
    await flush();
    assert.equal(el.warning.hidden, false);
    assert.match(el.warning.textContent, /page didn.t load/);
    assert.equal(el.reload.disabled, false);
    assert.equal(el.screen.hidden, false);
    tap();
    await flush();
    assert.equal(el.warning.hidden, true);
    assert.equal(calls.filter(c => c.op === 'input').length, 2);
    assert.ok(!calls.some(c => c.op === 'disconnect'));
  }
});

test('resize, viewport movement and zoom cancel a held browser press exactly once', async () => {
  const view = {};
  const viewport = {scale:1, addEventListener(k,fn) { view[k] = fn; }};
  const {claim, el, events, calls} = await browserViewer({viewport});
  await claim();
  const wheelZoom = () => el.stage.onwheel({ctrlKey:true, deltaY:-20, preventDefault(){}});
  for (const pointerType of ['mouse','touch']) {
    for (const change of [events.resize,view.resize,view.scroll,el.zoom.onclick,wheelZoom]) {
      const e = {...event(100,300),pointerType};
      const start = calls.length;
      el.stage.onpointerdown(e);
      el.stage.onpointermove({...e,clientX:150});
      change();
      el.stage.onpointerup(e);
      el.stage.onlostpointercapture(e);
      await flush();
      assert.deepEqual(calls.slice(start).map(c => [c.kind,c.phase,c.x]), [
        [pointerType,'down',150],[pointerType,'move',300],[pointerType,'cancel',300],
      ]);
    }
  }
});

test('transient owner status failure leaves reconnect available and refreshes consent first', async () => {
  const {api,claim,el,calls} = await browserViewer({status:{state:'disconnected',target:'browser',retry:true}});
  assert.equal(el.claim.hidden,false);
  assert.equal(el.recover.hidden,false);
  assert.match(el.notice.textContent,/reach the phone/);
  api.status = {state:'disconnected',target:'browser',page:'p1',origin:webFrame.origin};
  await claim();
  assert.deepEqual(calls.map(c => c.op),['status','status']);
  assert.equal(el.site.textContent,webFrame.origin);
  await claim();
  assert.equal(calls.find(c => c.op === 'claim').origin, webFrame.origin);
  assert.equal(el.viewer.hidden,false);
});

test('a retained tab selected on begin needs explicit origin confirmation before streaming', async () => {
  const {api,claim,el,calls} = await browserViewer({status:{state:'pending',target:'browser',page:'p1'},
    claim:{error:'confirm_origin'}});
  api.status = {state:'disconnected',target:'browser',page:'p1',origin:webFrame.origin};
  await claim();
  assert.deepEqual(calls.map(c => c.op),['status','claim','status']);
  assert.equal(el.site.textContent,webFrame.origin);
  assert.equal(el.viewer.hidden,true);
  api.claim = {target:'browser',session:'second'};
  await claim();
  assert.equal(calls.findLast(c => c.op === 'claim').origin,webFrame.origin);
  assert.deepEqual(calls.slice(-2).map(c => c.op), ['stream','tabs']);
});

test('a document change keeps queued wheels separate and a held pointer bound to its original frame', async () => {
  let ack;
  const {claim, el, calls, push, events} = await browserViewer({input:new Promise(r => { ack = r; })});
  await claim();
  const wheel = () => el.stage.onwheel({...event(100,300),deltaX:1,deltaY:2,preventDefault(){}});
  el.stage.onpointerdown({...event(100,300),pointerType:'touch'});
  wheel();
  push({...webFrame,id:2,document:10});
  await flush();
  wheel();
  events.resize();
  ack({ok:true});
  await flush();
  assert.deepEqual(calls.filter(c => c.op === 'input').map(c => [c.phase || c.kind,c.document]), [
    ['down',9],['wheel',9],['wheel',10],['cancel',9],
  ]);
});

test('a stale browser confirmation asks the owner to check the site again', async () => {
  const {claim, el, calls} = await browserViewer({claim: {error: 'stale_input'}});
  await claim();
  assert.equal(el.notice.textContent, JSON.parse(strings).take_browser_stale_input);
  assert.deepEqual(calls.map(c => c.op), ['status', 'claim']);
});

test('missing tabs and a changed origin have specific recovery messages', async () => {
  for (const [error, label] of [['page_not_found','take_browser_missing'], ['page_changed','take_browser_stale']]) {
    const {claim, el} = await browserViewer({claim:{error}});
    await claim();
    assert.equal(el.notice.textContent, JSON.parse(strings)[label]);
  }
});

test('a held key with a delayed ack leaves the viewer usable and sequences contiguous', async () => {
  let ack;
  const {claim, el, calls, events} = await browserViewer({input:new Promise(r => { ack = r; })});
  await claim();
  for (let i = 0; i < 450; i++) {
    events.keydown({key:'ArrowDown', repeat:i > 0, preventDefault(){}});
  }
  events.keydown({key:'Backspace', repeat:false, preventDefault(){}});
  for (let i = 0; i < 200; i++) events.keydown({key:'Backspace', repeat:true, preventDefault(){}});
  events.keydown({key:'Enter', preventDefault(){}});
  ack({ok:true});
  await flush();
  const inputs = calls.filter(c => c.op === 'input');
  assert.ok(inputs.length < 10);
  assert.equal(inputs.filter(c => c.key === 'backspace').length, 1);
  assert.equal(inputs.at(-1).key,'enter');
  assert.deepEqual(inputs.map(c => c.seq), inputs.map((_,i) => i+1));
  assert.equal(el.viewer.hidden,false);
  assert.ok(!calls.some(c => c.op === 'disconnect'));
});

test('eight separate arrow presses survive a slow acknowledgement', async () => {
  let ack;
  const {claim, el, calls, events} = await browserViewer({input:new Promise(r => { ack = r; })});
  await claim();
  for (let i = 0; i < 8; i++) events.keydown({key:'ArrowLeft', repeat:false, preventDefault(){}});
  ack({ok:true});
  await flush();
  const inputs = calls.filter(c => c.op === 'input');
  assert.deepEqual(inputs.map(c => c.key), Array(8).fill('left'));
  assert.deepEqual(inputs.map(c => c.seq), [1,2,3,4,5,6,7,8]);
  assert.equal(el.viewer.hidden,false);
  assert.ok(!calls.some(c => c.op === 'disconnect'));
});

test('a full key queue warns without disconnecting and still drains in order', async () => {
  let ack;
  const {claim, el, calls, events} = await browserViewer({input:new Promise(r => { ack = r; })});
  await claim();
  for (let i = 0; i < 122; i++) events.keydown({key:'ArrowLeft', repeat:false, preventDefault(){}});
  assert.equal(el.warning.textContent, JSON.parse(strings).take_input_failed);
  ack({ok:true});
  await flush();
  const inputs = calls.filter(c => c.op === 'input');
  assert.equal(inputs.length, 121); // One in flight and 120 waiting.
  assert.deepEqual(inputs.map(c => c.seq), inputs.map((_,i) => i+1));
  assert.equal(el.viewer.hidden,false);
  assert.ok(!calls.some(c => c.op === 'disconnect'));
});

test('browser backpressure drops a refused key without replaying or losing the viewer', async () => {
  for (const seq of [0,1]) {
    const {claim, el, calls, events, api} = await browserViewer({input:{error:'busy',seq}});
    await claim();
    events.keydown({key:'ArrowDown', preventDefault(){}});
    await flush();
    api.input = {ok:true};
    events.keydown({key:'Enter', preventDefault(){}});
    await flush();
    assert.equal(el.viewer.hidden,false);
    assert.deepEqual(calls.filter(c => c.op === 'input').map(c => [c.key,c.seq]), [['down',1],['enter',seq+1]]);
  }
});

test('tab controls show titles and limits, close the selection and normalize hosts', async () => {
  const {claim, el, calls, api, push} = await browserViewer();
  await claim();
  api.tabs = {tabs_version:2, tab_count:3, offset:0, tabs:[{label:'p1',title:'  Example  '},{label:'p2'},{label:'p3'}]};
  push({...webFrame,id:2,tabs_version:2,tab_count:3});
  await flush();
  assert.equal(el.tabs.children[0].textContent,'p1 · Example');
  assert.equal(el.newTab.disabled, false);
  api.tabs = {tabs_version:3, tab_count:500, offset:0, tabs:Array.from({length:200}, (_,i) => ({label:'p'+(i+1)}))};
  push({...webFrame,id:3,tabs_version:3,tab_count:500});
  await flush();
  assert.equal(el.tabs.children.length,200);
  assert.equal(el.tabRange.children.length,3);
  assert.equal(el.newTab.disabled,false);
  api.tabs = {...api.tabs,tabs_version:4,tab_count:10000};
  push({...webFrame,id:4,tabs_version:4,tab_count:10000});
  await flush();
  assert.ok(el.newTab.disabled);
  assert.match(el.newTab.title,/Close one/);
  api.tab = {...webFrame, version:1, tabs_version:4,tab_count:10000};
  await el.closeTab.onclick();
  assert.equal(calls.at(-1).tabOp,'close');
  el.address.value=' example.org ';
  await el.openTab.onsubmit({preventDefault(){}});
  assert.equal(calls.at(-1).url,'https://example.org');
});

test('sign out clears the owner view', async () => {
  const {el,calls} = await viewer();
  await el.signout.onclick();
  assert.equal(calls.at(-1).op,'signout');
  assert.equal(el.login.hidden,false);
  assert.equal(el.ready.hidden,true);
});

test('binary browser records remain independent of owner tab titles and paged inventory', async () => {
  for (const count of [6, 200, 10000]) {
    const rows = Array.from({length:count}, (_,i) => ({
      label:'p'+(i+1), opener:'p1', title:count === 6 ? '<'.repeat(512) : '한'.repeat(32),
    }));
    const header = {...webFrame, tab_count:count};
    const {claim, push, api, calls, el, draws} = await browserViewer({
      binary:true, frame:header, tabs:{tabs_version:1, tab_count:count, offset:0, tabs:rows.slice(0,200)},
    });
    await claim();
    assert.equal(el.tabs.children.length,Math.min(count,200));
    assert.equal(el.tabs.children[0].textContent,'p1 · '+rows[0].title.slice(0,32));
    assert.equal(el.tabRange.hidden,count <= 200);
    if (count === 10000) {
      assert.equal(el.tabRange.children.length,50);
      el.tabRange.value = '9800';
      api.tabs = {...api.tabs,offset:9800,tabs:rows.slice(9800)};
      await el.tabRange.onchange();
      assert.equal(calls.at(-1).offset,9800);
      assert.equal(el.tabs.children.at(-1).value,'p10000');
      assert.equal(el.tabs.children[0].value,'p1');
    }
    push({unchanged:true, seq:0, page:'p1', tabs_version:1, tab_count:count});
    push({...header,id:2,screenshot_id:'2'});
    await flush();
    assert.equal(draws.length,4); // Two JPEGs, each drawn to the buffer and then the screen.
    assert.equal(calls.filter(c => c.op === 'tabs').length,count === 10000 ? 2 : 1);
    assert.equal(el.viewer.hidden,false);
  }
});

test('a failed wake after closing a tab leaves owner controls live without permitting pixel input', async () => {
  const {claim, el, api, calls, push, tap} = await browserViewer({binary:true});
  await claim();
  api.tab = {version:1,page:'p2',tabs_version:2,tab_count:1};
  api.tabs = {tabs_version:2,tab_count:1,offset:0,tabs:[{label:'p2'}]};
  await el.closeTab.onclick();
  push({unchanged:true,seq:0,version:1,page:'p2',wake_failed:true,tabs_version:2,tab_count:1});
  await flush();
  assert.equal(el.tabs.value,'p2');
  for (const control of [el.giveBack, el.closeTab, el.tabs, el.reload]) assert.equal(control.disabled,false);
  assert.equal(el.screen.hidden,true);
  assert.equal(el.warning.hidden,false);
  tap();
  assert.ok(!calls.some(c => c.op === 'input'));
  await el.reload.onclick();
  assert.ok(calls.some(c => c.tabOp === 'reload' && c.page === 'p2'));
  el.giveBack.onclick();
  await el.return.onclick();
  assert.deepEqual(calls.at(-1), {op:'release',session:'web',page:'p2'});
});

test('a sleeping claim can switch tabs before any image and ignores late inventory reads', async () => {
  let finish;
  const {claim,el,api,calls} = await browserViewer({
    binary:true, frame:{unchanged:true, page:'p1', tabs_version:1, tab_count:2},
    tabs:new Promise(r => { finish = r; }),
  });
  await claim();
  assert.equal(el.giveBack.disabled,false);
  assert.equal(el.tabs.disabled,false);
  api.tab = {page:'p2',version:1,tabs_version:2,tab_count:2};
  api.tabs = {tabs_version:2,tab_count:2,offset:0,tabs:[{label:'p1'},{label:'p2'}]};
  el.tabs.value = 'p2';
  await el.tabs.onchange();
  finish({tabs_version:1,tab_count:1,offset:0,tabs:[{label:'p1'}]});
  await flush();
  assert.equal(el.tabs.value,'p2');
  assert.equal(el.tabs.children.length,2);
  assert.ok(!calls.some(c => c.op === 'disconnect'));
});

test('a site closing the selected tab cannot lose the next JPEG during a slow decode', async () => {
  const {claim, api, push, el, calls, tap} = await browserViewer({binary:true});
  await claim();
  let finish;
  api.decoding = new Promise(r => { finish = r; });
  api.tabs = {tabs_version:2,tab_count:1,offset:0,tabs:[{label:'p2'}]};
  push({...webFrame,id:2,screenshot_id:'2',page:'p2',document:10,tabs_version:2,tab_count:1});
  await flush();
  tap();
  assert.equal(el.screen.hidden,true);
  assert.ok(!calls.some(c => c.op === 'input'));
  push({unchanged:true,seq:0,page:'p2',tabs_version:2,tab_count:1});
  await flush();
  finish();
  await flush();
  assert.equal(el.screen.hidden,false);
  assert.equal(el.tabs.value,'p2');
  tap();
  await flush();
  assert.ok(calls.some(c => c.op === 'input' && c.page === 'p2' && c.document === 10));
});

// A decoder that shows each picture at once, or when a test says so.
function decoder() {
  const log = {configs: [], chunks: [], images: [], closed: 0, hold: false, behind: 0};
  log.show = () => {
    const {timestamp} = log.chunks.at(-1 - log.behind) || {};
    if (!timestamp) return;
    log.images.push(timestamp);
    log.output({timestamp, src: 'picture ' + timestamp, close() { log.freed = (log.freed || 0) + 1; }});
  };
  log.Decoder = class {
    constructor({output, error}) { log.output = output; log.error = error; }
    configure(config) { log.configs.push(config); log.configure?.(); }
    decode(chunk) { log.chunks.push(chunk); if (!log.hold) log.show(); }
    close() { log.closed++; }
  };
  return log;
}
const start = [0, 0, 0, 1];
const sps = [0x67, 0x42, 0xc0, 0x1f, 9], pps = [0x68, 0xce, 6];
const keyUnit = [...start, ...sps, ...start, ...pps, 0, ...start, 0x65, 1, 2, 3];
const deltaUnit = [...start, 0x41, 7, 8];
function videoRecord(units, extra = {}) {
  return binaryRecord({image_width: 900, image_height: 1800, screenshot_id: 'v1', seq: 0, video_cursor: 1,
    units: units.map(u => u.length), ...extra}, Buffer.from(units.flat()));
}
async function videoViewer(replies = {}) {
  const log = decoder();
  const v = await viewer(undefined, {binary: true, decoder: log.Decoder, ...replies});
  await v.claim();
  return {...v, log};
}

test('video is only offered by a browser that can decode it', async () => {
  const {calls} = await videoViewer();
  assert.equal(calls.find(c => c.op === 'stream').video, true);
  const old = await viewer(undefined, {binary: true});
  await old.claim();
  assert.equal('video' in old.calls.find(c => c.op === 'stream'), false);
});

test('video reaches the decoder in the MP4 form with its parameter sets in the configuration', async () => {
  const {bytes, log, el, tap, calls} = await videoViewer();
  bytes(videoRecord([keyUnit, deltaUnit], {key: true}));
  await flush();
  assert.equal(log.configs.length, 1);
  assert.equal(log.configs[0].codec, 'avc1.42c01f');
  assert.deepEqual([...log.configs[0].description], [1, 0x42, 0xc0, 0x1f, 255, 225, 0, 5, ...sps, 1, 0, 3, ...pps]);
  assert.deepEqual(log.chunks.map(c => c.type), ['key', 'delta']);
  assert.deepEqual([...log.chunks[0].data], [0, 0, 0, 4, 0x65, 1, 2, 3]);
  assert.deepEqual([...log.chunks[1].data], [0, 0, 0, 3, 0x41, 7, 8]);
  // Only the newest picture is drawn, and every one of them is freed.
  assert.equal(el.screen.src, 'picture 2');
  assert.equal(log.freed, 2);
  tap();
  assert.equal(calls.at(-1).screenshot_id, 'v1');
});

test('pictures from before a tap are decoded but not presented as its result', async () => {
  const {bytes, log, el, tap} = await videoViewer();
  bytes(videoRecord([keyUnit], {key: true}));
  await flush();
  tap();
  await flush();
  bytes(videoRecord([deltaUnit], {seq: 0, video_cursor: 2}));
  await flush();
  assert.equal(log.chunks.length, 2);
  assert.equal(el.screen.src, 'picture 1');
  bytes(videoRecord([], {seq: 1, unchanged: true, units: undefined, screenshot_id: 'v2', video_cursor: 2}));
  await flush();
  assert.equal(el.screen.src, 'picture 2');
});

test('a decoder that holds one picture back does not hold up the ones after it', async () => {
  const {bytes, log, el, tick} = await videoViewer();
  log.hold = true;
  bytes(videoRecord([keyUnit], {key: true}));
  await flush();
  await tick(500);
  for (let i = 2; i < 6; i++) {
    bytes(videoRecord([deltaUnit], {video_cursor: i}));
    await flush();
    log.show();
  }
  bytes(videoRecord([deltaUnit], {video_cursor: 6}));
  await flush();
  assert.equal(log.chunks.length, 6);
  assert.equal(el.screen.src, 'picture 5');
  assert.equal(el.viewer.hidden, false);
});

for (const [name, fail] of [
  ['a decoding error', log => log.error(new Error('broken'))],
  ['a picture without its base', (log, bytes) => { log.output = null; bytes(videoRecord([deltaUnit])); }],
]) {
  test(name + ' continues with JPEGs in the same session', async () => {
    const {bytes, log, el, calls, push} = await videoViewer();
    if (!log.output || name === 'a decoding error') {
      bytes(videoRecord([keyUnit], {key: true}));
      await flush();
    }
    fail(log, bytes);
    await flush();
    assert.equal(calls.filter(c => c.op === 'still').length, 1);
    assert.equal(el.screen.hidden, true);
    // Records already on their way build on the lost video.
    bytes(videoRecord([deltaUnit]));
    bytes(videoRecord([], {unchanged: true, units: undefined}));
    await flush();
    assert.equal(el.viewer.hidden, false);
    assert.equal(el.screen.hidden, true);
    push({...frame, seq: 0, screenshot_id: 'jpeg'});
    await flush();
    assert.equal(el.screen.hidden, false);
    assert.equal(calls.some(c => c.op === 'disconnect'), false);
  });
}

test('losing the screen closes the decoder', async () => {
  const {bytes, log, push} = await videoViewer();
  bytes(videoRecord([keyUnit], {key: true}));
  await flush();
  push({error: 'device_locked'});
  await flush();
  assert.equal(log.closed, 1);
});

async function watcher(replies = {}) {
  const log = decoder();
  const v = await viewer('', {binary: true, decoder: log.Decoder, status: {state: 'idle', video: true}, frame: {error: 'screenshot_failed'}, ...replies});
  const watch = async () => { v.el.watch.onclick(); await flush(); };
  return {...v, log, watch};
}

test('the page opens the screen first when it can, and control as before when it cannot', async () => {
  const offers = async replies => {
    const {el, calls} = await watcher(replies);
    return [!el.watch.hidden, !el.claim.hidden, calls[0].video];
  };
  assert.deepEqual(await offers(), [true, false, true]);
  // The owner may open an agent's invitation only to look.
  assert.deepEqual(await offers({status: {state: 'pending', client: 'Pickle', video: true}}), [true, false, true]);
  assert.deepEqual(await offers({status: {state: 'idle', video: false}}), [false, true, true]);
  assert.deepEqual(await offers({status: {state: 'disconnected', video: true}}), [false, true, true]);
  assert.deepEqual(await offers({status: {state: 'idle'}, decoder: undefined}), [false, true, undefined]);
});

test('watching shows the phone but sends nothing to it', async () => {
  const {bytes, el, tap, calls, tick, watch} = await watcher();
  await watch();
  bytes(videoRecord([keyUnit], {key: true, screenshot_id: 'watch'}));
  await flush();
  assert.equal(el.screen.src, 'picture 1');
  assert.equal(el.status.textContent, 'Watching');
  assert.equal(el.release['aria-label'], 'Stop watching');
  assert.ok(el.nav.classes.has('watching'));
  tap();
  el.home.onclick?.();
  el.draft.value = 'text';
  el.send.onclick();
  await tick(2000);
  assert.deepEqual(calls.map(c => c.op), ['status', 'spaces', 'watch']);
  el.release.onclick();
  await flush();
  assert.equal(el.confirm.open, undefined);
  assert.equal(el.viewer.hidden, true);
  assert.equal(el.watch.hidden, false);
  assert.deepEqual(calls.map(c => c.op), ['status', 'spaces', 'watch', 'status', 'spaces']);
});

test('taking over from watching asks the phone like any other claim', async () => {
  const {bytes, el, calls, watch} = await watcher({claim: {session: 'mine'}});
  await watch();
  bytes(videoRecord([keyUnit], {key: true, screenshot_id: 'watch'}));
  await flush();
  await el.takeOver.onclick();
  await flush();
  assert.deepEqual(calls.map(c => c.op), ['status', 'spaces', 'watch', 'claim', 'stream']);
  assert.equal(calls.at(-1).session, 'mine');
  assert.equal(el.nav.classes.has('watching'), false);
  assert.equal(el.viewer.hidden, false);
});

test('returning control goes back to watching on the same page', async () => {
  // Also after a lost connection, when the page opened on Reconnect.
  for (const state of ['idle', 'disconnected']) {
    const {bytes, el, calls, watch, claim} = await watcher({claim: {session: 'mine'}, status: {state, video: true}});
    if (state === 'idle') { await watch(); await el.takeOver.onclick(); }
    else await claim();
    await flush();
    calls.length = 0;
    el.release.onclick();
    assert.equal(el.confirm.open, true);
    await el.return.onclick();
    await flush();
    assert.deepEqual(calls.map(c => c.op), ['release', 'watch']);
    assert.equal(el.viewer.hidden, false);
    assert.equal(el.gate.hidden, true);
    assert.ok(el.nav.classes.has('watching'));
    bytes(videoRecord([keyUnit], {key: true, screenshot_id: 'watch'}));
    await flush();
    assert.equal(el.status.textContent, 'Watching');
    assert.equal(el.takeOver.disabled, false);
    assert.equal(el.release.disabled, false);
  }
});

test('a failed return never claims to be watching', async () => {
  const {el, calls, watch} = await watcher({claim: {session: 'mine'}, release: {error: 'unknown'}});
  await watch();
  await el.takeOver.onclick();
  await flush();
  el.release.onclick();
  await el.return.onclick();
  await flush();
  assert.equal(el.viewer.hidden, true);
  assert.equal(calls.filter(c => c.op === 'watch').length, 1);
});

for (const [error, message] of [
  ['owner_control', /Someone took control/], ['server_paused', /paused/i], ['busy', /Another viewer/],
]) {
  test('watching ends on ' + error + ', before or after it started', async () => {
    const running = await watcher();
    await running.watch();
    running.push({error});
    await flush();
    const refused = await watcher({watch: {error}});
    await refused.watch();
    for (const {el, calls} of [running, refused]) {
      assert.equal(el.viewer.hidden, true);
      assert.match(el.notice.textContent, message);
      assert.deepEqual(calls.map(c => c.op), ['status', 'spaces', 'watch']);
    }
  });
}

test('watching says what the phone needs and goes on by itself', async () => {
  const {bytes, push, el, watch} = await watcher();
  await watch();
  push({error: 'screenshot_consent'});
  await flush();
  assert.match(el.warning.textContent, /Smooth video/);
  assert.equal(el.viewer.hidden, false);
  bytes(videoRecord([keyUnit], {key: true, screenshot_id: 'watch'}));
  await flush();
  assert.equal(el.warning.hidden, true);
  assert.equal(el.screen.hidden, false);
});

test('a browser that fails to decode the video leads straight to control with pictures', async () => {
  for (const fail of [
    log => { log.configure = () => { throw new Error('NotSupportedError'); }; }, // Refused at once.
    log => { log.configure = () => log.error(new Error('NotSupportedError')); }, // The way Chrome says it.
    null, // It breaks later.
  ]) {
    const {bytes, log, el, calls, push, tap, watch, claim} = await watcher({claim: {session: 'mine'}});
    fail?.(log);
    await watch();
    bytes(videoRecord([keyUnit], {key: true, screenshot_id: 'watch'}));
    await flush();
    if (!fail) { log.error(new Error('broken')); await flush(); }
    assert.match(el.notice.textContent, /can’t play/);
    assert.equal(el.viewer.hidden, true);
    assert.equal(el.ready.hidden, false);
    assert.equal(el.claim.hidden, false);
    assert.equal(el.watch.hidden, true);
    await claim();
    assert.deepEqual(calls.map(c => c.op), ['status', 'spaces', 'watch', 'status', 'spaces', 'claim', 'stream']);
    assert.ok(calls.slice(3).every(c => !('video' in c)));
    push({...frame, seq: 0, screenshot_id: 'jpeg'});
    await flush();
    tap();
    assert.equal(calls.at(-1).screenshot_id, 'jpeg');
    // Nothing is left to go back to after returning control.
    await flush();
    el.release.onclick();
    await el.return.onclick();
    await flush();
    assert.equal(el.viewer.hidden, true);
    assert.equal(calls.filter(c => c.op === 'watch').length, 1);
  }
});

// Give every record its own number, as the phone does after a change.
const numbered = (id, units, extra) => videoRecord(units, {screenshot_id: 'v' + id, video_cursor: id, ...extra});
// No picture yet, so that the first one comes from the video.
const dark = {frame: {error: 'screenshot_failed'}};
const sent = calls => calls.filter(c => c.op === 'input').map(c => c.screenshot_id);

for (const behind of [0, 1, 2]) {
  test('a tap names the picture on the screen with a decoder ' + behind + ' behind', async () => {
    const {bytes, log, el, tap, calls, tick} = await videoViewer(dark);
    log.behind = behind;
    for (let i = 1; i <= 6; i++) {
      bytes(numbered(i, [i === 1 ? keyUnit : deltaUnit], i === 1 && {key: true}));
      await flush();
      await tick(500);
      if (i > behind) assert.equal(el.screen.src, 'picture ' + (i - behind));
      else assert.notEqual(el.screen.hidden, false);
    }
    tap();
    await flush();
    assert.deepEqual(sent(calls), ['v' + (6 - behind)]);
  });
}

test('nothing can be sent before the first picture is drawn', async () => {
  const {bytes, log, el, tap, calls, tick} = await videoViewer(dark);
  log.hold = true;
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  await tick(500);
  bytes(numbered(1, [], {unchanged: true, units: undefined}));
  await flush();
  tap();
  await flush();
  assert.deepEqual(sent(calls), []);
  assert.equal(el.viewer.hidden, false);
  assert.equal(calls.some(c => c.op === 'disconnect'), false);
  // It comes out late, and the next record finds it.
  log.show();
  bytes(numbered(1, [], {unchanged: true, units: undefined}));
  await flush();
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['v1']);
});

test('a number for a picture that is still in the decoder is not used', async () => {
  const {bytes, log, el, tap, calls, tick} = await videoViewer();
  log.behind = 1;
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  await tick(500);
  bytes(numbered(2, [deltaUnit]));
  await flush();
  // A fresh number for picture 2, while the screen still shows picture 1.
  bytes(numbered(9, [], {unchanged: true, units: undefined}));
  await flush();
  assert.equal(el.screen.src, 'picture 1');
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['v1']);
});

test('a record of several pictures only counts once its last one is drawn', async () => {
  const {bytes, log, el, tap, calls, tick} = await videoViewer();
  log.behind = 1;
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  await tick(500);
  bytes(numbered(2, [deltaUnit, deltaUnit]));
  await flush();
  assert.equal(el.screen.src, 'picture 2');
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['v1']);
});

test('repeats free a still screen from a decoder that is behind', async () => {
  const {bytes, log, el, tap, calls, tick} = await videoViewer();
  log.behind = 1;
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  await tick(500);
  bytes(numbered(2, [deltaUnit]));
  await flush();
  // The new picture and one repeat of it, then only repeats.
  bytes(numbered(3, [deltaUnit, deltaUnit], {repeats: 1}));
  await flush();
  assert.equal(el.screen.src, 'picture 3');
  bytes(numbered(4, [deltaUnit], {repeats: 1}));
  await flush();
  bytes(numbered(5, [], {unchanged: true, units: undefined}));
  await flush();
  assert.equal(el.screen.src, 'picture 4');
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['v5']);
});

test('a picture keeps its own size and result while the next ones are decoded', async () => {
  const {bytes, log, el, tap, calls, tick} = await videoViewer();
  log.behind = 1;
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  await tick(500);
  bytes(numbered(2, [deltaUnit]));
  await flush();
  tap();
  await flush();
  // The first record with the result is not on the screen yet.
  bytes(numbered(3, [deltaUnit], {seq: 1}));
  await flush();
  assert.equal(el.screen.src, 'picture 1');
  bytes(numbered(4, [deltaUnit], {seq: 1, image_width: 1800, image_height: 900}));
  await flush();
  assert.equal(el.screen.src, 'picture 3');
  assert.equal(el.screen.width, 900);
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['v1', 'v3']);
});

test('a decoder that stops without an error gives way to pictures', async () => {
  const {bytes, log, el, calls, tick, push} = await videoViewer();
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  log.hold = true;
  for (let i = 2; i <= 62 && !calls.some(c => c.op === 'still'); i++) {
    bytes(numbered(i, [deltaUnit]));
    await flush();
    await tick(500);
  }
  assert.equal(calls.filter(c => c.op === 'still').length, 1);
  push({...frame, seq: 0, screenshot_id: 'jpeg'});
  await flush();
  assert.equal(el.screen.hidden, false);
});

test('the phone can go on with pictures by itself', async () => {
  const {bytes, log, el, calls, push, tap} = await videoViewer();
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  push({...frame, seq: 0, screenshot_id: 'jpeg'});
  await flush();
  assert.equal(log.closed, 1);
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['jpeg']);
  bytes(numbered(1, [keyUnit], {key: true, seq: 1}));
  await flush();
  assert.equal(el.screen.src, 'picture 1');
});

test('switching spaces disconnects the first viewer without returning it', async () => {
  const {el, api, calls, claim} = await browserViewer({
    status: {state:'pending', target:'browser', client:'Pickle', space_id:'s1', name:'work', page:'p1'},
    claim: {session:'first', target:'browser', client:'Pickle', page:'p1'},
  });
  await claim();
  assert.equal(el.spaceBadge.textContent, 'work');
  api.status = {state:'idle'};
  api.spaces = {spaces:[{space_id:'personal',state:'idle'},{space_id:'s1',state:'owner_disconnected',name:'work'}]};
  await el.switchSpace.onclick();
  assert.equal(el.spaces.children[0].children[0].textContent, JSON.parse(strings).take_personal);
  assert.deepEqual(calls.slice(-3).map(c=>c.op), ['disconnect','status','spaces']);
  assert.equal(calls.find(c => c.op === 'disconnect').session, 'first');
  assert.ok(!calls.some(c => c.op === 'release' || c.op === 'end'));
});

test('switching spaces tolerates an already-disconnected viewer session', async () => {
  const {el, api, calls, claim} = await browserViewer({
    status: {state:'pending', target:'browser', client:'Pickle', space_id:'s1', name:'work', page:'p1'},
    claim: {session:'first', target:'browser', client:'Pickle', page:'p1'},
  });
  await claim();
  api.disconnect = {status: 409, body: {error_code: 'disconnected', error: 'Viewer already closed.'}};
  api.status = {state:'idle'};
  api.spaces = {spaces:[{space_id:'personal',state:'idle'},{space_id:'s1',state:'owner_disconnected',name:'work'}]};
  await el.switchSpace.onclick();
  assert.equal(el.spaces.children[0].children[0].textContent, JSON.parse(strings).take_personal);
  assert.deepEqual(calls.slice(-3).map(c=>c.op), ['disconnect','status','spaces']);
});

test('a dark phone offers Wake, which needs no frame and hides once pictures resume', async () => {
  const {claim, push, el, api, calls, tap} = await viewer();
  await claim();
  assert.equal(el.wake.hidden, true);
  push({error:'screen_off'});
  await flush();
  assert.equal(el.warning.textContent, JSON.parse(strings).take_screen_off);
  assert.equal(el.wake.hidden, false);
  assert.equal(el.wake.disabled, false);
  let answer;
  api.wake = new Promise(resolve => { answer = resolve; });
  const waking = el.wake.onclick();
  assert.deepEqual(calls.at(-1), {op:'wake', session:'first'});
  assert.equal(el.wake.disabled, true);
  assert.equal(el.release.disabled, true);
  assert.equal(el.return.disabled, true);
  assert.equal(el.status.textContent, JSON.parse(strings).take_waking);
  // A second press or Return while wake is in flight sends nothing.
  el.wake.onclick();
  await el.return.onclick();
  assert.equal(calls.filter(c => c.op === 'wake').length, 1);
  assert.equal(calls.filter(c => c.op === 'release').length, 0);
  answer({ok:true});
  await waking;
  assert.equal(el.release.disabled, false);
  assert.equal(el.return.disabled, false);
  push({...frame, seq:0});
  await flush();
  assert.equal(el.wake.hidden, true);
  assert.equal(el.screen.hidden, false);
  tap();
  assert.deepEqual(calls.filter(c => c.op === 'input').map(c => c.seq), [1]);
});

test('Wake is offered only for a lock screen that asks for no credential', async () => {
  const {claim, push, el} = await viewer();
  await claim();
  const text = JSON.parse(strings);
  for (const [record, offered, label] of [
    [{error:'device_locked', credential_required:false}, true, 'take_lock_screen'],
    [{error:'device_locked', credential_required:true}, false, 'take_locked'],
    [{error:'device_locked'}, false, 'take_locked'],
    [{error:'screenshot_failed', checking_lock:true}, false, ''],
    [{error:'blocked_app'}, false, 'take_guarded'],
  ]) {
    push({error:'screen_off'});
    push(record);
    await flush();
    assert.equal(el.wake.hidden, !offered, JSON.stringify(record));
    assert.equal(el.warning.textContent, label ? text[label] : el.warning.textContent);
    if (!label) assert.equal(el.warning.hidden, true);
  }
});

test('a refused wake explains why and keeps or withdraws the offer', async () => {
  const {claim, push, el, api, calls} = await viewer();
  await claim();
  const text = JSON.parse(strings);
  push({error:'screen_off'});
  await flush();
  api.wake = {error:'wake_failed'};
  await el.wake.onclick();
  assert.equal(el.warning.textContent, text.take_wake_failed);
  assert.equal(el.wake.hidden, false);
  assert.equal(el.wake.disabled, false);
  // Subsequent screen_off retries preserve the specific wake_failed notice.
  push({error:'screen_off'});
  await flush();
  assert.equal(el.warning.textContent, text.take_wake_failed);
  assert.equal(el.wake.hidden, false);
  api.wake = {error:'device_locked', credential_required:false};
  await el.wake.onclick();
  assert.equal(el.warning.textContent, text.take_lock_screen);
  assert.equal(el.wake.hidden, false);
  api.wake = {error:'device_locked', credential_required:true};
  await el.wake.onclick();
  assert.equal(el.warning.textContent, text.take_locked);
  assert.equal(el.wake.hidden, true);
  push({error:'screen_off'});
  await flush();
  api.wake = {error:'paused'};
  await el.wake.onclick();
  assert.match(el.notice.textContent, new RegExp(text.err_paused.slice(0, 12)));
  assert.equal(el.wake.hidden, true);
  assert.equal(calls.filter(c => c.op === 'wake').length, 4);
});

test('a slow wake keeps the direct path and the viewer open', async () => {
  const {open, send, el, api, timers, rtc, calls} = await peerViewer();
  await open();
  send({path:1, error:'screen_off'});
  await flush();
  assert.equal(el.wake.hidden, false);
  let answer;
  api.wake = new Promise(resolve => { answer = resolve; });
  const waking = el.wake.onclick();
  // Neither the 2.2 s direct-path fallback nor the 10 s watchdog may fire.
  assert.ok([...timers.values()].every(delay => delay !== 2200 && delay !== 10000));
  assert.equal(rtc.closed, undefined);
  answer({ok:true});
  await waking;
  assert.ok([...timers.values()].includes(2200));
  send({...frame, path:1, seq:0, screenshot_id:'woken', base64:'direct'});
  await flush();
  assert.equal(el.wake.hidden, true);
  assert.equal(calls.filter(c => c.op === 'relay').length, 0);
});

test('a late wake refusal never overwrites a frame that already arrived', async () => {
  const {claim, push, el, api} = await viewer();
  await claim();
  const text = JSON.parse(strings);
  push({error:'screen_off'});
  await flush();
  let answer;
  api.wake = new Promise(resolve => { answer = resolve; });
  const waking = el.wake.onclick();
  push({...frame, seq:0, screenshot_id:'fresh'});
  await flush();
  assert.equal(el.screen.hidden, false);
  assert.equal(el.wake.hidden, true);
  answer({error:'device_locked', credential_required:true});
  await waking;
  assert.equal(el.screen.hidden, false);
  assert.equal(el.status.textContent, text.take_live);
  assert.equal(el.warning.hidden, true);
  assert.equal(el.release.disabled, false);
});

test('the browser viewer never offers Wake', async () => {
  const {claim, push, el} = await browserViewer();
  await claim();
  push({error:'screen_off'});
  push({error:'device_locked', credential_required:false});
  await flush();
  assert.equal(el.wake.hidden, true);
});

test('watching never offers Wake and shows the watch screen-off notice', async () => {
  const {push, el, calls, watch} = await watcher();
  const text = JSON.parse(strings);
  await watch();
  push({error:'screen_off'});
  await flush();
  assert.equal(el.wake.hidden, true);
  assert.equal(el.warning.textContent, text.take_watch_screen_off);
  await el.wake.onclick();
  assert.equal(calls.filter(c => c.op === 'wake').length, 0);
  push({error:'device_locked', credential_required:false});
  await flush();
  assert.equal(el.wake.hidden, true);
  assert.equal(el.warning.textContent, text.take_locked);
});

test('smooth video hides Wake once pictures resume', async () => {
  const {bytes, push, el, api, calls} = await videoViewer(dark);
  push({error:'screen_off'});
  await flush();
  assert.equal(el.wake.hidden, false);
  api.wake = {ok:true};
  await el.wake.onclick();
  assert.deepEqual(calls.at(-1), {op:'wake', session:'first'});
  bytes(numbered(1, [keyUnit], {key:true}));
  await flush();
  assert.equal(el.wake.hidden, true);
  assert.equal(el.screen.hidden, false);
});
