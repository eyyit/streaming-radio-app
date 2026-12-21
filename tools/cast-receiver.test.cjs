'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const RECEIVER_HTML = path.resolve(__dirname, '..', 'docs', 'cast-receiver.html');
const NAMESPACE = 'urn:x-cast:com.impostorlabs.streamingradio.nowplaying';

function extractReceiverScript() {
  const html = fs.readFileSync(RECEIVER_HTML, 'utf8');
  const scripts = [...html.matchAll(/<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)<\/script>/gi)];
  assert.ok(scripts.length >= 1, 'Expected inline receiver script in docs/cast-receiver.html');
  return scripts[scripts.length - 1][1];
}

function createFakeClock() {
  let now = 1000;
  let nextId = 1;
  const timers = new Map();

  function schedule(fn, delay, recurring) {
    const id = nextId++;
    timers.set(id, {
      id,
      fn,
      delay: Math.max(0, Number(delay) || 0),
      due: now + Math.max(0, Number(delay) || 0),
      recurring
    });
    return id;
  }

  function clear(id) {
    timers.delete(id);
  }

  function advance(ms) {
    const target = now + ms;
    while (true) {
      let earliest = null;
      for (const timer of timers.values()) {
        if (timer.due <= target && (!earliest || timer.due < earliest.due ||
            (timer.due === earliest.due && timer.id < earliest.id))) {
          earliest = timer;
        }
      }
      if (!earliest) break;
      now = earliest.due;
      if (earliest.recurring) {
        earliest.due = now + earliest.delay;
      } else {
        timers.delete(earliest.id);
      }
      earliest.fn();
    }
    now = target;
  }

  return {
    now: () => now,
    setTimeout: (fn, delay) => schedule(fn, delay, false),
    clearTimeout: clear,
    setInterval: (fn, delay) => schedule(fn, delay, true),
    clearInterval: clear,
    advance
  };
}

function bootReceiver(options = {}) {
  const cloneLoads = Boolean(options.cloneLoads);
  const clock = createFakeClock();
  const interceptors = new Map();
  const listeners = new Map();
  const systemListeners = new Map();
  const customListeners = new Map();
  const loads = [];
  let senders = [];
  let playerState = 'IDLE';
  let currentTimeSec = 0;
  let mediaInformation = null;

  const elements = new Map();
  function makeElement(id) {
    const el = {
      id,
      className: '',
      textContent: '',
      disabled: false,
      style: {},
      attributes: new Map(),
      classList: {
        classes: new Set(),
        add(name) { this.classes.add(name); },
        remove(name) { this.classes.delete(name); },
        contains(name) { return this.classes.has(name); }
      },
      set src(value) {
        this._src = value;
        if (this.onload) this.onload();
      },
      get src() { return this._src || ''; },
      removeAttribute(name) {
        if (name === 'src') this._src = '';
        this.attributes.delete(name);
      },
      addEventListener() {}
    };
    elements.set(id, el);
    return el;
  }

  const playerManager = {
    setMessageInterceptor(type, fn) { interceptors.set(type, fn); },
    addEventListener(type, fn) { listeners.set(type, fn); },
    addSupportedMediaCommands() {},
    removeSupportedMediaCommands() {},
    getPlayerState: () => playerState,
    getCurrentTimeSec: () => currentTimeSec,
    getMediaInformation: () => mediaInformation,
    setMediaInformation(info) { mediaInformation = info; },
    pause() { playerState = 'PAUSED'; },
    play() { playerState = 'PLAYING'; },
    load(req) {
      loads.push(req);
      const delivered = cloneLoads ? JSON.parse(JSON.stringify(req)) : req;
      const interceptor = interceptors.get('LOAD');
      const result = interceptor ? interceptor(delivered) : delivered;
      if (result && result.media) {
        mediaInformation = result.media;
      }
      return Promise.resolve();
    }
  };

  const receiverContext = {
    getPlayerManager: () => playerManager,
    addCustomMessageListener(ns, fn) { customListeners.set(ns, fn); },
    addEventListener(type, fn) { systemListeners.set(type, fn); },
    getDeviceCapabilities: () => ({ DISPLAY_SUPPORTED: true }),
    getSenders: () => senders,
    start() {}
  };

  const cast = {
    framework: {
      CastReceiverContext: { getInstance: () => receiverContext },
      CastReceiverOptions: class {},
      messages: {
        MessageType: { LOAD: 'LOAD', PAUSE: 'PAUSE', STOP: 'STOP', PLAY: 'PLAY' },
        StreamType: { LIVE: 'LIVE' },
        MediaCategory: { AUDIO: 'AUDIO' },
        Command: { PAUSE: 1, STREAM_TRANSFER: 2, SEEK: 4 }
      },
      events: {
        EventType: {
          PLAYING: 'PLAYING',
          BUFFERING: 'BUFFERING',
          PAUSE: 'PAUSE',
          MEDIA_FINISHED: 'MEDIA_FINISHED',
          MEDIA_STATUS: 'MEDIA_STATUS',
          ERROR: 'ERROR'
        }
      },
      system: {
        DeviceCapabilities: { DISPLAY_SUPPORTED: 'DISPLAY_SUPPORTED' },
        EventType: { SENDER_DISCONNECTED: 'SENDER_DISCONNECTED', SHUTDOWN: 'SHUTDOWN' }
      }
    }
  };

  const FakeDate = class extends Date {
    constructor(...args) {
      super(...(args.length ? args : [clock.now()]));
    }
    static now() { return clock.now(); }
  };

  const sandbox = {
    cast,
    Date: FakeDate,
    URL,
    Promise,
    console,
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
    setInterval: clock.setInterval,
    clearInterval: clock.clearInterval,
    document: {
      body: { classList: { add() {} } },
      getElementById(id) { return elements.get(id) || makeElement(id); }
    }
  };

  vm.runInNewContext(extractReceiverScript(), sandbox, { filename: 'cast-receiver.html' });

  return {
    clock,
    loads,
    elements,
    setPlayerState(s) { playerState = s; },
    setCurrentTimeSec(t) { currentTimeSec = t; },
    setSenders(list) { senders = list; },
    getMediaInformation: () => mediaInformation,
    sendLoad(req) {
      const out = interceptors.get('LOAD')(req);
      if (out && out.media) mediaInformation = out.media;
      return out;
    },
    sendMessage(type, payload = {}) {
      return interceptors.get(type)(payload);
    },
    emit(eventType, payload = {}) {
      const fn = listeners.get(eventType);
      if (fn) fn(payload);
    },
    emitSystem(eventType, payload = {}) {
      const fn = systemListeners.get(eventType);
      if (fn) fn(payload);
    },
    sendTrack(senderId, data) {
      customListeners.get(NAMESPACE)({ senderId, data: JSON.stringify(data) });
    }
  };
}

function sampleLoadRequest(overrides = {}) {
  return {
    senderId: 'sender-1',
    autoplay: true,
    media: {
      contentId: 'https://radio.example/nova.mp3',
      contentUrl: 'https://radio.example/nova.mp3',
      metadata: {
        title: 'Radio Nova',
        images: [{ url: 'https://cdn.example/station.jpg' }]
      },
      customData: {
        stationId: 'nova',
        stationName: 'Radio Nova',
        fallbackUrls: ['https://radio.example/nova-backup.mp3']
      }
    },
    ...overrides
  };
}

// REGRESSION LOCK: LOCK-003 (Cast 4-speaker buffering runway >= 25s)
test('buffering stall watchdog reconnects after 25s when stuck connecting or buffering', () => {
  const r = bootReceiver();
  r.setPlayerState('BUFFERING');
  r.sendLoad(sampleLoadRequest());

  r.clock.advance(24999);
  assert.equal(r.loads.length, 0);

  // 25s stall fires recover(), then first backoff wait is 2s -> reload fires at +27s.
  r.clock.advance(1);
  assert.equal(r.elements.get('statusText').textContent, 'Reconnecting...');
  r.clock.advance(2000);
  assert.equal(r.loads.length, 1);

  // Receiving PLAYING disarms the buffering watchdog.
  r.setPlayerState('PLAYING');
  r.setCurrentTimeSec(10);
  r.emit('PLAYING');
  r.clock.advance(9000);
  assert.equal(r.loads.length, 1);
});

// REGRESSION LOCK: LOCK-002 (Sender LOAD(autoplay=false) -> immediate PLAY must not double-load)
test('sender autoplay=false load followed by immediate PLAY resumes without double-loading', () => {
  const r = bootReceiver();
  r.setPlayerState('BUFFERING');
  r.sendLoad(sampleLoadRequest({ autoplay: false }));
  r.setPlayerState('PAUSED');

  // Android PhoneCastController sends PLAY ~35ms after loadResult ok=true.
  r.clock.advance(35);
  const immediatePlay = r.sendMessage('PLAY', { type: 'PLAY' });
  assert.ok(
    immediatePlay !== null,
    'Immediate PLAY after LOAD(autoplay=false) must pass through to CAF without reloading'
  );
  assert.equal(r.loads.length, 0, 'Must never issue a second player.load() on normal station switch');

  // If the user instead leaves LOAD(autoplay=false) paused >= 10s, PLAY still refreshes live edge.
  const r2 = bootReceiver();
  r2.sendLoad(sampleLoadRequest({ autoplay: false }));
  r2.setPlayerState('PAUSED');
  r2.clock.advance(10000);
  const latePlay = r2.sendMessage('PLAY', { type: 'PLAY' });
  assert.equal(latePlay, null, 'PLAY after >= 10s pause must consume PLAY and refresh live edge');
  assert.equal(r2.loads.length, 1);
  assert.equal(r2.loads[0].autoplay, true);
});

// REGRESSION LOCK: LOCK-004 (Unsolicited CAF PAUSE revives watchdog; explicit PAUSE stays suspended)
test('unsolicited CAF PAUSE followed by BUFFERING revives buffering watchdog, while explicit PAUSE stays suspended', () => {
  const r = bootReceiver();
  r.sendLoad(sampleLoadRequest());
  r.setPlayerState('PLAYING');
  r.setCurrentTimeSec(12);
  r.emit('PLAYING');

  // Spurious CAF EventType.PAUSE (no MessageType.PAUSE) followed by BUFFERING.
  r.setPlayerState('PAUSED');
  r.emit('PAUSE', { ended: false });
  assert.equal(r.elements.get('statusText').textContent, 'Paused');

  r.setPlayerState('BUFFERING');
  r.emit('BUFFERING');
  assert.equal(r.elements.get('statusText').textContent, 'Buffering');

  // Watchdog must be alive: 25s stall + 2s backoff triggers reconnect.
  r.clock.advance(24999);
  assert.equal(r.loads.length, 0);
  r.clock.advance(1);
  assert.equal(r.elements.get('statusText').textContent, 'Reconnecting...');
  r.clock.advance(2000);
  assert.equal(r.loads.length, 1);

  // Explicit MessageType.PAUSE must NOT be undone by a late BUFFERING event.
  r.setPlayerState('PLAYING');
  r.emit('PLAYING');
  r.sendMessage('PAUSE', {});
  r.setPlayerState('BUFFERING');
  r.emit('BUFFERING');
  r.clock.advance(60000);
  assert.equal(r.loads.length, 1, 'Explicit PAUSE must ignore late BUFFERING and not reconnect');
  assert.equal(r.elements.get('statusText').textContent, 'Paused');
});

test('quick Pause-to-Play under 10s forces fresh reload if paused while buffering, but resumes directly after healthy playback', () => {
  const r = bootReceiver();
  r.sendLoad(sampleLoadRequest());
  r.setPlayerState('PLAYING');
  r.setCurrentTimeSec(20);
  r.emit('PLAYING');

  // Healthy playback: Pause -> 2s -> Play passes PLAY through to CAF without reload.
  r.sendMessage('PAUSE', {});
  r.setPlayerState('PAUSED');
  r.clock.advance(2000);
  const healthyResume = r.sendMessage('PLAY', { type: 'PLAY' });
  assert.ok(healthyResume !== null, 'Healthy short pause should pass PLAY through to CAF');
  assert.equal(r.loads.length, 0);

  // Stalled playback: BUFFERING -> Pause -> 2s -> Play forces fresh reconnect load.
  r.setPlayerState('BUFFERING');
  r.emit('BUFFERING');
  r.sendMessage('PAUSE', {});
  r.setPlayerState('PAUSED');
  r.clock.advance(2000);
  const stalledResume = r.sendMessage('PLAY', { type: 'PLAY' });
  assert.equal(stalledResume, null, 'Short pause after buffering should consume PLAY and issue fresh load');
  assert.equal(r.loads.length, 1);
  assert.equal(r.loads[0].autoplay, true);
});

test('playhead stall watchdog reconnects after 2 consecutive stagnant 10s checks while PLAYING', () => {
  const r = bootReceiver();
  r.sendLoad(sampleLoadRequest());
  r.setPlayerState('PLAYING');
  r.setCurrentTimeSec(42.0);
  r.emit('PLAYING');

  // Advance playhead normally: no reconnect.
  r.setCurrentTimeSec(52.0);
  r.clock.advance(10000);
  assert.equal(r.loads.length, 0);

  // Now freeze playhead at 52.0 for two consecutive 10s checks (20s total).
  r.clock.advance(10000);
  assert.equal(r.loads.length, 0);
  r.clock.advance(10000);
  assert.equal(r.elements.get('statusText').textContent, 'Reconnecting...');
  r.clock.advance(2000);
  assert.equal(r.loads.length, 1);
});

test('teardown EventType.PAUSE during recovery does not cancel reconnect, explicit MessageType.PAUSE does', () => {
  const r = bootReceiver();
  r.sendLoad(sampleLoadRequest());
  r.emit('ERROR');
  assert.equal(r.elements.get('statusText').textContent, 'Reconnecting...');

  // Spurious CAF EventType.PAUSE during waiting/reconnecting must be ignored.
  r.emit('PAUSE', { ended: false });
  r.clock.advance(2000);
  assert.equal(r.loads.length, 1, 'Reconnect must still fire after spurious teardown PAUSE');

  // Spurious PAUSE during reconnecting phase before PLAYING must also be ignored.
  r.emit('PAUSE', { ended: false });
  r.emit('ERROR');
  r.clock.advance(4000);
  assert.equal(r.loads.length, 2);

  // Explicit user PAUSE message immediately suspends and cancels recovery.
  r.emit('ERROR');
  r.sendMessage('PAUSE', {});
  r.clock.advance(60000);
  assert.equal(r.loads.length, 2, 'Explicit user PAUSE must cancel pending recovery');
  assert.equal(r.elements.get('statusText').textContent, 'Paused');
});

test('7-step backoff runs ~109s total before exhausting and 15s sustained playback resets budget', () => {
  const r = bootReceiver();
  r.sendLoad(sampleLoadRequest());
  const expectedDelays = [2000, 4000, 8000, 15000, 20000, 30000, 30000];
  let totalWaited = 0;

  for (let i = 0; i < expectedDelays.length; i++) {
    r.emit('ERROR');
    r.clock.advance(expectedDelays[i] - 1);
    assert.equal(r.loads.length, i);
    r.clock.advance(1);
    assert.equal(r.loads.length, i + 1);
    totalWaited += expectedDelays[i];
  }
  assert.equal(totalWaited, 109000);

  // 8th error exhausts the budget.
  r.emit('ERROR');
  assert.equal(r.elements.get('statusText').textContent, 'Stream unavailable');
  r.clock.advance(60000);
  assert.equal(r.loads.length, 7);

  // Fresh LOAD followed by 15s sustained PLAYING resets retry budget to 2000ms.
  r.sendLoad(sampleLoadRequest());
  r.emit('ERROR');
  r.clock.advance(2000);
  assert.equal(r.loads.length, 8);
  r.setPlayerState('PLAYING');
  r.setCurrentTimeSec(1);
  r.emit('PLAYING');
  r.setCurrentTimeSec(11);
  r.clock.advance(10000);
  r.setCurrentTimeSec(17);
  r.clock.advance(5000);
  // After 15s sustained playing, next error starts back at 2000ms (not 4000ms).
  r.emit('ERROR');
  r.clock.advance(2000);
  assert.equal(r.loads.length, 9);
});

test('CAST-01 sticky clear survives reconnect and distinguishes empty track art from explicit clear', () => {
  const r = bootReceiver();
  r.sendLoad(sampleLoadRequest());
  assert.equal(r.elements.get('artImg').src, 'https://cdn.example/station.jpg');

  // Track with no art while online artwork is enabled (artworkExplicitlyCleared:false)
  // clears current art WITHOUT engaging sticky clear.
  r.sendTrack('sender-1', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Instrumental',
    artworkUrl: '',
    artworkExplicitlyCleared: false
  });
  assert.equal(r.elements.get('artImg').src, '');

  // Next track with artwork renders normally because sticky clear was NOT engaged.
  r.sendTrack('sender-1', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Track 2',
    artworkUrl: 'https://cdn.example/track2.jpg',
    artworkExplicitlyCleared: false
  });
  assert.equal(r.elements.get('artImg').src, 'https://cdn.example/track2.jpg');

  // Explicit privacy clear engages sticky clear and survives reconnects.
  r.sendTrack('sender-1', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Track 2',
    artworkUrl: '',
    artworkExplicitlyCleared: true
  });
  assert.equal(r.elements.get('artImg').src, '');

  // Legacy message omitting flag cannot undo sticky clear.
  r.sendTrack('sender-1', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Track 3',
    artworkUrl: 'https://cdn.example/track3.jpg'
  });
  assert.equal(r.elements.get('artImg').src, '');

  // Reconnect retains cleared artwork.
  r.emit('ERROR');
  r.clock.advance(2000);
  assert.equal(r.elements.get('artImg').src, '');

  // Owner explicitly re-enabling artwork lifts sticky clear.
  r.sendTrack('sender-1', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Track 4',
    artworkUrl: 'https://cdn.example/track4.jpg',
    artworkExplicitlyCleared: false
  });
  assert.equal(r.elements.get('artImg').src, 'https://cdn.example/track4.jpg');
});

test('cloned internal reload request preserves ownerSenderId for subsequent track updates', () => {
  const r = bootReceiver({ cloneLoads: true });
  r.sendLoad(sampleLoadRequest());
  assert.equal(r.elements.get('trackTitle').textContent, 'Radio Nova');

  // Reconnect triggers player.load(request); CAF cloning breaks WeakMap identity.
  r.emit('ERROR');
  r.clock.advance(2000);
  assert.equal(r.loads.length, 1);

  // Original owner must still be authorized to push track updates after cloned reload.
  r.sendTrack('sender-1', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'After Reconnect',
    artist: 'Broadcast Artist',
    artworkUrl: 'https://cdn.example/after.jpg',
    artworkExplicitlyCleared: false
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'After Reconnect');
  assert.equal(r.elements.get('trackArtist').textContent, 'Broadcast Artist');
  assert.equal(r.elements.get('artImg').src, 'https://cdn.example/after.jpg');
});

test('sender disconnect preserves track during 15s grace, allows reconnecting owner adoption, and clears stale metadata after grace', () => {
  const r = bootReceiver();
  r.setSenders([{ senderId: 'sender-1' }]);
  r.sendLoad(sampleLoadRequest());
  r.sendTrack('sender-1', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Bag Lady',
    artist: 'Erykah Badu',
    artworkUrl: 'https://cdn.example/bag-lady.jpg',
    artworkExplicitlyCleared: false
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'Bag Lady');

  // While original owner is connected, another sender cannot hijack metadata.
  r.sendTrack('rogue-2', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Hijacked',
    artist: 'Rogue'
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'Bag Lady');

  // Original phone disconnects transiently (e.g. screen sleep / Wi-Fi roam).
  r.setSenders([]);
  r.emitSystem('SENDER_DISCONNECTED', { senderId: 'sender-1' });
  r.clock.advance(5000);
  assert.equal(r.elements.get('trackTitle').textContent, 'Bag Lady', 'Track must survive brief disconnect');

  // Phone reconnects with a new senderId within 15s and pushes live track update.
  r.setSenders([{ senderId: 'sender-2' }]);
  r.sendTrack('sender-2', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'On & On',
    artist: 'Erykah Badu',
    artworkUrl: 'https://cdn.example/on-and-on.jpg',
    artworkExplicitlyCleared: false
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'On & On');
  assert.equal(r.elements.get('artImg').src, 'https://cdn.example/on-and-on.jpg');

  // Original 15s grace timer must not fire after sender-2 adopted ownership.
  r.clock.advance(20000);
  assert.equal(r.elements.get('trackTitle').textContent, 'On & On');

  // If sender-2 permanently leaves, track clears cleanly after 15s grace.
  r.setSenders([]);
  r.emitSystem('SENDER_DISCONNECTED', { senderId: 'sender-2' });
  r.clock.advance(14999);
  assert.equal(r.elements.get('trackTitle').textContent, 'On & On');
  r.clock.advance(1);
  assert.equal(r.elements.get('trackTitle').textContent, 'Radio Nova');
  assert.equal(r.elements.get('trackArtist').textContent, '');

  // After the 15s grace window has expired, an unrelated sender cannot hijack ownership.
  r.setSenders([{ senderId: 'late-sender-3' }]);
  r.sendTrack('late-sender-3', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Late Hijack',
    artist: 'Unrelated',
    artworkUrl: 'https://cdn.example/late.jpg',
    artworkExplicitlyCleared: false
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'Radio Nova');
  assert.equal(r.elements.get('artImg').src, '');
});

test('takeover within grace window preserves CAST-01 sticky artwork clear', () => {
  const r = bootReceiver();
  r.setSenders([{ senderId: 'sender-1' }]);
  r.sendLoad(sampleLoadRequest());
  r.sendTrack('sender-1', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Private Track',
    artworkUrl: '',
    artworkExplicitlyCleared: true
  });
  assert.equal(r.elements.get('artImg').src, '');

  r.setSenders([]);
  r.emitSystem('SENDER_DISCONNECTED', { senderId: 'sender-1' });
  r.clock.advance(3000);

  // Takeover message itself must not lift CAST-01 sticky clear.
  r.setSenders([{ senderId: 'sender-2' }]);
  r.sendTrack('sender-2', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Takeover Track',
    artworkUrl: 'https://cdn.example/leaked.jpg',
    artworkExplicitlyCleared: false
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'Takeover Track');
  assert.equal(r.elements.get('artImg').src, '');
});

test('same-ID owner reconnecting before 15s prevents timer clear and resumes track updates', () => {
  const r = bootReceiver();
  r.setSenders([{ senderId: 'sender-1' }]);
  r.sendLoad(sampleLoadRequest());
  r.sendTrack('sender-1', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Steady Track',
    artist: 'Original Artist',
    artworkUrl: 'https://cdn.example/steady.jpg',
    artworkExplicitlyCleared: false
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'Steady Track');

  r.setSenders([]);
  r.emitSystem('SENDER_DISCONNECTED', { senderId: 'sender-1' });
  r.clock.advance(5000);

  // Same sender ID returns to the CAF roster before the 15s grace timer fires.
  r.setSenders([{ senderId: 'sender-1' }]);
  r.clock.advance(15000);
  assert.equal(
    r.elements.get('trackTitle').textContent,
    'Steady Track',
    'Grace timer must not clear track when owner senderId is back in roster'
  );

  // Subsequent track updates from the same owner senderId must be accepted.
  r.sendTrack('sender-1', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Next Live Track',
    artist: 'Next Artist',
    artworkUrl: 'https://cdn.example/next.jpg',
    artworkExplicitlyCleared: false
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'Next Live Track');
  assert.equal(r.elements.get('artImg').src, 'https://cdn.example/next.jpg');
});

test('ownerToken allows owner reconnect with new senderId after 15s grace without leaking token or lifting CAST-01', () => {
  const r = bootReceiver();
  const token = 'owner-token-1234567890abcdef';
  r.setSenders([{ senderId: 'sender-1' }]);
  const req = sampleLoadRequest();
  req.media.customData.ownerToken = token;
  r.sendLoad(req);

  // Receiver must strip ownerToken from customData so CAF never exposes it to other senders.
  assert.equal('ownerToken' in req.media.customData, false);

  r.sendTrack('sender-1', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Private Before Sleep',
    artworkUrl: '',
    artworkExplicitlyCleared: true,
    ownerToken: token
  });
  assert.equal(r.elements.get('artImg').src, '');

  // Phone sleeps; during the 15s grace window, an unauthenticated or wrong-token
  // sender must STILL be rejected when session.ownerToken is set.
  r.setSenders([]);
  r.emitSystem('SENDER_DISCONNECTED', { senderId: 'sender-1' });
  r.clock.advance(3000);
  r.setSenders([{ senderId: 'rogue-in-grace' }]);
  r.sendTrack('rogue-in-grace', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'In-Grace Hijack Attempt',
    artworkUrl: 'https://cdn.example/hijacked.jpg',
    artworkExplicitlyCleared: false
  });
  assert.equal(
    r.elements.get('trackTitle').textContent,
    'Private Before Sleep',
    'Tokenless sender must not hijack ownership during grace window when ownerToken is set'
  );
  r.sendTrack('rogue-in-grace', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Wrong Token In Grace',
    ownerToken: 'wrong-token-000000000000'
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'Private Before Sleep');

  // Phone remains asleep past 15s grace (60s total); grace timer clears stale track.
  r.setSenders([]);
  r.clock.advance(57000);
  assert.equal(r.elements.get('trackTitle').textContent, 'Radio Nova');

  // Rogue sender with wrong token after grace is still rejected.
  r.setSenders([{ senderId: 'rogue-9' }]);
  r.sendTrack('rogue-9', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Spoofed',
    ownerToken: 'wrong-token-000000000000'
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'Radio Nova');

  // Original phone resumes with a brand-new senderId echoing ownerToken.
  // Takeover succeeds even past grace, while CAST-01 sticky clear stays intact on takeover.
  r.setSenders([{ senderId: 'sender-new-42' }]);
  r.sendTrack('sender-new-42', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Resumed After Sleep',
    artist: 'Live DJ',
    artworkUrl: 'https://cdn.example/should-not-leak.jpg',
    artworkExplicitlyCleared: false,
    ownerToken: token
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'Resumed After Sleep');
  assert.equal(r.elements.get('trackArtist').textContent, 'Live DJ');
  assert.equal(r.elements.get('artImg').src, '');

  // Subsequent track from the now-adopted owner works normally (and can lift clear if requested).
  r.sendTrack('sender-new-42', {
    stationId: 'nova',
    stationName: 'Radio Nova',
    title: 'Second Track After Resume',
    artworkUrl: 'https://cdn.example/allowed.jpg',
    artworkExplicitlyCleared: false,
    ownerToken: token
  });
  assert.equal(r.elements.get('trackTitle').textContent, 'Second Track After Resume');
  assert.equal(r.elements.get('artImg').src, 'https://cdn.example/allowed.jpg');
});
