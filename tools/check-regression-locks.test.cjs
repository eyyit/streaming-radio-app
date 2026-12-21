'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { verifyRegressionLocks } = require('./check-regression-locks.cjs');

const repositoryRoot = path.resolve(__dirname, '..');

function makeFixture(context, registry, files) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'radio-locks-'));
  context.after(() => fs.rmSync(root, { recursive: true, force: true }));
  fs.mkdirSync(path.join(root, 'docs'), { recursive: true });
  fs.writeFileSync(path.join(root, 'docs/REGRESSION-LOCKS.json'), JSON.stringify(registry, null, 2));
  for (const [relPath, contents] of Object.entries(files)) {
    const fullPath = path.join(root, relPath);
    fs.mkdirSync(path.dirname(fullPath), { recursive: true });
    fs.writeFileSync(fullPath, contents);
  }
  return root;
}

test('repository satisfies every registered regression lock', () => {
  const result = verifyRegressionLocks(repositoryRoot);
  assert.ok(result.locks >= 23, 'expected at least 23 registered locks');
  assert.ok(result.checks >= 45, 'expected all locked checks to be verified');
});

test('deleting or @Ignoring a locked Kotlin test fails verification', context => {
  const registry = {
    formatVersion: 1,
    locks: [{
      id: 'LOCK-901',
      domain: 'Test',
      introducedIn: '56.3',
      summary: 'Synthetic Kotlin test lock',
      checks: [{ kind: 'kotlin-test', file: 'app/src/test/SampleTest.kt', test: 'mustStayActive' }]
    }]
  };

  const missingRoot = makeFixture(context, registry, {
    'app/src/test/SampleTest.kt': 'class SampleTest { @Test fun otherTest() {} }\n'
  });
  assert.throws(() => verifyRegressionLocks(missingRoot), err => err.code === 'MISSING_LOCKED_TEST');

  const ignoredRoot = makeFixture(context, registry, {
    'app/src/test/SampleTest.kt': 'class SampleTest {\n  @Ignore("temporarily")\n  @Test\n  fun mustStayActive() {}\n}\n'
  });
  assert.throws(() => verifyRegressionLocks(ignoredRoot), err => err.code === 'SKIPPED_LOCKED_TEST');
});

test('skipping or deleting a locked Node test fails verification', context => {
  const registry = {
    formatVersion: 1,
    locks: [{
      id: 'LOCK-902',
      domain: 'Test',
      introducedIn: '56.3',
      summary: 'Synthetic Node test lock',
      checks: [{ kind: 'node-test', file: 'tools/sample.test.cjs', test: 'stays active' }]
    }]
  };

  const skippedDotRoot = makeFixture(context, registry, {
    'tools/sample.test.cjs': "test.skip('stays active', () => {});\n"
  });
  assert.throws(() => verifyRegressionLocks(skippedDotRoot), err => err.code === 'SKIPPED_LOCKED_TEST');

  const skippedOptRoot = makeFixture(context, registry, {
    'tools/sample.test.cjs': "test('stays active', { skip: true }, () => {});\n"
  });
  assert.throws(() => verifyRegressionLocks(skippedOptRoot), err => err.code === 'SKIPPED_LOCKED_TEST');
});

test('numeric-min and file-regex invariants fail loudly when weakened', context => {
  const registry = {
    formatVersion: 1,
    locks: [{
      id: 'LOCK-903',
      domain: 'Cast',
      introducedIn: '56.3',
      summary: 'Synthetic numeric and static lock',
      checks: [
        { kind: 'numeric-min', file: 'docs/cast-receiver.html', pattern: 'bufferingStallMs:\\s*(\\d+)', min: 25000 },
        { kind: 'file-regex', file: 'app/PhoneCastVerboseLog.kt', pattern: '\\bconst\\s+val\\s+ENABLED\\s*=\\s*false\\b' }
      ]
    }]
  };

  const lowTimeoutRoot = makeFixture(context, registry, {
    'docs/cast-receiver.html': 'const timing = { bufferingStallMs: 12000 };\n',
    'app/PhoneCastVerboseLog.kt': 'internal const val ENABLED = false\n'
  });
  assert.throws(() => verifyRegressionLocks(lowTimeoutRoot), err => err.code === 'FAILED_NUMERIC_MIN');

  const verboseEnabledRoot = makeFixture(context, registry, {
    'docs/cast-receiver.html': 'const timing = { bufferingStallMs: 25000 };\n',
    'app/PhoneCastVerboseLog.kt': 'internal const val ENABLED = true\n'
  });
  assert.throws(() => verifyRegressionLocks(verboseEnabledRoot), err => err.code === 'FAILED_STATIC_CONTRACT');
});
