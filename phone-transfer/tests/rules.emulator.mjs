// Exercise authorization with the local Realtime Database rules engine.
import assert from 'node:assert/strict';
import {randomBytes} from 'node:crypto';
import {readFile} from 'node:fs/promises';

const host = process.env.FIREBASE_DATABASE_EMULATOR_HOST;
if (!host || !/^(127\.0\.0\.1|localhost):\d+$/.test(host)) {
  throw new Error('Local Firebase emulator required.');
}
const base = `http://${host}`;

const jwt = uid => {
  const encode = value => Buffer.from(JSON.stringify(value)).toString('base64url');
  const issuedAt = Math.floor(Date.now() / 1000);
  const header = encode({alg: 'none', typ: 'JWT'});
  const claims = encode({
    sub: uid,
    user_id: uid,
    iat: issuedAt,
    exp: issuedAt + 3600,
    aud: 'demo-phone-transfer',
    iss: 'https://securetoken.google.com/demo-phone-transfer',
    firebase: {sign_in_provider: 'anonymous'},
  });
  return `${header}.${claims}.`;
};

async function call(path, uid, method = 'GET', data) {
  const endpoint = new URL(`${base}/${path}.json`);
  endpoint.searchParams.set('ns', 'demo-phone-transfer-default-rtdb');
  const headers = {'Content-Type': 'application/json'};
  if (uid === 'admin') {
    headers.Authorization = 'Bearer owner';
  } else {
    endpoint.searchParams.set('auth', jwt(uid));
  }
  const request = {method, headers};
  if (data !== undefined) request.body = JSON.stringify(data);
  return fetch(endpoint, request);
}

const ok = async promise => {
  const response = await promise;
  assert.equal(response.ok, true, await response.text());
};

const denied = async promise => {
  const response = await promise;
  assert.equal(response.status, 401, await response.text());
};

function authorizationScenario() {
  const sessionId = randomBytes(32).toString('hex');
  const secret = randomBytes(32).toString('hex');
  const wrongSecret = secret === '0'.repeat(64) ? '1'.repeat(64) : '0'.repeat(64);
  const ownerUid = `owner-${sessionId}`;
  const phoneUid = `phone-${sessionId}`;
  const outsiderUid = `outsider-${sessionId}`;
  const transferPath = `transfers/${sessionId}`;
  const claimPath = `claims/${sessionId}`;
  const record = () => {
    const createdAt = Date.now();
    return {
      ownerUid,
      claimSecret: secret,
      createdAt,
      expiresAt: createdAt + 290000,
      status: 'waiting',
    };
  };
  return {
    ownerUid,
    phoneUid,
    outsiderUid,
    secret,
    wrongSecret,
    transferPath,
    claimPath,
    unrelatedPath: `transfers/${sessionId === '0'.repeat(64) ? '1'.repeat(64) : '0'.repeat(64)}`,
    record,
    claim: {phoneUid, secret},
    deletion: {[transferPath]: null, [claimPath]: null},
    owner: (path, method = 'GET', data) => call(path, ownerUid, method, data),
    phone: (path, method = 'GET', data) => call(path, phoneUid, method, data),
    outsider: (path, method = 'GET', data) => call(path, outsiderUid, method, data),
  };
}

async function establishPair(scenario) {
  const waitingTransfer = scenario.record();
  await ok(scenario.owner(scenario.transferPath, 'PUT', waitingTransfer));
  await ok(scenario.phone(scenario.claimPath, 'PUT', scenario.claim));
  return waitingTransfer;
}

async function assertPairRemoved(scenario) {
  for (const path of [scenario.transferPath, scenario.claimPath]) {
    const response = await call(path, 'admin');
    assert.equal(response.status, 200);
    assert.equal(await response.json(), null, `Expected deletion at ${path}`);
  }
}

let count = 0;
const run = async (name, task) => {
  const scenario = authorizationScenario();
  try {
    await task(scenario);
  } finally {
    // Remove only this scenario's records, including after an assertion fails.
    await ok(call('', 'admin', 'PATCH', scenario.deletion));
  }
  count += 1;
  console.log(`PASS ${name}`);
};

const rules = JSON.parse(
  await readFile(new URL('../database.rules.json', import.meta.url), 'utf8'),
);
await ok(call('.settings/rules', 'admin', 'PUT', rules));

await run('deny root/list/unpaired and wrong identity creation', async scenario => {
  const {owner, outsider, transferPath, record} = scenario;
  await denied(owner(''));
  await denied(owner('transfers'));
  await denied(outsider(transferPath, 'PUT', record()));
});

await run('timestamps, lifetime, unknown fields and missing schema', async scenario => {
  const {owner, ownerUid, transferPath, record} = scenario;
  const waitingTransfer = record();
  const invalidRecords = [
    {...waitingTransfer, createdAt: waitingTransfer.createdAt + 60000},
    {...waitingTransfer, expiresAt: waitingTransfer.createdAt + 400000},
    {...waitingTransfer, extra: 1},
    {ownerUid},
  ];
  for (const invalidRecord of invalidRecords) {
    await denied(owner(transferPath, 'PUT', invalidRecord));
  }
});

await run('secret capability required and cross-session access denied', async scenario => {
  const {
    owner, phone, outsider, phoneUid, outsiderUid, secret, wrongSecret,
    transferPath, claimPath, unrelatedPath, record, claim,
  } = scenario;
  await ok(owner(transferPath, 'PUT', record()));
  await denied(phone(transferPath));
  await denied(phone(claimPath, 'PUT', {phoneUid, secret: wrongSecret}));
  await denied(phone(claimPath, 'PUT', {phoneUid: outsiderUid, secret}));
  await ok(phone(claimPath, 'PUT', claim));
  await ok(phone(transferPath));
  await denied(outsider(claimPath, 'PUT', {phoneUid: outsiderUid, secret}));
  await denied(phone(unrelatedPath));
});

await run('immutable metadata, schema and oversize payload fail', async scenario => {
  const waitingTransfer = await establishPair(scenario);
  const {owner, phone, transferPath} = scenario;
  const submission = {
    ...waitingTransfer,
    status: 'submitted',
    payload: {kind: 'file', value: 'x', name: ''},
  };
  const credentialUrl = new URL('https://example.org/a.m3u');
  credentialUrl.username = 'fixture';
  for (const value of ['http://example.org/a.m3u', credentialUrl.href]) {
    await denied(phone(transferPath, 'PUT', {
      ...submission,
      payload: {kind: 'url', value, name: ''},
    }));
  }
  const invalidSubmissions = [
    {...submission, expiresAt: waitingTransfer.expiresAt + 1},
    {...submission, ownerUid: scenario.outsiderUid},
    {...submission, claimSecret: scenario.wrongSecret},
    {...submission, createdAt: waitingTransfer.createdAt - 1},
    {...submission, payload: {kind: 'file', value: 'x'.repeat(1048577), name: ''}},
    {...submission, payload: {kind: 'url', value: 'https://x/' + 'x'.repeat(4096), name: ''}},
    {...submission, payload: {kind: 'file', value: 'x', name: 'x'.repeat(513)}},
    {...submission, payload: {kind: 'file', value: 'x', name: '', extra: 1}},
  ];
  for (const invalidSubmission of invalidSubmissions) {
    await denied(phone(transferPath, 'PUT', invalidSubmission));
  }
  await denied(owner(transferPath, 'PUT', submission));
});

await run('maximum file, Unicode and one-use submit', async scenario => {
  const waitingTransfer = await establishPair(scenario);
  const {phone, transferPath} = scenario;
  const maximumSubmission = {
    ...waitingTransfer,
    status: 'submitted',
    payload: {kind: 'file', value: 'x'.repeat(1048576), name: '日本語'},
  };
  await ok(phone(transferPath, 'PUT', maximumSubmission));
  await denied(phone(transferPath, 'PUT', maximumSubmission));
});

await run('unrelated deletion denied; pair atomic delete succeeds', async scenario => {
  const waitingTransfer = await establishPair(scenario);
  const {phone, outsider, transferPath, claimPath, deletion} = scenario;
  await ok(phone(transferPath, 'PUT', {
    ...waitingTransfer,
    status: 'submitted',
    payload: {kind: 'file', value: 'x', name: ''},
  }));
  await denied(outsider(transferPath, 'DELETE'));
  await denied(outsider(claimPath, 'DELETE'));
  await ok(phone('', 'PATCH', deletion));
  await assertPairRemoved(scenario);
});

await run('expired read/claim/submit denied; paired cleanup permitted', async scenario => {
  const {owner, phone, transferPath, claimPath, claim, deletion, record} = scenario;
  const expiredAt = Date.now() - 100000;
  const expiredTransfer = {
    ...record(),
    createdAt: expiredAt - 300000,
    expiresAt: expiredAt,
  };
  await ok(call(transferPath, 'admin', 'PUT', expiredTransfer));
  await ok(call(claimPath, 'admin', 'PUT', claim));
  await denied(owner(transferPath));
  await denied(phone(claimPath));
  await denied(phone(claimPath, 'PUT', claim));
  await denied(phone(transferPath, 'PUT', {
    ...expiredTransfer,
    status: 'submitted',
    payload: {kind: 'file', value: 'x', name: ''},
  }));
  await ok(phone('', 'PATCH', deletion));
  await assertPairRemoved(scenario);
});

await run('stale claim blocks ID reuse', async scenario => {
  const {owner, phone, transferPath, claimPath, claim, record} = scenario;
  await ok(call(claimPath, 'admin', 'PUT', claim));
  await denied(owner(transferPath, 'PUT', record()));
  await ok(phone(claimPath, 'DELETE'));
});

await run('canonical HTTPS URL and query at sign are accepted', async scenario => {
  const waitingTransfer = await establishPair(scenario);
  const {owner, phone, transferPath, deletion} = scenario;
  await ok(phone(transferPath, 'PUT', {
    ...waitingTransfer,
    status: 'submitted',
    payload: {
      kind: 'url',
      value: 'https://xn--mnich-kva.example/a%20playlist.m3u?label=@radio',
      name: '',
    },
  }));
  await ok(owner('', 'PATCH', deletion));
  await assertPairRemoved(scenario);
});

console.log(`${count} actual RTDB rules scenarios passed`);
