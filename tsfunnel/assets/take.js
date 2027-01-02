const $ = id => document.getElementById(id);
const labels = JSON.parse(document.body.dataset.labels);
const setupOnly = location.hash === '#setup';
let consent, decision;
let request = setupOnly ? '' : new URLSearchParams(location.search).get('req') || location.hash.slice(1);
let live = null;
let visibilityEpoch = 0;

// Navigation holds the phone operation lock, so the stream can be silent
// for the entire RPC (25 s) plus the network round trip.
const tabTimeout = 30000;
async function post(path, data, keepalive = false) {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), path === 'api/tab' ? tabTimeout : 12000);
  try {
    const res = await fetch('/take/' + path, {
      method: 'POST', mode: 'same-origin', credentials: 'same-origin', cache: 'no-store',
      headers: {'Content-Type': 'application/json'}, body: JSON.stringify(data),
      signal: controller.signal, redirect: 'error', keepalive,
    });
    const body = await res.json();
    if (!res.ok || body.error) throw Object.assign(new Error(body.error || 'failed'),
      {seq:body.seq, version:body.version, credential:body.credential_required});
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
    case 'browser_unavailable': case 'space_lost': case 'page_closed': case 'page_not_found':
      return gate('retry', labels.take_browser_missing, true);
    case 'confirm_origin': return status();
    case 'stale_input': return gate('retry', labels.take_browser_stale_input, true);
    case 'page_changed': return gate('retry', labels.take_browser_stale, true);
    case 'busy': return gate('retry', labels.take_busy, true);
    case 'owner_control': return gate('retry', labels.take_watch_ended, true);
    default: return gate('retry', labels.take_offline, true);
  }
}

async function status(problem = '') {
  gate('', labels.take_connecting);
  try {
    const info = await post('api/status', {request, ...(playsVideo && {video:true})});
    if (info.paused) throw new Error('server_paused');
    if (info.state === 'active') throw new Error('busy');
    const reconnect = info.state === 'disconnected';
    const browser = info.target === 'browser';
    consent = info;
    const target = browser ? 'DroidPod Browser' + (info.page ? ' · ' + info.page : '') : labels.take_screen;
    $('spaceName').hidden = !browser;
    $('spaceName').textContent = $('spaceBadge').textContent = spaceName(info);
    $('spaces').hidden = true;
    $('site').hidden = !browser;
    $('site').textContent = info.origin || labels.take_browser_no_origin;
    $('chooseBrowser').hidden = info.state !== 'idle' || browser;
    // The phone screen opens for watching, and control is one tap away there.
    const watchable = playsVideo && info.video && !reconnect;
    $('watch').hidden = !watchable;
    $('recover').hidden = !browser || !reconnect;
    $('decline').hidden = !browser || reconnect;
    $('claim').hidden = watchable || browser && !!info.lost;
    $('back').hidden = $('send').hidden = browser;
    $('privacy').textContent = browser ? labels.take_browser_privacy.replace('%s', () => target) + (info.client ? ' ' + labels.take_browser_confirm : '') : (watchable ? labels.take_watch_privacy + ' ' : '') + labels.take_privacy;
    if (!setupOnly) $('heading').textContent = watchable ? labels.take_screen : labels.take_claim;
    $('home').hidden = $('recents').hidden = browser;
    $('screen').setAttribute('aria-label', target);
    $('textPrompt').textContent = browser ? labels.take_browser_text : labels.take_text;
    $('check').textContent = browser ? labels.take_browser_confirm : labels.take_confirm;
    $('request').hidden = !info.client;
    $('client').textContent = info.client || '';
    $('claim').textContent = reconnect ? labels.take_reconnect : labels.take_claim;
    $('setup').open = setupOnly;
    gate('ready', info.retry ? labels.take_offline : info.lost ? labels.take_browser_missing : reconnect ? reconnectNotice({browser}) : problem, !!problem);
    if (!request && !setupOnly && !browser) {
      // A browser-only failure must leave the phone option usable.
      try { await showSpaces(); } catch (err) {
        if (err.message === 'unauthorized') throw err;
      }
    }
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
  const data = new Uint8Array(value);
  for (let i = 0; i < data.length; i += 8192) bytes += String.fromCharCode(...data.subarray(i, i + 8192));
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
  if (!open && live?.browser && !live.ending) flushDraft();
  $('editor').hidden = !open;
  fitEditor();
  $('keyboard').setAttribute('aria-expanded', String(open));
  if (open) $('draft').focus({preventScroll:true});
  else clearDraft();
}

// Invalidate queued patches and decodes on a guard error or path change.
// The first frame on a new path must be a complete JPEG.
function resetFrames(v) {
  closeVideo(v);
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
  v.queue = [];
  $('address').value = '';
  $('openTab').hidden = true;
  $('origin').textContent = '';
  $('tabs').replaceChildren();
  $('tabRange').hidden = true;
  v.controller.abort();
  closePeer(v);
  clearTimeout(v.timer);
  offerWake(null);
  closeFiles(v);
  closeSite(v);
  stopSound(v);
  $('mediaBar').hidden = true;
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
  if ($('confirm').open) $('confirm').close();
  clearScreen(v);
  setEditor(false);
}

// The phone sends H.264 when its owner allowed screen capture. Every other
// phone, screen or browser uses JPEGs, so losing the decoder is never fatal.
// A decoder that failed once is not tried again until the page is reloaded.
let playsVideo = typeof VideoDecoder === 'function' && typeof EncodedVideoChunk === 'function';

function closeVideo(v) {
  const video = v.video;
  v.video = null;
  if (!video) return;
  video.finish?.();
  video.image?.close();
  try { video.decoder.close(); } catch { /* It closes itself on an error. */ }
}

// Go back to JPEGs for this session. Records already on their way still
// build on the video, so skip everything up to the first complete image.
function stillsOnly(v, broken) {
  if (live !== v || v.ending || v.stills) return;
  if (broken) playsVideo = false;
  if (v.watch) {
    // Only video can be watched. Offer control, which works with pictures.
    stop(v);
    return status(labels.take_watch_failed);
  }
  v.stills = 'waiting';
  v.frame = null;
  clearScreen(v);
  controls();
  $('status').textContent = labels.take_connecting;
  post('api/still', {session:v.session}).catch(() => {
    if (!v.ending) disconnect(v, reconnectNotice(v));
  });
}

// NAL units of an Annex B access unit, without start codes or padding.
function nalUnits(data) {
  const units = [];
  let start = -1;
  for (let i = 0; i <= data.length; i++) {
    const end = i === data.length;
    if (!end && (data[i] !== 1 || i < 2 || data[i - 1] || data[i - 2])) continue;
    let stop = end ? i : i - 2;
    while (stop > start && !data[stop - 1]) stop--;
    if (start >= 0 && stop > start) units.push(data.subarray(start, stop));
    start = i + 1;
  }
  return units;
}

// Safari decodes the length-prefixed form of MP4 files most reliably. Its
// parameter sets travel once, in the configuration (ISO/IEC 14496-15).
function avcConfig(sps, pps) {
  const size = data => [data.length >> 8, data.length & 255];
  const hex = n => n.toString(16).padStart(2, '0');
  return {
    codec: 'avc1.' + hex(sps[1]) + hex(sps[2]) + hex(sps[3]), optimizeForLatency: true,
    description: new Uint8Array([1, sps[1], sps[2], sps[3], 255, 225, ...size(sps), ...sps, 1, ...size(pps), ...pps]),
  };
}

function openVideo(v, sps, pps) {
  closeVideo(v);
  const video = v.video = {time:0, shown:0, records:[]};
  video.decoder = new VideoDecoder({
    output(image) {
      if (v.video !== video) return image.close();
      video.image?.close();
      video.image = image;
      video.shown = image.timestamp;
      if (video.shown >= video.time) video.finish?.();
    },
    error() { if (v.video === video) stillsOnly(v, true); },
  });
  video.decoder.configure(avcConfig(sps, pps));
}

// Decode every picture of a record, and wait for the last one to come out.
async function decodeVideo(v, frame) {
  let offset = 0;
  for (const size of frame.units) {
    const parts = nalUnits(frame.jpeg.subarray(offset, offset += size));
    const find = type => parts.find(n => (n[0] & 31) === type);
    const picture = parts.filter(n => (n[0] & 31) >= 1 && (n[0] & 31) <= 5);
    const key = picture.some(n => (n[0] & 31) === 5);
    if (key && find(7) && find(8)) openVideo(v, find(7), find(8));
    if (!v.video) throw new Error('unsupported');
    const data = new Uint8Array(picture.reduce((n, unit) => n + unit.length + 4, 0));
    let at = 0;
    for (const unit of picture) {
      new DataView(data.buffer).setUint32(at, unit.length);
      data.set(unit, at + 4);
      at += unit.length + 4;
    }
    v.video.decoder.decode(new EncodedVideoChunk({type:key ? 'key' : 'delta', timestamp:++v.video.time, data}));
  }
  const video = v.video;
  // A picture and its repeats look the same. This record describes them all.
  const repeats = frame.repeats || 0;
  const from = repeats < frame.units.length ? video.time - repeats :
    video.records.at(-1)?.from ?? video.time - repeats + 1;
  video.records.push({from, frame});
  // Some decoders release a picture only when the next one goes in. Notice
  // that once, then draw what is there instead of waiting for every picture.
  if (video.shown < video.time && !video.late) {
    let timer;
    await new Promise(resolve => {
      video.finish = resolve;
      timer = setTimeout(() => { video.late = true; resolve(); }, 500);
    });
    clearTimeout(timer);
    video.finish = null;
  }
  // Seconds of video without a new picture: this browser cannot show it.
  if (v.video === video && video.time - video.shown > 60) throw new Error('unsupported');
}

// A decoder can be behind the records. An input must name the picture that the
// owner sees, so find the newest record that is not about a later one. The
// phone refuses an older number once the screen has changed since.
function shownRecord(video) {
  const {records, drawn} = video;
  while (records.length > 1 && records[1].from <= drawn) records.shift();
  return records.length && records[0].from <= drawn ? records[0].frame : null;
}

function reconnectNotice({browser, watch}) {
  return watch ? labels.take_offline : browser ? labels.take_browser_check : labels.take_check;
}

function disconnect(v, message) {
  if (live !== v) return;
  stop(v);
  gate('retry', message, true);
  if (v.watch) return;
  // Losing this request is safe: the server freezes on heartbeat timeout.
  post('api/disconnect', {session: v.session}, true).catch(() => {});
}

// Between watching and control the page stays where it is, without a picture.
function switching(v) {
  if (v.watch) stop(v);
  offerWake(null);
  $('takeOver').disabled = $('release').disabled = true;
  $('status').textContent = labels.take_connecting;
}

async function claim() {
  if (consent?.retry) return status();
  const epoch = visibilityEpoch;
  if (live?.watch) switching(live);
  else gate('', labels.take_connecting);
  try {
    const {session, client, stun, target, page} = await post('api/claim', {request, target:consent?.target, origin:consent?.origin});
    const browser = target === 'browser' || consent?.target === 'browser';
    live = {session, stun, browser, page: page || consent?.page, queue: [], version:0, seq: 0, controller: new AbortController(), sending: 0, frame: null, path: 0};
    resetFrames(live);
    if (document.hidden || epoch !== visibilityEpoch) return disconnect(live, reconnectNotice(live));
    $('gate').hidden = true;
    $('viewer').hidden = false;
    $('warning').hidden = true;
    offerWake(null);
    $('release').disabled = false;
    $('browserBar').hidden = !browser;
    $('nav').classList.remove('watching');
    $('release').hidden = browser;
    $('giveBack').hidden = !client;
    $('openTab').hidden = true;
    $('origin').textContent = consent?.origin || labels.take_browser_no_origin;
    $('connection').textContent = labels.take_connecting;
    const action = client ? labels.take_return.replace('%s', () => client) : labels.take_end;
    $('giveBack').textContent = action;
    $('releaseLabel').textContent = labels.take_return_short;
    $('release').setAttribute('aria-label', action);
    $('release').title = $('return').textContent = action;
    $('status').textContent = labels.take_connecting;
    controls();
    stream(live);
  } catch (err) {
    gateError(err);
  }
}

// See the phone while agents keep it. The page has nothing to end or return:
// closing the stream is all there is to it.
function watch() {
  live = {watch: true, queue: [], version:0, seq: 0, controller: new AbortController(), sending: 0, frame: null, path: 0};
  resetFrames(live);
  $('gate').hidden = true;
  $('viewer').hidden = false;
  $('warning').hidden = true;
  offerWake(null);
  $('browserBar').hidden = true;
  $('release').hidden = false;
  $('nav').classList.add('watching');
  $('takeOver').disabled = false;
  $('releaseLabel').textContent = labels.take_end_short;
  $('release').setAttribute('aria-label', labels.take_watch_stop);
  $('release').title = labels.take_watch_stop;
  $('status').textContent = labels.take_connecting;
  controls();
  stream(live);
}

function stopWatching() {
  stop(live);
  return status();
}

async function release() {
  if (decision === 'recover' || decision === 'decline') {
    $('confirm').close();
    gate('', labels.take_connecting);
    try {
      await post('api/' + (decision === 'recover' ? 'end' : 'decline'), {request});
      history.replaceState(null, '', '/take');
      request = '';
      gate('direct', decision === 'recover' ? labels.take_browser_ended : labels.take_browser_declined);
    } catch (err) { gateError(err); }
    return;
  }
  const v = live;
  if (!v || v.sending || v.waking) return;
  v.ending = true;
  v.sending = 1;
  clearTimeout(v.timer);
  controls();
  clearScreen();
  setEditor(false);
  // Keep the stream open until the phone acknowledges the explicit return.
  closeFiles(v);
  closeSite(v);
  stopSound(v);
  $('mediaBar').hidden = true;
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
  if ($('confirm').open) $('confirm').close();
  const watching = consent?.video && playsVideo && !v.browser;
  if (watching) switching(v);
  else gate('', labels.take_connecting);
  try {
    await post(decision === 'end' ? 'api/end' : 'api/release',
      {session: v.session, page: decision === 'end' ? undefined : v.page});
    if (live !== v) return;
    stop(v);
    history.replaceState(null, '', '/take');
    request = '';
    if (watching) return watch();
    gate('direct', decision === 'end' ? labels.take_browser_ended : labels.take_ended);
  } catch {
    if (live !== v) return;
    stop(v);
    gate('retry', labels.take_unknown, true);
    post('api/disconnect', {session: v.session}, true).catch(() => {});
  }
}

// Only a phone turn can wake the display. Android opens a lock screen that
// asks for nothing; a PIN, pattern or password stays on the phone.
function offerWake(v, show = false) {
  $('wake').hidden = !v || v.browser || v.watch || v.ending || !show;
  $('wake').disabled = !!v?.waking;
}

function lockNotice(err) {
  return err.credential === false ? labels.take_lock_screen : labels.take_locked;
}

async function wake() {
  const v = live;
  if (!v || v.browser || v.watch || v.ending || v.waking || v.frame) return;
  v.waking = true;
  v.wakeFailed = false;
  offerWake(v, true);
  controls();
  $('status').textContent = labels.take_waking;
  warn('');
  // The phone holds its capture lock while it wakes and opens the lock
  // screen, so neither path carries a record until it answers.
  watchdog(v);
  if (v.peer?.open) v.peer.expectFrame();
  try {
    await post('api/wake', {session: v.session});
    // The stream captures at once. Its first frame hides the button.
    if (live === v && !v.frame) $('status').textContent = labels.take_connecting;
  } catch (err) {
    if (live !== v || v.frame) return;
    $('status').textContent = labels.take_connecting;
    switch (err.message) {
      case 'wake_failed':
        v.wakeFailed = true;
        warn(labels.take_wake_failed);
        break;
      case 'screen_off': warn(labels.take_screen_off); break;
      case 'device_locked':
        warn(lockNotice(err));
        if (err.credential !== false) offerWake(v);
        break;
      case 'busy': case 'bridge_timeout': case 'bridge_interrupted': case 'internal_error':
        warn(labels.take_unavailable); break;
      default:
        v.waking = false;
        controls();
        return failure(v, err, false);
    }
  } finally {
    if (live === v && v.waking) {
      v.waking = false;
      offerWake(v, !v.frame && !$('wake').hidden);
      controls();
      watchdog(v);
      if (v.peer?.open) v.peer.expectFrame();
    }
  }
}

function warn(text) {
  const warning = $('warning');
  if (warning.textContent !== text) warning.textContent = text;
  warning.hidden = !text;
}

const maxBrowserTabs = 10_000;

function controls() {
  const ready = live && live.frame && !live.sending && !live.tapOnly;
  document.querySelectorAll('[data-action], #keyboard, #zoom, #send').forEach(b => b.disabled = !ready);
  if (live?.browser) {
    // These commands name a tab, not pixels. A slow or failed wake must
    // never strand the owner waiting for an image before changing tabs.
    const busy = !!live.sending || live.ending || live.changing;
    $('giveBack').disabled = $('closeTab').disabled = $('reload').disabled = !!busy || !live.page;
    $('endTask').disabled = $('tabs').disabled = !!busy;
    $('tabRange').disabled = !!busy || !!live.inventoryRead;
    $('webBack').disabled = !ready;
    $('newTab').disabled = live.sending || live.tabCount >= maxBrowserTabs;
    $('newTab').title = live.tabCount >= maxBrowserTabs ? labels.take_browser_limit : labels.take_browser_open;
    $('zoom').disabled = $('keyboard').disabled = !live.frame;
  }
  const holdRelease = !!(live?.sending || live?.waking);
  $('release').disabled = holdRelease;
  $('return').disabled = holdRelease;
}

function failure(v, err, input, checkingLock = false) {
  if (live !== v) return;
  if (!input) {
    if (err.message !== 'screen_off') v.wakeFailed = false;
    offerWake(v, !checkingLock && (err.message === 'screen_off' ||
      err.message === 'device_locked' && err.credential === false));
  }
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
  if (v.watch && ['owner_control', 'busy', 'unauthorized'].includes(err.message)) {
    stop(v);
    return gateError(err);
  }
  switch (err.message) {
    case 'server_paused': case 'paused':
      return disconnect(v, labels.err_paused);
    case 'disconnected': case 'owner_control': case 'unauthorized':
      return disconnect(v, reconnectNotice(v));
    case 'no_focused_field': case 'node_disabled': case 'not_editable': case 'set_text_failed':
    case 'busy': case 'blocked_notification': case 'blocked_app': case 'protected_ui': case 'screenshot_consent': case 'screen_off': case 'device_locked': case 'black_screen':
    case 'accessibility_disabled': case 'screenshot_failed': case 'stale_screenshot': case 'invalid_args':
      v.frame = null;
      clearScreen();
      setEditor(false);
      $('status').textContent = labels.take_connecting;
      warn(checkingLock ? '' : input ? labels.take_input_failed : ({
        blocked_app: labels.take_guarded,
        blocked_notification: labels.take_notification,
        protected_ui: labels.take_capture_consent,
        screenshot_consent: v.watch ? labels.take_watch_off : labels.take_capture_consent,
        black_screen: labels.take_watch_black,
        screen_off: v.watch ? labels.take_watch_screen_off : v.wakeFailed ? labels.take_wake_failed : labels.take_screen_off,
        device_locked: v.watch ? labels.take_locked : lockNotice(err),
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
    if (!v.ending) disconnect(v, reconnectNotice(v));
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
    const expectFrame = p.expectFrame = () => {
      clearTimeout(p.timer);
      p.timer = setTimeout(fallback, v.changing || v.waking ? tabTimeout : 2200);
    };
    const parse = (v.binary ? binaryRecords : records)(record => {
      if (!active()) return;
      if ('ack' in record) {
        const finish = p.acks.get(record.ack);
        if (!finish) throw new Error('unknown');
        finish(record.error, record.seq);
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
    function finish(error, seq) {
      clearTimeout(timer);
      p.acks.delete(message.seq);
      if (error) reject(Object.assign(new Error(error), {seq}));
      else resolve();
    }
    p.acks.set(message.seq, finish);
    try { p.channel.send(JSON.stringify(message)); }
    catch { finish('unknown'); }
  });
}

function watchdog(v) {
  clearTimeout(v.timer);
  v.timer = setTimeout(() => disconnect(v, v.sending ? labels.take_unknown : labels.take_offline), v.changing || v.waking ? tabTimeout : 10000);
}

// Only a browser receiving current frames can renew the viewer. Acks
// bypass image decoding and never renew the watchdog on their own.
function receive(v, frame, queued = false) {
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
  if (v.stills === 'waiting' && !frame.error) {
    if (frame.units || frame.unchanged || frame.patch_height) return;
    v.stills = 'on';
  }
  if (!v.watch && performance.now() - v.heartbeat >= 4000 && !v.beating) {
    v.heartbeat = performance.now();
    v.beating = true;
    post('api/heartbeat', {session:v.session}).catch(() => {
      if (!v.ending) disconnect(v, reconnectNotice(v));
    }).finally(() => { v.beating = false; });
  }
  if (frame.error) {
    const transient = frame.error === 'screenshot_failed';
    const code = transient && frame.switching ? 'stale_screenshot' : frame.error;
    failure(v, Object.assign(new Error(code), {credential: frame.credential_required}), false,
      transient && frame.checking_lock);
    controls();
    return;
  }
  if (v.browser) {
    if ((frame.version ?? 0) < v.version) return;
    if (v.changing) { if (!frame.unchanged) v.next = frame; return; }
    if (!frame.unchanged && (!Number.isSafeInteger(frame.id) || !frame.page ||
        !Number.isSafeInteger(frame.document))) throw new Error('invalid_frame');
    // Publish a selection before decoding. An idle record can arrive while
    // the only image of a new page is still being decoded.
    if ((frame.tabs_version || frame.page) && frame.page !== v.page) {
      v.frame = null;
      v.queue = [];
      clearDraft();
      discardGestures();
      clearScreen(v);
      setEditor(false);
      v.page = frame.page;
      $('origin').textContent = frame.origin || labels.take_browser_no_origin;
      $('connection').textContent = labels.take_connecting;
    }
    showTabs(v, frame);
    if (!queued) {
      playSound(v, frame);
      showFiles(v, frame);
      showSite(v, frame);
    }
    if (frame.unchanged) {
      if (frame.wake_failed) warn(labels.take_browser_navigation_failed);
      return;
    }
    // Browser pictures are independent. Keep at most one outstanding
    // decode and the newest replacement, without accumulating pixels.
    if (v.render.pending) { v.render.next = frame; return; }
  }
  const render = v.render;
  if (++render.pending > (frame.units ? 60 : 8)) throw new Error('invalid_frame');
  render.tail = render.tail.then(async () => {
    if (render !== v.render || live !== v || v.ending) return;
    await showFrame(v, frame, render);
    if (render !== v.render || live !== v || v.ending) return;
    render.pending--;
    if (render.next) {
      const next = render.next;
      render.next = null;
      return receive(v, next, true);
    }
    if (path === 1) {
      v.peer.ready = true;
    } else if (!path && !v.attempted && !v.watch) {
      v.attempted = true;
      connectPeer(v);
    }
  }).catch(() => {
    if (render === v.render && !v.ending) disconnect(v, v.sending ? labels.take_unknown : reconnectNotice(v));
  });
}

async function stream(v) {
  const {signal} = v.controller;
  v.heartbeat = performance.now();
  try {
    watchdog(v);
    const res = await fetch('/take/api/' + (v.watch ? 'watch' : 'stream'), {
      method: 'POST', mode: 'same-origin', credentials: 'same-origin', cache: 'no-store',
      headers: {'Content-Type': 'application/json'}, body: JSON.stringify({session:v.session, binary:true, ...(playsVideo && {video:true})}),
      signal, redirect: 'error',
    });
    if (!res.ok) {
      const err = new Error((await res.json()).error);
      return v.watch && live === v ? failure(v, err) : Promise.reject(err);
    }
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
    if (live === v && !v.ending) disconnect(v, v.sending ? labels.take_unknown : reconnectNotice(v));
  }
}

function drawBuffer(v, w, h, image, ...area) {
  if (!v.buffer) v.buffer = document.createElement('canvas');
  if (v.buffer.width !== w || v.buffer.height !== h) {
    v.buffer.width = w;
    v.buffer.height = h;
  }
  v.buffer.getContext('2d').drawImage(image, ...area);
  v.dirty = true;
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
  if (frame.video_cursor) return showVideo(v, frame, render);
  closeVideo(v);
  if ((rows || frame.unchanged) && (!v.buffer || v.buffer.width !== w || v.buffer.height !== h)) {
    throw new Error('invalid_frame');
  }
  if (!frame.unchanged) {
    const image = new Image();
    try {
      const type = frame.mime_type === 'image/png' ? 'image/png' : 'image/jpeg';
      if (v.binary) render.url = URL.createObjectURL(new Blob([frame.jpeg], {type}));
      image.src = render.url || 'data:' + type + ';base64,' + frame.base64;
      await image.decode();
    } finally {
      if (render.url && render === v.render) URL.revokeObjectURL(render.url);
      render.url = null;
    }
    if (live !== v || v.ending || render !== v.render) return;
    if (v.browser && v.frame && render.next && performance.now() - v.painted < 200) return;
    if (image.naturalWidth !== cols || image.naturalHeight !== (rows || h)) {
      throw new Error('invalid_frame');
    }
    drawBuffer(v, w, h, image, x, y);
  }
  present(v, frame);
}

async function showVideo(v, frame, render) {
  if (frame.unchanged) {
    const last = v.video?.records.at(-1);
    if (!last) return stillsOnly(v);
    last.frame = frame; // A new number for the same picture.
  } else {
    try {
      await decodeVideo(v, frame);
    } catch {
      return stillsOnly(v, !!v.video); // Without a decoder, only its first picture was missing.
    }
    if (live !== v || v.ending || render !== v.render) return;
  }
  const video = v.video;
  if (!video) return;
  const image = video.image;
  video.image = null;
  if (image) video.drawn = image.timestamp;
  const shown = shownRecord(video);
  if (image) {
    const {image_width: w, image_height: h} = shown || frame;
    drawBuffer(v, w, h, image, 0, 0, w, h);
    image.close();
  }
  if (shown) present(v, shown);
}

// Put the buffer on the screen, and let inputs name what it shows.
function present(v, frame) {
  const {image_width: w, image_height: h} = frame;
  if (frame.seq < v.seq && !v.browser) return;
  if (v.browser) {
    // A history update can change the document counter while the field
    // stays focused. Android decides whether queued input is still valid.
    v.painted = performance.now();
    v.document = frame.document;
    $('origin').textContent = frame.origin || labels.take_browser_no_origin;
    $('connection').textContent = labels.take_live;
  }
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
  // Without a picture number no gesture or button can send anything.
  v.frame = v.watch ? null : frame.screenshot_id;
  v.displayed = frame.seq;
  v.tapOnly = false;
  v.wakeFailed = false;
  $('status').textContent = v.watch ? labels.take_watching : labels.take_live;
  warn(v.tabWarning || '');
  offerWake(v);
  controls();
}

async function input(action, screenshot_id = live?.frame) {
  const v = live;
  if (v?.browser) return;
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
    if (err.message === 'busy' || err.message === 'stale_input') disconnect(v, reconnectNotice(v));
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

function cancelPress() {
  if (gesture?.kind) pointer(gesture, 'cancel', gesture.event);
  pointers.clear();
  gesture = null;
}

function resetGestures() {
  cancelPress();
  transform(1, 0, 0);
}

// Never forward a cancellation to a different page or after stale_input.
function discardGestures() {
  gesture = null;
  resetGestures();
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
stage.oncontextmenu = e => {
  e.preventDefault();
  if (!live?.browser || !live.frame || e.pointerType === 'touch') return;
  const rect = $('screen').getBoundingClientRect();
  if (e.clientX >= rect.left && e.clientX < rect.right && e.clientY >= rect.top && e.clientY < rect.bottom) {
    webInput('context', point(rect, e));
  }
};
stage.onpointerdown = e => {
  if (!live?.frame || live.ending || (!live.browser && live.sending && !live.tapping) || e.button !== 0) return;
  stage.setPointerCapture(e.pointerId);
  pointers.set(e.pointerId, e);
  if (pointers.size >= 2) {
    if (gesture?.kind) pointer(gesture, 'cancel', gesture.event);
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
  if (live.browser) {
    gesture.kind = e.pointerType === 'mouse' ? 'mouse' : 'touch';
    gesture.document = live.document;
    pointer(gesture, 'down', e);
  }
};
stage.onpointermove = e => {
  if (!pointers.has(e.pointerId)) return;
  pointers.set(e.pointerId, e);
  if (gesture?.kind) {
    gesture.event = e;
    pointer(gesture, 'move', e);
  }
  if (gesture?.pan) {
    transform(zoom, gesture.dx + e.clientX - gesture.pan.clientX, gesture.dy + e.clientY - gesture.pan.clientY);
  } else if (pointers.size === 2 && gesture?.pinch) {
    const pos = pinch(), old = gesture.pinch;
    transform(gesture.zoom * pos.span / old.span, gesture.dx + pos.x - old.x, gesture.dy + pos.y - old.y);
  }
};
stage.onpointercancel = stage.onlostpointercapture = e => {
  if (pointers.delete(e.pointerId)) {
    if (gesture?.kind) pointer(gesture, 'cancel', gesture.event);
    gesture = null;
  }
};
stage.onpointerup = e => {
  if (!pointers.delete(e.pointerId)) return;
  const g = gesture;
  gesture = null;
  if (!g?.event || pointers.size || !live?.frame) return;
  if (g.kind) return pointer(g, 'up', e);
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
$('watch').onclick = watch;
$('takeOver').onclick = claim;
$('signout').onclick = async () => {
  $('signout').disabled = true;
  try {
    await post('api/signout', {});
    consent = null;
    gate('login', '');
  } catch (err) {
    gateError(err);
  } finally {
    $('signout').disabled = false;
  }
};
$('release').onclick = $('giveBack').onclick = () => live?.watch ? stopWatching() : confirmDecision('release');
$('endTask').onclick = () => confirmDecision('end');
$('recover').onclick = () => confirmDecision('recover');
$('decline').onclick = () => confirmDecision('decline');
function spaceName(space) {
  return space.space_id === 'personal' ? labels.take_personal : space.name || space.space_id || '';
}

async function showSpaces() {
  const menu = $('spaces');
  const {spaces = [], available = true} = await post('api/spaces', {});
  if (live || request) return;
  const states = {idle:labels.take_space_ready, ready:labels.take_space_ready,
    waiting_for_owner:labels.take_space_waiting, owner_active:labels.take_space_held,
    owner_disconnected:labels.take_space_held, owner_tabs:labels.take_space_retained};
  menu.replaceChildren(...spaces.map(space => {
    const row = document.createElement('button');
    const title = document.createElement('bdi');
    title.textContent = [space.client, spaceName(space)].filter(Boolean).join(' · ');
    const detail = document.createElement('small');
    detail.textContent = [states[space.state], space.tab_count, space.origin].filter(v => v || v === 0).join(' · ');
    row.replaceChildren(title, detail);
    row.disabled = !available || space.local || space.state === 'owner_active';
    row.onclick = () => chooseSpace(space.space_id);
    return row;
  }));
  menu.hidden = !spaces.length;
}

async function chooseSpace(space_id) {
  gate('', labels.take_connecting);
  try {
    const pending = await post('api/browser', {space_id});
    request = pending.request;
    history.replaceState(null, '', '/take?req=' + encodeURIComponent(request));
    await status();
  } catch (err) { gateError(err); }
}

$('chooseBrowser').onclick = () => showSpaces().catch(gateError);
$('switchSpace').onclick = async () => {
  const v = live;
  if (!v?.browser || v.sending || v.changing || v.ending) return;
  v.ending = true;
  gate('', labels.take_connecting);
  try {
    try {
      await post('api/disconnect', {session:v.session});
    } catch (err) {
      if (err?.code !== 'disconnected') throw err;
    }
    stop(v);
    request = '';
    history.replaceState(null, '', '/take');
    await status();
  } catch (err) {
    stop(v);
    gateError(err);
  }
};
$('return').onclick = release;
$('cancel').onclick = () => $('confirm').close();
$('zoom').onclick = () => {
  cancelPress();
  transform(zoom >= 3 ? 1 : Math.floor(zoom) + 1, 0, 0);
};
$('keyboard').onclick = () => setEditor($('editor').hidden);
$('wake').onclick = wake;
// Only an opaque prompt id travels with the frames. Fetch site-controlled
// strings separately and put them exclusively into text and value properties.
function closeSite(v) {
  if (!v.site) return;
  v.site = v.siteDetail = null;
  $('siteDialog').close();
  $('siteOptions').replaceChildren();
  $('siteValue').defaultValue = '';
  $('siteValue').value = $('siteText').textContent = $('siteOrigin').textContent = '';
}

async function showSite(v, frame) {
  if (v.site && v.site.dialog !== frame.dialog) closeSite(v);
  if (!frame.dialog || !frame.dialog_document || v.site || v.files || v.sending ||
      v.answered === frame.dialog || $('confirm').open) return;
  const site = v.site = {session:v.session, page:frame.page, document:frame.dialog_document, dialog:frame.dialog};
  try {
    const d = await post('api/dialog', {...site, op:'show'});
    if (live !== v || v.site !== site || v.ending || v.changing || $('confirm').open) {
      if (v.site === site) closeSite(v);
      return;
    }
    discardGestures();
    setEditor(false);
    const {kind, value, message, labels:choices} = d;
    const script = ['alert','prompt','confirm'].includes(kind);
    $('siteOrigin').textContent = script ? d.origin || labels.take_web_embedded : frame.origin || labels.take_web_embedded;
    $('siteTitle').textContent = script ? labels.take_web_site : kind === 'select' ? labels.take_web_select :
      kind === 'download' || kind === 'print' ? labels.take_web_download :
      kind === 'context' ? labels.take_web_link : labels.take_web_value;
    $('siteText').textContent = message;
    $('siteText').hidden = !message;
    const options = $('siteOptions');
    options.hidden = kind !== 'select';
    if (!options.hidden) {
      const selected = new Set(d.selected);
      options.multiple = d.multiple;
      options.size = Math.min(choices.length, 10);
      options.replaceChildren(...choices.map((label, i) => {
        const option = document.createElement('option');
        option.value = String(i);
        option.textContent = label;
        option.selected = selected.has(i);
        return option;
      }));
      if (!selected.size) options.selectedIndex = -1;
    }
    const field = $('siteValue');
    field.hidden = !['prompt','date','time','datetime-local','week','month','color'].includes(kind);
    field.type = field.hidden || kind === 'prompt' ? 'text' : kind;
    field.min = d.min;
    field.max = d.max;
    const unit = ({date:86400000, week:604800000, time:1000, 'datetime-local':1000})[kind] || 1;
    field.step = d.step > 0 ? String(d.step / unit) : 'any';
    field.defaultValue = field.value = field.hidden ? '' : value;
    field.required = !field.hidden && kind !== 'prompt';
    $('siteOpen').hidden = $('siteCopy').hidden = kind !== 'context' || !message;
    $('siteOK').hidden = kind === 'context' && !value;
    $('siteOK').textContent = kind === 'context' ? labels.take_web_image :
      kind === 'print' ? labels.take_web_pdf : labels.take_web_ok;
    $('siteError').hidden = true;
    $('siteButtons').disabled = false;
    v.siteDetail = d;
    $('siteDialog').showModal();
    if (!field.hidden) field.focus();
  } catch (err) {
    if (v.site !== site) return;
    closeSite(v);
    if (!['busy','stale_input'].includes(err.message)) disconnect(v, labels.take_input_failed);
  }
}

async function answerSite(action) {
  const v = live, site = v?.site;
  if (!site || !$('siteDialog').open || $('siteButtons').disabled) return;
  const d = v.siteDetail;
  const accept = action === 'accept';
  let text = '';
  if (accept && d.kind === 'select') {
    text = Array.from($('siteOptions').selectedOptions, o => o.value).join(',');
    if (!d.multiple && !text) { $('siteError').hidden = false; return; }
  } else if (accept && d.kind === 'context') text = 'image';
  else if (accept && !$('siteValue').hidden) {
    if (!$('siteValue').reportValidity()) return;
    text = $('siteValue').value;
  }
  $('siteButtons').disabled = true;
  try {
    if (action === 'copy') await navigator.clipboard.writeText(d.message);
    if (live !== v || v.site !== site) return;
    await post('api/dialog', {...site, op:accept ? 'accept' : 'cancel', text});
    if (live !== v) return;
    v.answered = site.dialog;
    if (v.site === site) closeSite(v);
    if (action === 'open' && v.page === site.page) await tab('open', d.message);
  } catch (err) {
    if (live !== v) return;
    if (err.message === 'unknown') return disconnect(v, labels.take_unknown);
    if (v.site !== site) return;
    if (err.message === 'stale_input') return closeSite(v);
    $('siteButtons').disabled = false;
    $('siteError').hidden = false;
  }
}
$('siteEnd').onclick = () => confirmDecision('end');
$('siteOK').onclick = () => answerSite('accept');
$('siteCancel').onclick = () => answerSite('cancel');
$('siteOpen').onclick = () => answerSite('open');
$('siteCopy').onclick = () => answerSite('copy');
$('siteDialog').oncancel = e => { e.preventDefault(); answerSite('cancel'); };

function stopSound(v) {
  if (v.audio) v.audio.close().catch(() => {});
  v.audio = null;
  v.soundTarget = null;
  v.playAt = 0;
  $('webSound').setAttribute('aria-pressed','false');
}

function playSound(v, frame) {
  if (frame.download) warn(v.tabWarning = frame.download === 'saved' ? labels.take_web_saved : labels.take_web_failed);
  const ctx = v.audio;
  if (!ctx) return;
  // The command response can overtake silent frames already in the stream.
  // Only the first sound frame confirms playback for this page and document.
  const target = v.soundTarget;
  if (frame.page !== target.page || frame.document && frame.document !== target.document) return stopSound(v);
  if (!frame.sound) {
    if (target.started) stopSound(v);
    return;
  }
  target.started = true;
  if (!frame.audio || document.hidden || ctx.state !== 'running') return;
  const bytes = decode(frame.audio);
  const pcm = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const buffer = ctx.createBuffer(1, bytes.length / 2, 16000);
  const channel = buffer.getChannelData(0);
  for (let i = 0; i < channel.length; i++) channel[i] = pcm.getInt16(i * 2, true) / 32768;
  // Avoid building up delay across a stalled connection.
  if (v.playAt > ctx.currentTime + .35) return;
  const source = ctx.createBufferSource();
  source.buffer = buffer;
  source.connect(ctx.destination);
  if (!v.playAt || v.playAt < ctx.currentTime) v.playAt = ctx.currentTime + .08;
  source.start(v.playAt);
  v.playAt += buffer.duration;
}

async function media(op) {
  const v = live;
  if (!v?.browser || !v.frame || v.ending || v.changing || v.sending) return;
  const target = {session:v.session, page:v.page, document:v.document, op};
  // Media and tab commands take the same server lock. Queue canvas input
  // as usual, and keep the current image until navigation can actually start.
  v.sending = 1;
  controls();
  try {
    if (op === 'sound') {
      v.soundTarget = {page:v.page, document:v.document, started:false};
      v.audio = new AudioContext();
      await v.audio.resume();
      if (live !== v || !v.audio) return;
      if (v.page !== target.page || v.document !== target.document) return stopSound(v);
    }
    if (op === 'mute') stopSound(v);
    await post('api/dialog', target);
    if (live === v && op === 'sound' && v.audio) $('webSound').setAttribute('aria-pressed','true');
  } catch {
    if (live !== v) return;
    if (op === 'sound') stopSound(v);
    warn(v.tabWarning = labels.take_input_failed);
  } finally {
    v.sending = 0;
    if (live === v) {
      if (v.queue.length) drainInputs(v);
      else controls();
    }
  }
}

$('webMore').onclick = () => {
  $('mediaBar').hidden = !$('mediaBar').hidden;
  $('webMore').setAttribute('aria-expanded', String(!$('mediaBar').hidden));
};
$('webSound').onclick = () => media(live?.audio ? 'mute' : 'sound');
$('webPDF').onclick = () => media('pdf');
$('webFull').onclick = async () => {
  try {
    if (document.fullscreenElement) await document.exitFullscreen();
    else await document.documentElement.requestFullscreen();
  } catch { warn(labels.take_unsupported); }
};
$('webExit').onclick = () => media('exit_fullscreen');
document.addEventListener('fullscreenchange', () => {
  $('webFull').textContent = document.fullscreenElement ? labels.take_web_exit : labels.take_web_full;
});

// A page may request a chooser, but only the owner can pick files and send them.
// Repeated idle frames must neither reset the picker nor reopen a completed request.
function closeFiles(v) {
  if (!v.files) return;
  v.closedChoice = v.files.id;
  v.files = null;
  $('filePicker').value = '';
  $('fileSite').textContent = '';
  $('fileDialog').close();
}

function showFiles(v, frame) {
  const choice = frame.chooser;
  if (v.files && v.files.id !== choice?.id) {
    if (!v.files.selecting && !v.files.cancelled) warn(v.tabWarning = labels.take_file_failed);
    closeFiles(v);
  }
  if (!choice || v.files || choice.id === v.closedChoice || $('confirm').open ||
      !frame.origin || !frame.page || !choice.document) return;
  v.files = {...choice, request:{session:v.session, page:frame.page, document:choice.document, chooser:choice.id}};
  discardGestures();
  setEditor(false);
  $('fileSite').textContent = frame.origin;
  const picker = $('filePicker');
  picker.value = '';
  picker.multiple = choice.multiple;
  picker.accept = choice.accept;
  picker.disabled = !choice.max_files;
  $('fileCancel').disabled = false;
  $('fileSend').disabled = true;
  $('fileProgress').hidden = true;
  $('fileError').hidden = !!choice.max_files;
  $('fileError').textContent = labels.take_file_limit;
  $('fileDialog').showModal();
}

$('filePicker').onchange = () => {
  const choice = live?.files;
  if (!choice || choice.sending) return;
  const files = Array.from($('filePicker').files);
  const over = files.length > choice.max_files || files.reduce((sum, file) => sum + file.size, 0) > choice.max_bytes;
  $('fileError').hidden = !over;
  $('fileSend').disabled = !files.length || over;
};

async function cancelFiles(v, choice) {
  try {
    await post('api/file', {...choice.request, op:'cancel'});
  } catch (err) {
    if (live === v && v.files === choice && err.message !== 'stale_input') return disconnect(v, labels.take_file_failed);
  }
  if (live === v && v.files === choice) closeFiles(v);
}

$('fileDialog').oncancel = event => {
  event.preventDefault();
  $('fileCancel').onclick();
};
$('fileCancel').onclick = () => {
  const v = live, choice = v?.files;
  if (!choice || choice.selecting || choice.cancelled) return;
  choice.cancelled = true;
  $('fileCancel').disabled = $('fileSend').disabled = true;
  // Wait for the current chunk to finish before taking the viewer command lock.
  if (!choice.sending) return cancelFiles(v, choice);
};

$('fileSend').onclick = async () => {
  const v = live, choice = v?.files;
  if (!choice || choice.sending || choice.cancelled || $('fileSend').disabled) return;
  const files = Array.from($('filePicker').files);
  choice.sending = true;
  $('filePicker').disabled = $('fileSend').disabled = true;
  const progress = $('fileProgress');
  progress.max = files.reduce((sum, f) => sum + f.size, 0) || 1;
  progress.value = 0;
  progress.hidden = false;
  const current = () => live === v && v.files === choice && !choice.cancelled;
  try {
    for (const [index, file] of files.entries()) {
      const {name, size} = file;
      let offset = 0;
      do {
        if (!current()) return;
        const block = await file.slice(offset, offset + 512 * 1024).arrayBuffer();
        if (!current()) return;
        if (!block.byteLength && offset < size) throw new Error('short_read');
        await post('api/file', {...choice.request, op:'chunk', index, name, size, offset, data:encode(block)});
        if (!current()) return;
        offset += block.byteLength;
        progress.value += block.byteLength;
      } while (offset < size);
    }
    if (!current()) return;
    choice.selecting = true;
    $('fileCancel').disabled = true;
    await post('api/file', {...choice.request, op:'select', count:files.length});
    if (current()) closeFiles(v);
  } catch {
    if (live !== v) return;
    if (choice.selecting) return disconnect(v, labels.take_unknown);
    warn(v.tabWarning = labels.take_file_failed);
    choice.cancelled = true;
  } finally {
    if (choice.cancelled && live === v && v.files === choice) await cancelFiles(v, choice);
  }
};

function confirmDecision(op) {
  decision = op;
  const end = op === 'end' || op === 'recover';
  $('check').textContent = end ? labels.take_browser_finish : op === 'decline' ? labels.take_browser_decline :
    live?.browser ? labels.take_browser_confirm : labels.take_confirm;
  $('return').textContent = end ? labels.take_browser_end : op === 'decline' ? labels.take_browser_decline : $('release').title;
  $('return').disabled = false;
  $('confirm').showModal();
}

// The stream carries only a revision and count. Fetch a single window of
// owner-only titles on change, never a 10,000-option DOM on every picture.
const tabWindow = 200;

function showTabs(v, meta) {
  if (meta.tab_count != null) v.tabCount = meta.tab_count;
  if (v.inventoryPage !== v.page) {
    v.inventoryPage = v.page;
    v.offset = -1;
    v.nextRead = 0;
    v.tabsVersion = 0;
    v.inventoryRead = null;
    $('tabs').value = v.page;
  }
  if (meta.tabs_version > (v.tabsVersion || 0) && !v.inventoryRead) {
    // A page can change its title on every repaint. Coalesce those reads.
    if (v.inventoryCount !== v.tabCount || performance.now() >= (v.nextRead || 0)) readTabs(v);
  }
  controls();
}

async function readTabs(v) {
  const read = v.inventoryRead = {};
  v.nextRead = performance.now() + 750;
  try {
    const result = await post('api/tabs', {session:v.session, offset:v.offset ?? -1});
    if (live !== v || v.ending || v.changing || read !== v.inventoryRead) return;
    const {tabs, tab_count:count, offset, tabs_version:revision} = result;
    if (!Array.isArray(tabs) || tabs.length > tabWindow || count > maxBrowserTabs) return;
    v.tabsVersion = revision;
    v.inventoryCount = v.tabCount = count;
    v.offset = offset;
    const options = tabs.map(t => {
      const option = document.createElement('option');
      option.value = t.label;
      const title = (t.title || '').trim().replace(/[\u202a-\u202e\u2066-\u2069]/g, '');
      option.textContent = title ? t.label + ' · ' + Array.from(title).slice(0, 32).join('') : t.label;
      return option;
    });
    if (v.page && !tabs.some(t => t.label === v.page)) {
      const active = document.createElement('option');
      active.value = active.textContent = v.page;
      options.unshift(active);
    }
    $('tabs').replaceChildren(...options);
    $('tabs').value = v.page;
    const range = $('tabRange');
    range.hidden = count <= tabWindow;
    if (!range.hidden) {
      range.replaceChildren(...Array.from({length:Math.ceil(count / tabWindow)}, (_, i) => {
        const option = document.createElement('option');
        const first = i * tabWindow;
        option.value = String(first);
        option.textContent = (first + 1) + '–' + Math.min(count, first + tabWindow);
        return option;
      }));
      range.value = String(offset);
    }
  } catch {
    // Keep streaming. A later revision check or range selection can retry.
  } finally {
    if (read === v.inventoryRead) {
      v.inventoryRead = null;
      if (live === v) controls();
    }
  }
}

$('tabRange').onchange = () => {
  if (!live?.browser || live.ending || live.changing) return;
  live.offset = Number($('tabRange').value);
  live.tabsVersion = 0;
  return readTabs(live);
};

async function tab(op, value) {
  const v = live;
  if (!v?.browser || v.sending || v.ending) return;
  v.sending = 1;
  v.changing = true;
  v.tabWarning = '';
  warn('');
  watchdog(v);
  if (v.peer?.open) v.peer.expectFrame();
  v.frame = null;
  clearScreen(v);
  controls();
  $('connection').textContent = labels.take_connecting;
  try {
    const result = await post('api/tab', {session:v.session, op, ...(op === 'open' ? {url:value} : {page:value || v.page})});
    if (live !== v) return;
    v.version = result.version ?? 0;
    if (v.page !== result.page) {
      clearDraft();
      setEditor(false);
    }
    v.page = result.page;
    $('origin').textContent = result.origin || labels.take_browser_no_origin;
    showTabs(v, result);
    if (v.next?.version === v.version) {
      v.changing = false;
      receive(v, v.next);
    }
  } catch (err) {
    if (live !== v) return;
    const navigation = ['navigation_failed','navigation_timeout'].includes(err.message);
    if (navigation || ['busy','no_history','tab_limit','blocked_address','protected_ui','invalid_url','blocked_scheme','page_closed','page_not_found'].includes(err.message)) {
      v.changing = false;
      // A busy command can be refused before taking the tab lock.
      v.version = err.version ?? v.version + 1;
      if (v.next?.version === v.version) receive(v, v.next);
      v.tabWarning = navigation ? labels.take_browser_navigation_failed :
        ['page_closed','page_not_found'].includes(err.message) ? labels.take_browser_missing :
        err.message === 'no_history' ? labels.take_browser_no_history :
        err.message === 'tab_limit' ? labels.take_browser_limit :
        ['blocked_address','protected_ui','blocked_scheme','invalid_url'].includes(err.message) ?
          labels.take_browser_blocked : labels.take_input_failed;
      warn(v.tabWarning);
    } else disconnect(v, labels.take_unknown);
  } finally {
    v.next = null;
    v.changing = false;
    v.sending = 0;
    if (live === v) {
      watchdog(v);
      if (v.peer?.open) v.peer.expectFrame();
      controls();
    }
  }
}
$('closeTab').onclick = () => tab('close');
$('tabs').onchange = () => tab('select', $('tabs').value);
$('webBack').onclick = () => tab('back');
$('reload').onclick = () => tab('reload');
$('newTab').onclick = () => {
  $('openTab').hidden = !$('openTab').hidden;
  if (!$('openTab').hidden) $('address').focus();
};
$('openTab').onsubmit = e => {
  e.preventDefault();
  const address = $('address').value.trim();
  const url = /^[a-z][a-z0-9+.-]*:(?!\d+(?:[/?#]|$))/i.test(address) ? address : 'https://' + address;
  $('openTab').hidden = true;
  $('address').value = '';
  return tab('open', url);
};

// Ordered input without replay. A queued gesture stays tied to its
// original document. Never coalesce across a key, gesture or navigation.
function webInput(kind, data = {}, repeat = false) {
  const v = live;
  if (!v?.browser || !v.frame || document.hidden || v.ending || v.changing) return;
  const message = {page:v.page, document:v.document, kind, ...data};
  const last = v.queue.at(-1);
  if (v.tabWarning) { v.tabWarning = ''; warn(''); }
  if (last?.kind === kind && last.page === message.page && last.document === message.document) {
    if (repeat && data.key === last.key && data.text === last.text) return;
    if (kind === 'wheel') {
      last.dx += message.dx;
      last.dy += message.dy;
      last.x = message.x;
      last.y = message.y;
      return;
    }
    if (kind === 'compose' || data.phase === 'move' && last.phase === 'move') v.queue.pop();
  }
  // Keep space for a pointer up/cancel. Assign sequence numbers only on send.
  const ending = data.phase === 'up' || data.phase === 'cancel';
  if (v.queue.length >= (ending ? 128 : 120)) {
    if (!repeat && kind !== 'wheel' && data.phase !== 'move') warn(labels.take_input_failed);
    return;
  }
  v.queue.push(message);
  if (!v.sending) drainInputs(v);
}

async function drainInputs(v) {
  v.sending = 1;
  controls();
  try {
    while (live === v && !v.ending && v.queue.length) {
      const message = {...v.queue.shift(), seq:++v.seq};
      if (v.peer?.ready) await peerInput(v.peer, message);
      else await post('api/input', {session:v.session, ...message});
    }
  } catch (err) {
    if (live !== v) return;
    v.queue = [];
    if (err.message === 'busy' && (err.seq === v.seq || err.seq === v.seq - 1)) {
      // Drop the refused gesture. Never retry an input without a fresh user action.
      v.seq = err.seq;
      clearDraft();
      discardGestures();
      warn(labels.take_busy);
    } else if (err.message === 'stale_input') {
      clearDraft();
      setEditor(false);
      discardGestures();
      warn(labels.take_browser_stale_input);
    } else disconnect(v, labels.take_unknown);
  } finally {
    v.sending = 0;
    if (live === v) controls();
  }
}

function pointer(g, phase, e) {
  webInput(g.kind, {phase, document:g.document, ...point(g.rect,e)});
}
stage.onwheel = e => {
  if (!live?.browser || !live.frame) return;
  e.preventDefault();
  if (e.ctrlKey) {
    cancelPress();
    return transform(zoom * Math.exp(-e.deltaY / 300), dx, dy);
  }
  const rect = $('screen').getBoundingClientRect();
  const scale = e.deltaMode === 1 ? 16 : e.deltaMode === 2 ? live.height : live.height / rect.height;
  webInput('wheel', {...point(rect,e), dx:e.deltaX * scale, dy:e.deltaY * scale});
};

// The phone keeps a local replacement draft. Browser IMEs instead send
// each preedit string to Chromium, then replace it with one final commit.
let composing = false, justCommitted = null, hangul = '';
function clearDraft() {
  composing = false;
  justCommitted = null;
  hangul = $('draft').value = '';
}
function finishComposition(kind, text) {
  clearDraft();
  webInput(kind, text == null ? {} : {text});
}
function flushDraft() {
  if (composing) finishComposition('finish_composing');
  else if (hangul) finishComposition('commit', hangul.at(-1));
}
$('draft').oncompositionstart = () => {
  if (hangul) flushDraft();
  composing = true;
  justCommitted = null;
};
$('draft').oncompositionupdate = e => { if (composing) webInput('compose', {text:e.data}); };
$('draft').oncompositionend = e => {
  if (!live?.browser) { composing = false; return; }
  if (!composing) return;
  if (e.data) {
    finishComposition('commit', e.data);
    justCommitted = e.data;
    setTimeout(() => { justCommitted = null; }, 0);
  } else finishComposition('cancel_composing');
};
$('draft').onblur = () => { if (live?.browser) flushDraft(); };

// WebKit can replace a Korean syllable via input alone. Leave the native
// draft intact while it is evolving. Everything before its last syllable
// has already been committed remotely and must not be sent a second time.
function updateHangul(text) {
  const committed = hangul.slice(0, -1);
  const pending = text.startsWith(committed) ? text.slice(committed.length) : text;
  if (!pending) return finishComposition('cancel_composing');
  if (!/\p{Script=Hangul}$/u.test(pending)) return finishComposition('commit', pending);
  if (pending.length > 1) webInput('commit', {text:pending.slice(0, -1)});
  if (text !== hangul) webInput('compose', {text:pending.at(-1)});
  hangul = text;
}
$('draft').oninput = e => {
  if (!live?.browser || composing) return;
  const text = $('draft').value || e.data || '';
  if (justCommitted && text === justCommitted) return clearDraft();
  justCommitted = null;
  if (hangul || (e.inputType !== 'insertFromPaste' && /\p{Script=Hangul}$/u.test(text))) {
    return updateHangul(text);
  }
  if (e.isComposing) return;
  $('draft').value = '';
  if (text) webInput('commit', {text});
};
$('draft').onbeforeinput = e => {
  if (!live?.browser || composing || e.isComposing) return;
  const key = {deleteContentBackward:'backspace', deleteContentForward:'delete', insertLineBreak:'enter', insertParagraph:'enter'}[e.inputType];
  if (hangul && key === 'backspace') return; // Let WebKit edit the preedit.
  if (key) { e.preventDefault(); flushDraft(); webInput('key', {key}); }
};
window.addEventListener('keydown', e => {
  if (!live?.browser || !live.frame || composing || e.isComposing || e.keyCode === 229 ||
      e.metaKey || e.ctrlKey || e.altKey || $('siteDialog').open || $('fileDialog').open || $('confirm').open || !$('openTab').hidden ||
      e.target?.closest?.('button,select')) return;
  const key = {Enter:'enter', Tab:'tab', Backspace:'backspace', Delete:'delete', Escape:'escape',
    ArrowLeft:'left', ArrowRight:'right', ArrowUp:'up', ArrowDown:'down', Home:'home',
    End:'end', PageUp:'page_up', PageDown:'page_down', ' ':'space'}[e.key];
  if (hangul && key === 'backspace' && e.target === $('draft')) return;
  if (!key && (e.target === $('draft') || e.key.length !== 1)) return;
  e.preventDefault();
  const now = performance.now();
  if (e.repeat && (live.queue.length >= 2 || now - live.lastKeyAt < 80)) return;
  live.lastKeyAt = now;
  if (key) { flushDraft(); webInput('key', {key}, e.repeat); }
  else webInput('commit', {text:e.key}, e.repeat);
});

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
  if (live) disconnect(live, live.sending ? labels.take_unknown : reconnectNotice(live));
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
  cancelPress();
  if (live && !$('editor').hidden) window.requestAnimationFrame(fitEditor);
}
window.visualViewport?.addEventListener('resize', viewportChanged);
window.visualViewport?.addEventListener('scroll', viewportChanged);
document.addEventListener('visibilitychange', () => { if (document.hidden) freeze(); });
document.querySelectorAll('.host').forEach(el => el.textContent = location.host);
if (setupOnly) $('heading').textContent = $('setupTitle').textContent;
status();
