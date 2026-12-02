import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import vm from 'node:vm';
import {pairing, payload, LIMIT} from '../public/protocol.mjs';

const browserAppPath = process.env.APP_FILE || new URL('../public/app.mjs', import.meta.url);
const browserAppSource = readFileSync(browserAppPath, 'utf8')
  .split(/\r?\n/)
  .filter(line => !line.startsWith('import '))
  .join('\n');
const transferStorageKey = 'streaming-radio-phone-transfer-v1';
const participantSessionIds = ['1'.repeat(64), '2'.repeat(64), '3'.repeat(64)];
const participantSessionSecrets = ['a'.repeat(64), 'b'.repeat(64), 'c'.repeat(64)];
const transferTestNow = 1_800_000_000_000;
const pause = () => new Promise(resolve => setImmediate(resolve));

class FakeLocks {
  owner = null;
  request(tab, _name, options, callback) {
    return Promise.resolve().then(() => {
      if (options.ifAvailable && this.owner !== null) return callback(null);
      this.owner = tab;
      let ownershipResult;
      try { ownershipResult = callback({name: 'fake-lock'}); }
      catch (error) { this.owner = null; throw error; }
      return Promise.resolve(ownershipResult).finally(() => {
        if (this.owner === tab) this.owner = null;
      });
    });
  }
  destroyTab(tab) { if (this.owner === tab) this.owner = null; }
}

function harness() {
  const sharedBrowserStorage = new Map();
  const sharedTabLocks = new FakeLocks();
  function boot(index, options = {}) {
    const browserElements = new Map();
    const authWaiters = [];
    const deleteWaiters = [];
    const submitWaiters = [];
    let now = transferTestNow;
    let remote = {status: 'waiting', expiresAt: now + 300000};
    const timers = [];
    const historyWrites = [];
    const privacyLink = {};
    let deletionCount = 0;
    let submissionCount = 0;
    let storageFailures = 0;
    let resolveTransferReady;
    const transferReady = new Promise(resolve => { resolveTransferReady = resolve; });
    let databaseRequestCount = 0;
    let storageReadCount = 0;
    let storageWriteCount = 0;
    let claimFailurePending = Boolean(options.failClaim);
    const localStorage = {
      getItem(key) { storageReadCount += 1; return sharedBrowserStorage.get(key) ?? null; },
      setItem(key, value) {
        storageWriteCount += 1;
        if (storageFailures > 0) {
          storageFailures -= 1;
          throw new Error('simulated storage failure');
        }
        sharedBrowserStorage.set(key, value);
      },
    };
    const parents = {
      'url-fields': 'form', url: 'url-fields', 'file-details': 'form',
      filename: 'file-details', filesize: 'file-details', name: 'form',
      'file-note': 'form', send: 'form', or: 'form', choose: 'form', file: 'form',
      'recover-file': 'error', 'recover-url': 'error', 'error-detail': 'error',
      'sent-name': 'sent',
    };
    const document = {
      activeElement: null,
      getElementById(id) {
        if (!browserElements.has(id)) {
          const listeners = new Map();
          const attributes = new Map();
          browserElements.set(id, {
            id, hidden: false, textContent: '', value: '', disabled: false,
            files: [], listeners, classList: {toggle() {}},
            addEventListener(type, fn) { listeners.set(type, fn); }, click() {},
            querySelector() { return id === 'privacy' ? privacyLink : null; },
            setAttribute(name, value) { attributes.set(name, String(value)); },
            getAttribute(name) { return attributes.get(name) ?? null; },
            removeAttribute(name) { attributes.delete(name); },
            focus() { document.activeElement = this; },
            contains(element) {
              for (let current = element?.id; current; current = parents[current]) {
                if (current === id) return true;
              }
              return false;
            },
          });
        }
        return browserElements.get(id);
      },
    };
    Object.keys(parents).forEach(id => document.getElementById(id));
    const browserContext = {
      console,
      rawConfig: {enabled: true, apiKey: 'x', databaseUrl: 'https://example.firebaseio.com'},
      Date: class extends Date { static now() { return now; } },
      URL, URLSearchParams, TextDecoder, localStorage, document,
      location: {hash: `#s=${participantSessionIds[index]}&k=${participantSessionSecrets[index]}`, pathname: '/transfer', search: ''},
      history: {replaceState(_state, _unused, address) {
        historyWrites.push(address);
        browserContext.location.hash = '';
      }},
      setTimeout(callback, delay) { timers.push({callback, delay}); },
      navigator: options.unsupported ? {} : {
        locks: {request: (name, config, fn) => sharedTabLocks.request(index, name, config, fn)},
      },
      configuration: value => value,
      pairing,
      jsonRequest() { return new Promise((resolve, reject) => authWaiters.push({resolve, reject})); },
      async databaseRequest(_config, _token, path, method, value) {
        databaseRequestCount += 1;
        if (path.startsWith('claims/') && claimFailurePending) {
          claimFailurePending = false;
          throw new Error('simulated claims write failure');
        }
        if (path.startsWith('transfers/') && method === 'PUT') {
          submissionCount += 1;
          if (options.holdSubmission) {
            await new Promise((resolve, reject) => submitWaiters.push({resolve, reject}));
          }
          remote = value;
          if (options.loseSubmissionResponse) throw new Error('response lost');
          return value;
        }
        if (path.startsWith('transfers/')) {
          resolveTransferReady(remote);
          return remote;
        }
        return null;
      },
      async removePair() {
        deletionCount += 1;
        if (options.holdDeletion) {
          await new Promise((resolve, reject) => deleteWaiters.push({resolve, reject}));
        }
      },
      LIMIT, payload,
    };
    vm.runInNewContext(browserAppSource, browserContext, {filename: `tab-${index}-app.mjs`});
    return {
      id: index, elements: browserElements, authWaiters, transferReady, localStorage,
      deleteWaiters, submitWaiters, timers, privacyLink, historyWrites,
      get activeElement() { return document.activeElement; },
      advanceTime(milliseconds) { now += milliseconds; },
      get hash() { return browserContext.location.hash; },
      get deletions() { return deletionCount; },
      get submissions() { return submissionCount; },
      failStorageWrites(count = 1) { storageFailures = count; },
      runTimers(delay) {
        const ready = timers.filter(timer => timer.delay === delay);
        for (const timer of ready) {
          timers.splice(timers.indexOf(timer), 1);
          timer.callback();
        }
      },
      get reads() { return storageReadCount; }, get writes() { return storageWriteCount; },
      get databaseCalls() { return databaseRequestCount; },
    };
  }
  return {storage: sharedBrowserStorage, locks: sharedTabLocks, boot};
}

async function until(predicate, message) {
  for (let pollAttempt = 0; pollAttempt < 20; pollAttempt += 1) {
    if (predicate()) return;
    await pause();
  }
  assert.fail(message);
}

function resolveAuth(tab, index) {
  assert.equal(tab.authWaiters.length, 1);
  tab.authWaiters[0].resolve({idToken: `token-${index}`, localId: `user-${index}`, refreshToken: `refresh-${index}`});
}

test('second tab is denied before storage and signup while first is starting', async () => {
  const browserFixture = harness();
  const owningParticipant = browserFixture.boot(0);
  await until(() => owningParticipant.authWaiters.length === 1, 'first tab did not reach signup');
  const blockedParticipant = browserFixture.boot(1);
  await pause();
  assert.equal(blockedParticipant.authWaiters.length, 0, 'blocked tab must not authenticate');
  assert.equal(blockedParticipant.reads, 0, 'blocked tab must not read storage');
  assert.equal(blockedParticipant.writes, 0, 'blocked tab must not write storage');
  assert.equal(blockedParticipant.databaseCalls, 0, 'blocked tab must not make database requests');
  assert.equal(blockedParticipant.elements.get('form').hidden, true);
  resolveAuth(owningParticipant, 0);
  await owningParticipant.transferReady;
});

test('lock remains owned after startup finishes', async () => {
  const browserFixture = harness();
  const owningParticipant = browserFixture.boot(0);
  await until(() => owningParticipant.authWaiters.length === 1, 'first tab did not reach signup');
  resolveAuth(owningParticipant, 0);
  await owningParticipant.transferReady;
  const blockedParticipant = browserFixture.boot(1);
  await pause();
  assert.equal(blockedParticipant.authWaiters.length, 0);
  assert.equal(blockedParticipant.reads, 0);
  assert.equal(blockedParticipant.databaseCalls, 0);
  assert.equal(browserFixture.locks.owner, 0);
});

test('startup failure keeps lock through retry cleanup', async () => {
  const browserFixture = harness();
  const owningParticipant = browserFixture.boot(0, {failClaim: true});
  await until(() => owningParticipant.authWaiters.length === 1, 'first tab did not reach signup');
  resolveAuth(owningParticipant, 0);
  await until(() => owningParticipant.elements.get('cancel')?.textContent === 'Retry cleanup', 'retry cleanup was not shown');
  assert.equal(owningParticipant.elements.get('cancel').textContent, 'Retry cleanup');
  const blockedParticipant = browserFixture.boot(1);
  await pause();
  assert.equal(blockedParticipant.authWaiters.length, 0, 'cleanup retry must keep tab lock');
  assert.equal(blockedParticipant.reads, 0);
  assert.equal(blockedParticipant.writes, 0);
  assert.equal(blockedParticipant.databaseCalls, 0);
  await owningParticipant.elements.get('cancel').listeners.get('click')();
  assert.equal(browserFixture.locks.owner, 0, 'cleanup completion does not release the tab lock');
});

test('unsupported browsers fail closed before storage and authentication', async () => {
  const browserFixture = harness();
  const unsupportedParticipant = browserFixture.boot(0, {unsupported: true});
  await pause();
  assert.equal(unsupportedParticipant.reads, 0);
  assert.equal(unsupportedParticipant.writes, 0);
  assert.equal(unsupportedParticipant.databaseCalls, 0);
  assert.equal(unsupportedParticipant.authWaiters.length, 0);
  assert.equal(unsupportedParticipant.elements.get('form').hidden, true);
  assert.match(unsupportedParticipant.elements.get('status').textContent, /cannot safely manage/i);
});

test('tab destruction releases lock and next tab preserves old cleanup records', async () => {
  const browserFixture = harness();
  const retainedSessionId = 'f'.repeat(64);
  browserFixture.storage.set(transferStorageKey, JSON.stringify({refreshToken: 'existing-refresh', pending: [{id: retainedSessionId, expiresAt: transferTestNow + 300000}]}));
  const owningParticipant = browserFixture.boot(0);
  await until(() => owningParticipant.authWaiters.length === 1, 'first tab did not reach token refresh');
  browserFixture.locks.destroyTab(0);
  const successorParticipant = browserFixture.boot(1);
  await until(() => successorParticipant.authWaiters.length === 1, 'new tab did not reach token refresh');
  resolveAuth(successorParticipant, 1);
  await successorParticipant.transferReady;
  const retainedJournal = JSON.parse(browserFixture.storage.get(transferStorageKey));
  assert.deepEqual(retainedJournal.pending.map(item => item.id).sort(), [retainedSessionId, participantSessionIds[1]].sort());
});

async function connectedTab(fixture, options = {}) {
  const tab = fixture.boot(0, options);
  await until(() => tab.authWaiters.length === 1, 'tab did not reach signup');
  resolveAuth(tab, 0);
  await tab.transferReady;
  await pause();
  return tab;
}

test('terminal cleanup holds ownership through deletion and journal persistence', async () => {
  const fixture = harness();
  const tab = await connectedTab(fixture, {holdDeletion: true});
  const closing = tab.elements.get('cancel').listeners.get('click')();
  await until(() => tab.deleteWaiters.length === 1, 'cleanup did not start');
  tab.runTimers(0);
  await pause();
  assert.equal(fixture.locks.owner, 0);
  assert.equal(JSON.parse(fixture.storage.get(transferStorageKey)).pending.length, 1);
  const blocked = fixture.boot(1);
  await pause();
  assert.equal(blocked.reads, 0);
  assert.equal(blocked.authWaiters.length, 0);

  tab.deleteWaiters[0].resolve();
  await closing;
  assert.equal(fixture.locks.owner, 0, 'release waits for the terminal task to settle');
  assert.deepEqual(JSON.parse(fixture.storage.get(transferStorageKey)).pending, []);
  tab.runTimers(0);
  await until(() => fixture.locks.owner === null, 'terminal cleanup did not release ownership');

  const successor = fixture.boot(2);
  await until(() => successor.authWaiters.length === 1, 'next tab could not acquire ownership');
  const writes = tab.writes;
  await tab.elements.get('cancel').listeners.get('click')();
  assert.equal(tab.writes, writes, 'closed tab must not write after handing over ownership');
  assert.equal(tab.deletions, 1);
});

test('failed journal persistence retains lock and retries locally after remote deletion', async () => {
  const fixture = harness();
  const tab = await connectedTab(fixture);
  tab.failStorageWrites();
  await tab.elements.get('cancel').listeners.get('click')();
  tab.runTimers(0);
  await pause();
  assert.equal(fixture.locks.owner, 0);
  assert.equal(tab.deletions, 1);
  assert.equal(JSON.parse(fixture.storage.get(transferStorageKey)).pending.length, 1);
  assert.match(tab.elements.get('status').textContent, /cleanup is pending/i);
  const blocked = fixture.boot(1);
  await pause();
  assert.equal(blocked.reads, 0);

  await tab.elements.get('cancel').listeners.get('click')();
  assert.equal(tab.deletions, 1, 'deleted claims cannot authorize a second remote deletion');
  assert.deepEqual(JSON.parse(fixture.storage.get(transferStorageKey)).pending, []);
  tab.runTimers(0);
  await until(() => fixture.locks.owner === null, 'persisted cleanup did not release ownership');
});

test('failed remote cleanup retains credentials and lock until retry succeeds', async () => {
  const fixture = harness();
  const tab = await connectedTab(fixture, {holdDeletion: true});
  const closing = tab.elements.get('cancel').listeners.get('click')();
  tab.deleteWaiters[0].reject(new Error('offline'));
  await closing;
  tab.runTimers(0);
  await pause();
  assert.equal(fixture.locks.owner, 0);
  assert.equal(JSON.parse(fixture.storage.get(transferStorageKey)).pending.length, 1);
  const retry = tab.elements.get('cancel').listeners.get('click')();
  tab.deleteWaiters[1].resolve();
  await retry;
  assert.equal(tab.deletions, 2);
  tab.runTimers(0);
  await until(() => fixture.locks.owner === null, 'successful retry did not release ownership');
});

test('submission keeps ownership until terminal cleanup', async () => {
  const fixture = harness();
  const tab = await connectedTab(fixture);
  tab.elements.get('url').value = 'https://example.org/list.m3u';
  await tab.elements.get('form').listeners.get('submit')({preventDefault() {}});
  tab.runTimers(0);
  await pause();
  assert.equal(tab.submissions, 1);
  assert.equal(fixture.locks.owner, 0);
  assert.equal(JSON.parse(fixture.storage.get(transferStorageKey)).pending.length, 1);
});

test('privacy opens separately and stripped capabilities stay out of history and storage', async () => {
  const fixture = harness();
  const tab = await connectedTab(fixture);
  assert.equal(tab.privacyLink.target, '_blank');
  assert.equal(tab.privacyLink.rel, 'noopener noreferrer');
  assert.equal(tab.hash, '');
  assert.deepEqual(tab.historyWrites, ['/transfer']);
  assert.equal(fixture.storage.get(transferStorageKey).includes(participantSessionSecrets[0]), false);
  const blocked = fixture.boot(1);
  await pause();
  assert.match(blocked.elements.get('status').textContent, /rescan the active QR code/i);
  assert.throws(() => pairing(''), /rescan the active QR code/i);
});

test('file validation rejects NUL bytes and malformed Unicode without losing a live transfer', async () => {
  for (const value of ['#EXTM3U\n#bad\u0000\nhttps://example.org/live', 'https://example.org/live\n\ud800']) {
    assert.throws(() => payload('file', value), /UTF-8|NUL/);
  }
  assert.throws(() => payload('file', 'https://example.org/live', 'bad\u0000name'));
  const fixture = harness();
  const tab = await connectedTab(fixture);
  const file = {
    name: 'invalid.m3u',
    size: 64,
    arrayBuffer: async () => new TextEncoder().encode('#EXTM3U\n#bad\u0000\nhttps://example.org/live').buffer,
  };
  tab.elements.get('file').files = [file];
  tab.elements.get('file').listeners.get('change')();
  await tab.elements.get('form').listeners.get('submit')({preventDefault() {}});
  assert.equal(tab.submissions, 0);
  assert.equal(fixture.locks.owner, 0);
  assert.equal(tab.elements.get('error').hidden, false);
  assert.match(tab.elements.get('error-detail').textContent, /NUL/);
  tab.elements.get('recover-url').listeners.get('click')();
  assert.equal(tab.elements.get('form').hidden, false);
});

test('file station limit accepts 500 rows and rejects 501 including duplicates with every line ending', () => {
  for (const separator of ['\n', '\r\n', '\r']) {
    const rows = Array(500).fill('https://example.org/live');
    const atLimit = ['\uFEFF#EXTM3U', ...rows].join(separator);
    assert.equal(payload('file', atLimit).value, atLimit);
    assert.throws(() => payload('file', atLimit + separator + rows[0]), /500/);
    assert.throws(() => payload('file', atLimit + separator + '  #EXT-X-TARGETDURATION:6'), /HLS/);
    assert.equal(payload('file', atLimit + separator + '# comment' + separator + 'relative.mp3').value,
      atLimit + separator + '# comment' + separator + 'relative.mp3');
  }
  assert.equal(payload('file', '#EXTM3U\r# comment\nhttps://example.org/live\r\n').kind, 'file');
  assert.equal(payload('file', '#EXTM3U\n# \ud83d\udcfb\nhttps://example.org/live').kind, 'file');
});

test('oversized file reports the size limit before reading or sending its contents', async () => {
  const fixture = harness();
  const tab = await connectedTab(fixture);
  let reads = 0;
  const file = {
    name: 'large.m3u', size: LIMIT + 1,
    async arrayBuffer() { reads += 1; throw new Error('must not read oversized file'); },
  };
  tab.elements.get('url').focus();
  tab.elements.get('file').files = [file];
  tab.elements.get('file').listeners.get('change')();
  assert.equal(tab.activeElement, tab.elements.get('heading'));
  assert.match(tab.elements.get('file-note').textContent, /Ready to send to car/);
  assert.doesNotMatch(tab.elements.get('file-note').textContent, /saved/i);
  tab.elements.get('send').focus();

  await tab.elements.get('form').listeners.get('submit')({preventDefault() {}});
  assert.equal(reads, 0);
  assert.equal(tab.submissions, 0);
  assert.equal(tab.elements.get('error').hidden, false);
  assert.match(tab.elements.get('status').textContent, /too large.*1 MiB/i);
  assert.doesNotMatch(tab.elements.get('status').textContent, /empty|not a station list|invalid/i);
  assert.match(tab.elements.get('error-detail').textContent, /1 MiB/);
  assert.equal(tab.elements.get('file').getAttribute('aria-invalid'), 'true');
  assert.equal(tab.elements.get('form').getAttribute('aria-busy'), 'false');
  assert.equal(tab.activeElement, tab.elements.get('heading'));

  tab.elements.get('recover-url').focus();
  tab.elements.get('recover-url').listeners.get('click')();
  assert.equal(tab.elements.get('error').hidden, true);
  assert.equal(tab.activeElement, tab.elements.get('heading'));
  assert.equal(tab.elements.get('file').getAttribute('aria-invalid'), null);
});

test('URL errors expose invalid state and clear it on a successful retry', async () => {
  const tab = await connectedTab(harness());
  tab.elements.get('url').value = 'not a URL';
  await tab.elements.get('form').listeners.get('submit')({preventDefault() {}});
  assert.equal(tab.elements.get('url').getAttribute('aria-invalid'), 'true');
  assert.equal(tab.elements.get('form').getAttribute('aria-busy'), 'false');
  assert.equal(tab.elements.get('form').hidden, false);
  tab.elements.get('url').value = 'https://example.org/list.m3u';
  await tab.elements.get('form').listeners.get('submit')({preventDefault() {}});
  assert.equal(tab.elements.get('url').getAttribute('aria-invalid'), null);
  assert.equal(tab.elements.get('sent').hidden, false);
});

test('submitted transfers retain confirmation and cleanup ownership past the pairing deadline', async () => {
  for (const loseSubmissionResponse of [false, true]) {
    const fixture = harness();
    const tab = await connectedTab(fixture, {loseSubmissionResponse});
    tab.elements.get('url').value = 'https://example.org/list.m3u';
    tab.elements.get('send').focus();
    await tab.elements.get('form').listeners.get('submit')({preventDefault() {}});
    assert.equal(tab.activeElement, tab.elements.get('heading'));
    assert.equal(tab.elements.get('heading').textContent, 'Sent to your car');
    tab.advanceTime(300001);
    tab.runTimers(300000);
    await pause();

    assert.equal(tab.deletions, 0, 'the pairing deadline cannot delete a submitted transfer');
    assert.equal(tab.elements.get('sent').hidden, false);
    assert.match(tab.elements.get('status').textContent, /Confirm on the car screen/);
    assert.doesNotMatch(tab.elements.get('status').textContent, /expired/i);
    assert.equal(fixture.locks.owner, 0);
    assert.equal(JSON.parse(fixture.storage.get(transferStorageKey)).pending.length, 1);
    await tab.elements.get('form').listeners.get('submit')({preventDefault() {}});
    assert.equal(tab.submissions, 1, 'submission is one use even if the hidden form fires again');

    tab.elements.get('cancel').focus();
    await tab.elements.get('cancel').listeners.get('click')();
    assert.equal(tab.deletions, 1, 'explicit cleanup remains available after submission');
    assert.equal(tab.activeElement, tab.elements.get('heading'));
    tab.runTimers(0);
    await until(() => fixture.locks.owner === null, 'cleanup did not release the tab');
  }
});

test('expiry waits for active submission and does not expire its successful result', async () => {
  const fixture = harness();
  const tab = await connectedTab(fixture, {holdSubmission: true});
  tab.elements.get('url').value = 'https://example.org/list.m3u';
  const submitting = tab.elements.get('form').listeners.get('submit')({preventDefault() {}});
  assert.equal(tab.elements.get('form').getAttribute('aria-busy'), 'true');
  assert.equal(tab.elements.get('send').disabled, true);
  tab.advanceTime(300001);
  tab.runTimers(300000);
  assert.equal(tab.deletions, 0);
  assert.equal(tab.submitWaiters.length, 1);
  tab.submitWaiters[0].resolve();
  await submitting;
  tab.runTimers(250);
  await pause();
  assert.equal(tab.elements.get('form').getAttribute('aria-busy'), 'false');
  assert.equal(tab.elements.get('sent').hidden, false);
  assert.equal(tab.deletions, 0);
  assert.doesNotMatch(tab.elements.get('status').textContent, /expired/i);
});

test('waiting transfers still expire and move focus out of the hidden form', async () => {
  const fixture = harness();
  const tab = await connectedTab(fixture);
  tab.elements.get('url').focus();
  tab.advanceTime(300001);
  tab.runTimers(300000);
  await pause();
  assert.equal(tab.deletions, 1);
  assert.equal(tab.elements.get('form').hidden, true);
  assert.equal(tab.activeElement, tab.elements.get('heading'));
  assert.match(tab.elements.get('status').textContent, /Transfer expired/);
});
