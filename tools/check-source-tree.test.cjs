'use strict';

const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const { inspectSourceTree, listWorkingSources } = require('./check-source-tree.cjs');

const SAMPLE_SOURCE = 'app/src/main/java/example/inventory/SampleChannel.kt';
const SAMPLE_TEST = 'app/src/test/java/example/inventory/SampleChannelTest.kt';
const EXTRA_SOURCE = 'app/src/test/java/example/inventory/UnlistedWidgetTest.kt';

function allocateDirectory(context) {
  const directory = fs.mkdtempSync(path.join(__dirname, 'inventory-fixture-'));
  context.after(() => fs.rmSync(directory, { recursive: true, force: true }));
  return directory;
}

function writeFixtureFile(root, relativePath, contents = '// synthetic inventory fixture\n') {
  const destination = path.join(root, ...relativePath.split('/'));
  fs.mkdirSync(path.dirname(destination), { recursive: true });
  fs.writeFileSync(destination, contents);
}

function runFixtureGit(root, ...arguments_) {
  const result = spawnSync('git', ['-C', root, ...arguments_], { encoding: 'utf8' });
  assert.ifError(result.error);
  assert.equal(result.status, 0, result.stderr);
}

function prepareInventory(context, { expected, indexed = expected, working = expected }) {
  const root = allocateDirectory(context);
  fs.mkdirSync(path.join(root, 'app', 'src'), { recursive: true });

  for (const filename of indexed) writeFixtureFile(root, filename);
  runFixtureGit(root, 'init', '--quiet');
  if (indexed.length > 0) runFixtureGit(root, 'add', '--', ...indexed);

  const workingPaths = new Set(working);
  for (const filename of indexed) {
    if (!workingPaths.has(filename)) fs.unlinkSync(path.join(root, filename));
  }
  for (const filename of workingPaths) writeFixtureFile(root, filename);

  const includedFiles = expected.map(filename => ({
    path: filename,
    size: 10,
    sha256: '0'.repeat(64)
  }));
  writeFixtureFile(root, 'SOURCE-MANIFEST.json', JSON.stringify({
    formatVersion: 1,
    includedFiles
  }));
  return root;
}

test('accepts every path in a matching 177-file inventory', context => {
  const expected = Array.from({ length: 177 }, (_, offset) =>
    'app/src/main/java/example/inventory/Channel' +
      String(offset + 1).padStart(3, '0') + '.kt');
  const result = inspectSourceTree(prepareInventory(context, { expected }));

  assert.equal(result.ok, true);
  assert.equal(result.count, expected.length);
  assert.deepEqual(result.indexed, expected);
  assert.deepEqual(result.working, expected);
});

test('checks source membership independently of file contents and source set', context => {
  const expected = [
    SAMPLE_SOURCE,
    'app/src/automotive/java/example/inventory/Dashboard.kt',
    SAMPLE_TEST
  ];
  const root = prepareInventory(context, { expected });
  writeFixtureFile(root, SAMPLE_SOURCE, '// revised synthetic content\n');

  const result = inspectSourceTree(root);
  assert.equal(result.ok, true);
  assert.equal(result.count, expected.length);
});

for (const scenario of [
  { label: 'index and working tree', indexed: true, working: true },
  { label: 'index alone', indexed: true, working: false },
  { label: 'working tree alone', indexed: false, working: true }
]) {
  test('rejects an unlisted source in the ' + scenario.label, context => {
    const root = prepareInventory(context, {
      expected: [SAMPLE_SOURCE],
      indexed: scenario.indexed ? [SAMPLE_SOURCE, EXTRA_SOURCE] : [SAMPLE_SOURCE],
      working: scenario.working ? [SAMPLE_SOURCE, EXTRA_SOURCE] : [SAMPLE_SOURCE]
    });

    const result = inspectSourceTree(root);
    assert.equal(result.ok, false);
    assert.deepEqual(result.unexpectedIndexed, scenario.indexed ? [EXTRA_SOURCE] : []);
    assert.deepEqual(result.unexpectedWorking, scenario.working ? [EXTRA_SOURCE] : []);
    assert.deepEqual(result.missingIndexed, []);
    assert.deepEqual(result.missingWorking, []);
  });
}

test('reports a required path absent from the index but present on disk', context => {
  const root = prepareInventory(context, {
    expected: [SAMPLE_SOURCE, SAMPLE_TEST],
    indexed: [SAMPLE_SOURCE]
  });

  const result = inspectSourceTree(root);
  assert.equal(result.ok, false);
  assert.deepEqual(result.missingIndexed, [SAMPLE_TEST]);
  assert.deepEqual(result.missingWorking, []);
});

test('reports a required indexed path removed from disk', context => {
  const root = prepareInventory(context, {
    expected: [SAMPLE_SOURCE, SAMPLE_TEST],
    working: [SAMPLE_SOURCE]
  });

  const result = inspectSourceTree(root);
  assert.equal(result.ok, false);
  assert.deepEqual(result.missingIndexed, []);
  assert.deepEqual(result.missingWorking, [SAMPLE_TEST]);
});

test('distinguishes an absent manifest, invalid JSON and an unsupported format', context => {
  const root = prepareInventory(context, { expected: [SAMPLE_SOURCE] });
  fs.unlinkSync(path.join(root, 'SOURCE-MANIFEST.json'));
  assert.throws(() => inspectSourceTree(root), /SOURCE_MANIFEST_UNREADABLE/);

  writeFixtureFile(root, 'SOURCE-MANIFEST.json', '{not json');
  assert.throws(() => inspectSourceTree(root), /SOURCE_MANIFEST_INVALID_JSON/);

  writeFixtureFile(root, 'SOURCE-MANIFEST.json', JSON.stringify({
    formatVersion: 2,
    includedFiles: []
  }));
  assert.throws(() => inspectSourceTree(root), /SOURCE_MANIFEST_INVALID/);
});

test('rejects a source-directory symlink without inspecting its target', context => {
  const root = prepareInventory(context, { expected: [SAMPLE_SOURCE] });
  const sibling = allocateDirectory(context);
  const sentinel = 'UnvisitedSentinel.kt';
  writeFixtureFile(sibling, sentinel);

  const linkPath = 'app/src/linked-fixture';
  try {
    fs.symlinkSync(sibling, path.join(root, linkPath),
      process.platform === 'win32' ? 'junction' : 'dir');
  } catch (error) {
    if (!['EPERM', 'EACCES', 'ENOTSUP', 'UNKNOWN'].includes(error.code)) throw error;
    context.skip('Directory symlinks are unavailable: ' + error.code);
    return;
  }

  const scan = listWorkingSources(root);
  assert.equal(scan.unsafePaths.has(linkPath), true);
  assert.equal([...scan.files].some(filename => filename.includes(sentinel)), false);
  assert.equal(inspectSourceTree(root).ok, false);
});

/*
 * Historical evidence only: the former regression title was
 * "rejects the stale upstream R357 test that is absent from the prepared manifest".
 * Executable cases above describe inventory behavior and use synthetic paths.
 */
