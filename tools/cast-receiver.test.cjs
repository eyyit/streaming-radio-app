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
  const customListeners = new Map();
  const loads = [];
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
    addEventListener() {},
    getDeviceCapabilities: () => ({ DISPLAY_SUPPORTED: true }),
    getSenders: () => [],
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
