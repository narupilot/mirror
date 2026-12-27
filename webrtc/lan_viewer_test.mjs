import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createContext, runInContext } from 'node:vm';

class Element {
  constructor(tagName = 'div') {
    this.tagName = tagName;
    this.children = [];
    this.listeners = {};
    this.value = '';
    this.dataset = {};
    this.style = {};
    this.attributes = {};
    const names = new Set();
    this.classList = {
      toggle: (name, show) => show ? names.add(name) : names.delete(name),
      remove: name => names.delete(name),
      contains: name => names.has(name),
    };
  }
  append(...items) { for (const item of items) this.insertBefore(item, null); }
  insertBefore(item, before) {
    const previous = item.parentElement;
    if (previous) previous.children.splice(previous.children.indexOf(item), 1);
    this.children.splice(before ? this.children.indexOf(before) : this.children.length, 0, item);
    item.parentElement = this;
  }
  get isConnected() { return Boolean(this.parentElement); }
  remove() {
    if (!this.parentElement) return;
    const siblings = this.parentElement.children;
    siblings.splice(siblings.indexOf(this), 1);
    this.parentElement = null;
  }
  setAttribute(key, value) { this.attributes[key] = value; }
  set textContent(value) { this.textWrites = (this.textWrites || 0) + 1; this.text = value; }
  get textContent() { return this.text; }
  addEventListener(event, cb) { this.listeners[event] = cb; }
  click() { this.listeners.click?.(); }
  requestVideoFrameCallback(cb) { this.nextFrame = cb; return 1; }
  cancelVideoFrameCallback() { this.nextFrame = null; }
  play() {
    this.playCalls = (this.playCalls || 0) + 1;
    return this.blockPlayback ? Promise.reject(new Error('autoplay blocked')) : Promise.resolve();
  }
}

const ids = ['status', 'access-code', 'connect', 'disconnect', 'previews', 'stage', 'tiles', 'fullscreen'];
const elements = Object.fromEntries(ids.map(id => [id, new Element()]));
const peers = [];
let answerFeedOverride = null;
let answerMIDOverride = null;
let answerDirectionOverride = null;
class Peer {
  constructor(config) {
    assert.equal(config.iceServers.length, 0);
    this.iceGatheringState = 'complete';
    peers.push(this);
  }
  addTransceiver(kind, {direction}) {
    assert.equal(kind, 'video');
    assert.equal(direction, 'recvonly');
    const track = {id: `browser-track-${peers.length}`, kind: 'video'};
    this.transceiver = {mid: null, receiver: {track}};
    return this.transceiver;
  }
  async createOffer() { return {type: 'offer', sdp: `synthetic-${peers.indexOf(this)}`}; }
  async setLocalDescription(description) {
    this.localDescription = description;
    this.transceiver.mid = '0';
  }
  async setRemoteDescription(answer) {
    this.answer = answer;
    this.connectionState = 'connected';
    this.onconnectionstatechange?.();
  }
  close() {
    this.connectionState = 'closed';
    this.onconnectionstatechange?.();
  }
  addEventListener() {}
  removeEventListener() {}
  frame(video, overrides = {}) {
    this.ontrack({transceiver: this.transceiver, receiver: this.transceiver.receiver,
      track: this.transceiver.receiver.track, ...overrides});
    video.nextFrame?.();
  }
}

let roadAllowed = true;
let credentialActive = true;
let mediaEnabled = true;
let driverAllowed = false;
let cabinPaused = false;
let holdPair = false;
let pendingPair;
let pairFailure;
const offers = [];
const pairings = [];
const timers = new Map();
let timerID = 0;
let now = 0;
const document = {
  hidden: false,
  getElementById: id => elements[id],
  createElement: name => new Element(name),
  querySelector: () => new Element(),
  addEventListener() {},
};
const token = value => Buffer.from(value.repeat(32)).toString('base64url');
const context = createContext({
  document, window: {isSecureContext: true, RTCPeerConnection: Peer, addEventListener() {}},
  RTCPeerConnection: Peer, HTMLVideoElement: Element, AbortController, TextDecoder,
  performance: {now: () => now},
  MediaStream: class { constructor(tracks) { this.tracks = tracks; } },
  setTimeout(cb, ms) { timers.set(++timerID, {cb, ms, due: now + ms}); return timerID; },
  clearTimeout(id) { timers.delete(id); },
  async fetch(url, options) {
    assert.equal(options.mode, 'cors');
    assert.equal(options.referrerPolicy, 'no-referrer');
    assert.equal(options.credentials, 'omit');
    assert.equal(options.redirect, 'error');
    if (url === '/v1/pair') {
      assert.equal(options.headers['Content-Type'], 'application/json');
      assert.equal(options.headers.Authorization, undefined);
      const request = JSON.parse(options.body);
      assert.deepEqual(Object.keys(request), ['pin']);
      pairings.push(request.pin);
      if (pairFailure === 'network') throw new Error('network');
      if (pairFailure === 'origin') return {ok: false, status: 403};
      if (pairFailure === 'invalid') return new Response('{}', {headers: {'Content-Type': 'application/json'}});
      if (holdPair) return new Promise(resolve => { pendingPair = {resolve, signal: options.signal}; });
      if (request.pin !== '0123') return {ok: false, status: 401};
      return new Response(JSON.stringify({schema: 1, device_id: 'A'.repeat(22), credential: token('a')}),
        {headers: {'Content-Type': 'application/json'}});
    }
    assert.equal(url, '/v1/offer');
    const body = JSON.parse(options.body);
    assert.equal(body.feeds.length, 1);
    assert.equal(options.headers['Content-Type'], 'application/json');
    offers.push(body.feeds[0]);
    peers[Number(body.offer.sdp.split('-')[1])].feed = body.feeds[0].id;
    if (!credentialActive || options.headers.Authorization !== 'Bearer ' + token('a')) {
      return {ok: false, status: 401};
    }
    if (!mediaEnabled) return {ok: false, status: 423};
    const requestedFeed = body.feeds[0].id;
    if ((!roadAllowed && ['wide', 'narrow'].includes(requestedFeed)) ||
        (requestedFeed === 'driver' && !driverAllowed)) return {ok: false, status: 403};
    if (requestedFeed === 'driver' && cabinPaused) return new Response('cabin sharing paused\n', {status: 403});
    const answerFeed = answerFeedOverride || requestedFeed;
    const answerMID = answerMIDOverride || '0';
    const answerDirection = answerDirectionOverride || 'sendonly';
    answerFeedOverride = null;
    answerMIDOverride = null;
    answerDirectionOverride = null;
    const sdp = 'v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 102\r\na=mid:' + answerMID +
      '\r\na=' + answerDirection + '\r\na=msid:comma-mirror ' + answerFeed + '\r\n';
    return new Response(JSON.stringify({answer: {type: 'answer', sdp}}),
      {headers: {'Content-Type': 'application/json'}});
  },
});
runInContext(readFileSync(new URL('./lan-viewer.js', import.meta.url), 'utf8'), context);
const settle = () => new Promise(resolve => setImmediate(resolve));
const enter = code => { elements['access-code'].value = code; elements.connect.click(); };
const cell = feed => [...elements.stage.children, ...elements.tiles.children]
  .find(el => el.children[0].dataset.feed === feed);
const video = feed => cell(feed).children[0];
const tick = ms => {
  now += ms;
  const due = [...timers].filter(([, timer]) => timer.ms === ms);
  for (const [id, timer] of due) { timers.delete(id); timer.cb(); }
};
const advance = ms => {
  const end = now + ms;
  for (;;) {
    const next = [...timers].filter(([, timer]) => timer.due <= end)
      .sort((a, b) => a[1].due - b[1].due)[0];
    if (!next) break;
    const [id, timer] = next;
    now = Math.max(now, timer.due);
    timers.delete(id);
    timer.cb();
  }
  now = end;
};

assert.equal(peers.length, 0);
enter('0122');
assert.equal(offers.length, 0);
await settle();
assert.match(elements.status.textContent, /PIN expired, already used, or rejected/);
assert.equal(peers.length, 0);
assert.equal(elements['access-code'].value, '');
assert.equal(timers.size, 0);
enter('0123');
await settle();
assert.deepEqual(pairings.slice(0, 2), ['0122', '0123']);
assert.deepEqual(offers.at(-1), {id: 'ui', profile: 'primary'});
const uiPeer = peers.at(-1);
assert.equal(uiPeer.answer.type, 'answer');
assert.notEqual(uiPeer.transceiver.receiver.track.id, 'ui');
video('ui').blockPlayback = true;
uiPeer.ontrack({transceiver: uiPeer.transceiver, receiver: uiPeer.transceiver.receiver,
  track: uiPeer.transceiver.receiver.track});
await settle();
assert.match(elements.status.textContent, /Playback paused/);
video('ui').blockPlayback = false;
cell('ui').children[2].click();
assert.equal(video('ui').playCalls, 2);
video('ui').nextFrame();
assert(cell('ui').classList.contains('live'));
// Steady video must not churn status DOM or replace a timer on every frame.
const initialStatusWrites = cell('ui').children[1].textWrites;
const initialTimerID = timerID;
for (let i = 0; i < 20; i++) { advance(50); video('ui').nextFrame(); }
assert.equal(cell('ui').children[1].textWrites, initialStatusWrites);
assert.equal(timerID, initialTimerID);
// The watchdog must account for frames received after its initial deadline.
advance(600);
assert(cell('ui').classList.contains('live'));
advance(1000);
assert(!cell('ui').classList.contains('live'));
assert.match(elements.status.textContent, /waiting for fresh frames/);
video('ui').nextFrame();
assert(cell('ui').classList.contains('live'));
const permittedUIMedia = video('ui').srcObject;
roadAllowed = false;
elements.previews.checked = true;
elements.previews.listeners.change();
await settle();
for (const feed of ['wide', 'narrow', 'driver']) {
  assert.match(cell(feed).children[1].textContent, /access denied/i);
  assert.equal(video(feed).srcObject, null);
}
assert.equal(video('ui').srcObject, permittedUIMedia);
assert.notEqual(uiPeer.connectionState, 'closed');
const deniedOfferCount = offers.length;
tick(500);
await settle();
assert.equal(offers.length, deniedOfferCount);
elements.previews.checked = false;
elements.previews.listeners.change();
roadAllowed = true;
driverAllowed = true;
cabinPaused = true;
elements.previews.checked = true;
elements.previews.listeners.change();
await settle();
assert.match(cell('driver').children[1].textContent, /sharing paused/);
assert.equal(video('driver').srcObject, null);
const peerFor = id => peers.findLast(peer => peer.feed === id && peer.connectionState !== 'closed');
const wide = peerFor('wide');
const narrow = peerFor('narrow');
wide.frame(video('wide'));
narrow.frame(video('narrow'));
const narrowMedia = video('narrow').srcObject;
cabinPaused = false;
tick(5000);
await settle();
let driver = peerFor('driver');
driver.frame(video('driver'));
assert(cell('driver').classList.contains('live'));
const driverMedia = video('driver').srcObject;
// A switch changes just the old and new profiles. Other feeds keep their tracks.
cell('wide').children[2].click();
await settle();
assert.equal(elements.stage.children[0], cell('wide'));
assert.equal(cell('wide').children[2].attributes['aria-pressed'], 'true');
assert.equal(uiPeer.connectionState, 'closed');
assert.equal(wide.connectionState, 'closed');
assert.equal(peerFor('wide').feed, 'wide');
assert.deepEqual(offers.slice(-2), [{id: 'wide', profile: 'primary'}, {id: 'ui', profile: 'secondary'}]);
assert.equal(video('narrow').srcObject, narrowMedia);
assert.equal(video('driver').srcObject, driverMedia);
peerFor('wide').frame(video('wide'));
peerFor('ui').frame(video('ui'));
// A consent pause clears Driver without disturbing the public tracks, then
// rechecks at the bounded cadence and resumes only after a fresh answer.
cabinPaused = true;
tick(1500);
assert(!cell('wide').classList.contains('live'));
assert(!cell('narrow').classList.contains('live'));
assert.equal(video('driver').srcObject, null);
video('wide').nextFrame();
video('ui').nextFrame();
video('narrow').nextFrame();
tick(500);
await settle();
assert.equal(video('driver').srcObject, null);
assert.match(cell('driver').children[1].textContent, /sharing paused/);
assert.equal(video('narrow').srcObject, narrowMedia);
cabinPaused = false;
tick(5000);
await settle();
driver = peerFor('driver');
driver.frame(video('driver'));
assert(cell('driver').classList.contains('live'));
// Revocation closes and clears only Driver; generic denial does not poll.
driverAllowed = false;
driver.connectionState = 'failed';
driver.onconnectionstatechange();
assert.equal(video('driver').srcObject, null);
tick(500);
await settle();
assert.match(cell('driver').children[1].textContent, /Driver access denied/);
assert.equal(video('narrow').srcObject, narrowMedia);
assert(cell('wide').classList.contains('live'));
const deniedAfterRevoke = offers.length;
tick(5000);
await settle();
assert.equal(offers.length, deniedAfterRevoke);
elements.disconnect.click();
assert(peers.every(peer => peer.connectionState === 'closed'));
assert.equal(timers.size, 0);
assert.equal(elements['access-code'].value, '');

// An authenticated answer must bind this peer's single m-line to the
// requested feed. A different MSID is rejected before remote-description use.
elements.previews.checked = false;
answerFeedOverride = 'narrow';
enter('0123');
await settle();
const crossFeedPeer = peers.at(-1);
assert.equal(crossFeedPeer.answer, undefined);
assert.equal(crossFeedPeer.connectionState, 'closed');
assert.match(elements.status.textContent, /identity could not be verified/);
assert.equal(video('ui').srcObject, null);

// A stale peer event and a track event from an unexpected transceiver cannot
// attach media to the fixed main feed.
elements.disconnect.click();
enter('0123');
await settle();
const activePeer = peers.at(-1);
const activeVideo = video('ui');
crossFeedPeer.frame(activeVideo);
assert.equal(activeVideo.srcObject, null);
activePeer.frame(activeVideo, {transceiver: {mid: '1', receiver: activePeer.transceiver.receiver}});
assert.equal(activeVideo.srcObject, null);
assert.equal(activePeer.connectionState, 'closed');
assert.match(elements.status.textContent, /Unexpected video track rejected/);

elements.disconnect.click();
enter('0123');
await settle();
const receiverMismatchPeer = peers.at(-1);
const receiverMismatchVideo = video('ui');
const foreignReceiverTrack = {id: 'unmatched-browser-track', kind: 'video'};
receiverMismatchPeer.frame(receiverMismatchVideo, {
  receiver: {track: foreignReceiverTrack}, track: foreignReceiverTrack,
});
assert.equal(receiverMismatchVideo.srcObject, null);
assert.equal(receiverMismatchPeer.connectionState, 'closed');
assert.match(elements.status.textContent, /Unexpected video track rejected/);

elements.disconnect.click();
answerMIDOverride = '9';
enter('0123');
await settle();
assert.equal(peers.at(-1).answer, undefined);
assert.equal(peers.at(-1).connectionState, 'closed');
assert.match(elements.status.textContent, /identity could not be verified/);

elements.disconnect.click();
answerDirectionOverride = 'recvonly';
enter('0123');
await settle();
assert.equal(peers.at(-1).answer, undefined);
assert.equal(peers.at(-1).connectionState, 'closed');
assert.match(elements.status.textContent, /identity could not be verified/);
assert.equal(timers.size, 0);

elements.disconnect.click();
enter('0123');
await settle();
assert.equal(video('driver').srcObject, null);
assert.equal(elements.stage.children[0], cell('ui'));
// Revocation rejects a new offer and clears all locally attached media.
credentialActive = false;
elements.previews.checked = true;
elements.previews.listeners.change();
await settle();
assert.match(elements.status.textContent, /Access rejected/);
assert.equal(video('ui').srcObject, null);
assert(peers.every(peer => peer.connectionState === 'closed'));
assert.equal(timers.size, 0);
assert.equal(elements['access-code'].value, '');

const priorPairings = pairings.length;
for (const malformed of ['123', '12345', '0123-4567', '１２３４', ' 0123']) {
  enter(malformed);
  await settle();
  assert.match(elements.status.textContent, /four-digit/);
}
assert.equal(pairings.length, priorPairings);
for (const [failure, message] of [['network', /Cannot reach trusted sender/],
  ['origin', /Pairing unavailable/], ['invalid', /Invalid sender pairing response/]]) {
  pairFailure = failure;
  enter('0123');
  await settle();
  assert.match(elements.status.textContent, message);
}
pairFailure = null;

// A late pairing response must not resurrect a disconnected viewer.
holdPair = true;
const peersBeforeAbort = peers.length;
enter('0123');
assert(pendingPair);
elements.disconnect.click();
assert(pendingPair.signal.aborted);
pendingPair.resolve(new Response(JSON.stringify({schema: 1, device_id: 'A'.repeat(22), credential: token('a')}),
  {headers: {'Content-Type': 'application/json'}}));
await settle();
assert.equal(peers.length, peersBeforeAbort);
assert.equal(elements.status.textContent, 'Disconnected');
assert.equal(timers.size, 0);

// Disabled media is not failed enrollment. Retry explicitly without reusing
// the consumed PIN or losing the in-memory credential.
holdPair = false;
credentialActive = true;
mediaEnabled = false;
elements.previews.checked = false;
enter('0123');
await settle();
assert.match(elements.status.textContent, /Sender mirroring disabled/);
assert.equal(elements.connect.textContent, 'Retry connection');
assert.equal(video('ui').srcObject, null);
const pairedBeforeRetry = pairings.length;
mediaEnabled = true;
elements.connect.click();
await settle();
assert.equal(pairings.length, pairedBeforeRetry);
assert.deepEqual(offers.at(-1), {id: 'ui', profile: 'primary'});
peers.at(-1).frame(video('ui'));
assert(cell('ui').classList.contains('live'));
// A previously live public feed can stop delivering frames while ICE stays
// connected. Give it time to recover in place, then renew only that feed.
elements.previews.checked = true;
elements.previews.listeners.change();
await settle();
const stableUI = peerFor('ui');
const stalled = peerFor('wide');
stalled.frame(video('wide'));
const staleCallback = video('wide').nextFrame;
const offerCount = offers.length;
for (let second = 0; second < 10; second++) {
  advance(1000);
  video('ui').nextFrame();
}
await settle();
assert.equal(stalled.connectionState, 'closed');
assert.equal(peerFor('ui'), stableUI);
assert.deepEqual(offers.slice(offerCount), [{id: 'wide', profile: 'secondary'}]);
assert.equal(pairings.length, pairedBeforeRetry);
staleCallback();
assert(!cell('wide').classList.contains('live'));
peerFor('wide').frame(video('wide'));
assert(cell('wide').classList.contains('live'));
elements.disconnect.click();
assert(peers.every(peer => peer.connectionState === 'closed'));
assert.equal(timers.size, 0);
console.log('LAN_VIEWER_LIFECYCLE_PASS');
