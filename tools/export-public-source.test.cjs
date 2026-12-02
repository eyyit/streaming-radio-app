'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const crypto = require('node:crypto');
const { spawnSync } = require('node:child_process');

test('standalone source export has working privacy/docs links and can export itself', t => {
  const exportFixtureRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'radio-source-export-'));
  assert.ok(path.resolve(exportFixtureRoot).startsWith(path.resolve(os.tmpdir()) + path.sep));
  t.after(() => fs.rmSync(exportFixtureRoot, { recursive: true, force: true }));

  const initialDestination = path.join(exportFixtureRoot, 'first');
  const repeatedDestination = path.join(exportFixtureRoot, 'second');
  const repositorySource = path.resolve(__dirname, '..');
  const preservedFiles = ['LICENSE', 'NOTICE', 'THIRD-PARTY-NOTICES.md', 'docs/cast-receiver.html'];

  function run(source, destination) {
    const exportResult = spawnSync(process.execPath, [
      path.join(source, 'tools/export-public-source.cjs'), '--output', destination
    ], { encoding: 'utf8', windowsHide: true });
    assert.equal(exportResult.status, 0, exportResult.stdout + exportResult.stderr);
  }

  function checkPreservedFiles(destination) {
    for (const preservedFile of preservedFiles) {
      assert.deepEqual(
        fs.readFileSync(path.join(destination, preservedFile)),
        fs.readFileSync(path.join(repositorySource, preservedFile))
      );
    }
  }

  function checkIntegrity(destination) {
    const manifestBytes = fs.readFileSync(path.join(destination, 'SOURCE-MANIFEST.json'));
    const manifestDigest = crypto.createHash('sha256').update(manifestBytes).digest('hex');
    assert.equal(
      fs.readFileSync(path.join(destination, 'SOURCE-MANIFEST.sha256'), 'utf8'),
      manifestDigest + '  SOURCE-MANIFEST.json\n'
    );
    const exportManifest = JSON.parse(manifestBytes.toString('utf8'));
    assert.equal(exportManifest.formatVersion, 1);
    assert.equal(exportManifest.hashAlgorithm, 'SHA-256');
    assert.equal(exportManifest.selfHashExcluded, true);
    assert.deepEqual(exportManifest.manifestFilesExcludedFromIncludedFiles, [
      'SOURCE-MANIFEST.json', 'SOURCE-MANIFEST.sha256'
    ]);
    assert.ok(exportManifest.includedFiles.length > 0);
    const recordedPaths = new Set();
    for (const integrityRecord of exportManifest.includedFiles) {
      assert.ok(!recordedPaths.has(integrityRecord.path), 'duplicate integrity record: ' + integrityRecord.path);
      recordedPaths.add(integrityRecord.path);
      const exportedBytes = fs.readFileSync(path.join(destination, integrityRecord.path));
      assert.equal(exportedBytes.length, integrityRecord.size, 'incorrect byte count: ' + integrityRecord.path);
      assert.equal(
        crypto.createHash('sha256').update(exportedBytes).digest('hex'),
        integrityRecord.sha256,
        'incorrect file digest: ' + integrityRecord.path
      );
    }
    for (const preservedFile of preservedFiles) {
      assert.ok(recordedPaths.has(preservedFile), 'missing preserved file record: ' + preservedFile);
    }
    for (const excludedManifest of exportManifest.manifestFilesExcludedFromIncludedFiles) {
      assert.ok(!recordedPaths.has(excludedManifest), 'manifest must exclude itself: ' + excludedManifest);
    }
  }

  run(repositorySource, initialDestination);
  checkPreservedFiles(initialDestination);
  checkIntegrity(initialDestination);
  assert.ok(
    fs.existsSync(path.join(initialDestination, 'docs/privacy.html')),
    'exported privacy page must exist'
  );
  for (const requiredInput of [
    'app/src/automotiveRelease/AndroidManifest.xml', 'docker/Dockerfile',
    'docker/entrypoint.sh', 'tools/docker-build.sh', 'docs/DOCKER-BUILD.md'
  ]) {
    assert.ok(
      fs.existsSync(path.join(initialDestination, requiredInput)),
      'missing Docker/release input: ' + requiredInput
    );
  }

  const exportedReadme = fs.readFileSync(path.join(initialDestination, 'README.md'), 'utf8');
  const documentationLinks = [...exportedReadme.matchAll(/\[[^\]]*\]\(([^)]+)\)/g)]
    .map(linkMatch => linkMatch[1]);
  for (const documentationLink of documentationLinks) {
    if (/^(https?:|#)/.test(documentationLink)) continue;
    const linkedExportPath = documentationLink.split(/[?#]/)[0];
    assert.ok(
      fs.existsSync(path.join(initialDestination, linkedExportPath)),
      'missing README target: ' + documentationLink
    );
  }

  for (const sourceSet of ['phone', 'testPhone', 'testAutomotive']) {
    const fixtureSourcePath = path.join(
      initialDestination, 'app/src', sourceSet, 'java/fixture/ExportFixture.kt'
    );
    fs.mkdirSync(path.dirname(fixtureSourcePath), { recursive: true });
    fs.writeFileSync(fixtureSourcePath, '// Source-set export fixture only.\n');
  }

  run(initialDestination, repeatedDestination);
  checkPreservedFiles(repeatedDestination);
  checkIntegrity(repeatedDestination);
  for (const sourceSet of ['phone', 'testPhone', 'testAutomotive']) {
    assert.ok(
      fs.existsSync(path.join(
        repeatedDestination, 'app/src', sourceSet, 'java/fixture/ExportFixture.kt'
      )),
      'missing optional source set: ' + sourceSet
    );
  }
  assert.ok(fs.existsSync(path.join(repeatedDestination, 'docs/privacy.html')));
});

test('secret canaries in executable and extensionless text block export without exposing values', t => {
  const fixtureRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'radio-export-screening-'));
  t.after(() => fs.rmSync(fixtureRoot, {recursive: true, force: true}));
  const source = path.join(fixtureRoot, 'source');
  const destination = path.join(fixtureRoot, 'rejected');
  const repositorySource = path.resolve(__dirname, '..');

  function run(root, output) {
    return spawnSync(process.execPath, [
      path.join(root, 'tools/export-public-source.cjs'), '--output', output,
    ], {encoding: 'utf8', windowsHide: true});
  }

  const baseline = run(repositorySource, source);
  assert.equal(baseline.status, 0, 'clean source must export before canary injection');
  // Construct synthetic values at runtime so this test remains safe to self-export.
  const token = ['ghp_', 'A'.repeat(36)].join('');
  const cases = [
    ['phone-transfer/generate-rules.mjs', token, 'GitHub token'],
    ...[
      'js', 'cjs', 'mjs', 'jsx', 'ts', 'tsx', 'mts', 'cts',
      'kt', 'kts', 'java', 'py', 'pyw', 'rb', 'php', 'pl', 'pm',
      'sh', 'bash', 'zsh', 'fish', 'ps1', 'psm1', 'psd1', 'bat', 'cmd',
      'html', 'htm', 'svg', 'xml', 'css', 'lua', 'r', 'groovy', 'unknown',
    ].map(extension => ['phone-transfer/public/canary.' + extension, token, 'GitHub token']),
    ['phone-transfer/public/runner', '#!/bin/sh\n' + token, 'GitHub token'],
    ['phone-transfer/public/Dockerfile', token, 'GitHub token'],
    ['NOTICE', token, 'GitHub token'],
    ['docs/cast-receiver.html', token, 'GitHub token'],
    ['phone-transfer/public/canary.MJS', token, 'GitHub token'],
    ['phone-transfer/public/canary.mjs', '//\u0000\n' + token, 'GitHub token'],
    ['phone-transfer/public/canary.ps1',
      Buffer.concat([Buffer.from([0xff, 0xfe]), Buffer.from(token, 'utf16le')]), 'GitHub token'],
    ['phone-transfer/public/canary.cmd',
      Buffer.concat([Buffer.from([0xfe, 0xff]), Buffer.from(token, 'utf16le').swap16()]), 'GitHub token'],
    ...[
      ['private key', ['-----BEGIN ', 'PRIVATE KEY-----'].join('')],
      ['AWS access key', ['AKIA', 'A'.repeat(16)].join('')],
      ['Slack token', ['xoxb-', 'a'.repeat(24)].join('')],
      ['Google API key', ['AIza', 'a'.repeat(32)].join('')],
      ['OpenAI-style secret', ['sk-', 'a'.repeat(28)].join('')],
      ['authorization bearer', ['Bearer ', 'a'.repeat(24)].join('')],
      ['URL user information', ['https://', 'canary', ':', 'synthetic', '@', 'radio.example/'].join('')],
      ['credential assignment', ['api_key', ' = "', 'synthetic-value-only', '"'].join('')],
    ].map(([pattern, value]) => ['phone-transfer/public/canary.mjs', value, pattern]),
  ];

  for (const [relativePath, contents, pattern] of cases) {
    const canaryPath = path.join(source, relativePath);
    const original = fs.existsSync(canaryPath) ? fs.readFileSync(canaryPath) : null;
    try {
      fs.writeFileSync(canaryPath, contents);
      const result = run(source, destination);
      const diagnostics = result.stdout + result.stderr;
      assert.equal(result.status, 1, 'canary must block export: ' + relativePath);
      assert.ok(diagnostics.includes('Potential ' + pattern + ' at ' + relativePath + ':'),
        'diagnostic must identify only the pattern and location');
      assert.ok(diagnostics.includes('(value suppressed).'));
      const value = typeof contents === 'string' ? contents.split('\n').at(-1) : token;
      assert.ok(!diagnostics.includes(value), 'diagnostic must suppress synthetic credential values');
      assert.ok(!diagnostics.includes(token), 'diagnostic must suppress synthetic tokens');
      assert.ok(!fs.existsSync(destination), 'rejected export must not create output');
    } finally {
      if (original === null) fs.rmSync(canaryPath);
      else fs.writeFileSync(canaryPath, original);
    }
  }

  const cleanResult = run(source, destination);
  assert.equal(cleanResult.status, 0, 'restored source must still export itself');
});


// An in-memory filesystem makes symlink and canonical-path checks deterministic
// on every host, including hosts that cannot create directory symlinks.
function rejectedPathFixture({ symlink, escape }) {
  const { runInNewContext } = require('node:vm');
  const root = path.join(__dirname, 'export-path-fixture');
  const absolute = relative => path.join(root, relative);
  const directories = new Set([
    '', 'app', 'app/src', 'app/src/main', 'app/src/main/subtree',
    'app/src/automotive', 'app/src/test', 'app/src/androidTest', 'app/src/debug',
    'gradle', 'gradle/wrapper', 'tools'
  ].map(absolute));
  const traversed = [];
  const canonicalized = [];
  const diagnostics = [];
  const exit = new Error('fixture exit');
  const fixtureFs = {
    existsSync: () => true,
    // stat follows a symlink; a regression to stat must not pass these tests.
    statSync: target => ({
      isDirectory: () => directories.has(target),
      isFile: () => !directories.has(target)
    }),
    lstatSync: target => ({
      isSymbolicLink: () => symlink !== undefined && target === absolute(symlink),
      isDirectory: () => directories.has(target),
      isFile: () => !directories.has(target)
    }),
    realpathSync: target => {
      canonicalized.push(target);
      return escape !== undefined && target === absolute(escape)
        ? root + '-outside' + path.sep + 'input'
        : target;
    },
    readdirSync: target => {
      traversed.push(target);
      if (target === absolute('app/src/main')) return [{ name: 'subtree' }];
      if (target === absolute('app/src/main/subtree')) return [{ name: 'image.png' }];
      return [];
    },
    readFileSync: () => assert.fail('unsafe export reached a file read'),
    mkdirSync: () => assert.fail('unsafe export created output'),
    writeFileSync: () => assert.fail('unsafe export wrote output')
  };
  const script = fs.readFileSync(path.join(__dirname, 'export-public-source.cjs'), 'utf8');
  assert.throws(() => runInNewContext(script, {
    __dirname: path.join(root, 'tools'),
    require: name => {
      if (name === 'node:fs') return fixtureFs;
      if (name === 'node:child_process') {
        return { spawnSync: () => assert.fail('unsafe export reached a subprocess') };
      }
      return require(name);
    },
    process: {
      argv: [process.execPath, 'export-public-source.cjs', '--output', absolute('output')],
      exit: code => {
        assert.equal(code, 1);
        throw exit;
      }
    },
    console: { error: message => diagnostics.push(message) }
  }), error => error === exit);
  assert.equal(diagnostics.length, 1, 'rejection must produce one clean diagnostic');
  return { root, traversed, canonicalized, diagnostic: diagnostics[0] };
}

test('symlinked allowlisted roots, subtrees, files and ancestors are rejected before traversal', () => {
  for (const symlink of [
    'app', 'app/src', 'app/src/main', 'app/src/main/subtree',
    'app/src/main/subtree/image.png', 'gradle/wrapper', 'app/src/debug'
  ]) {
    const result = rejectedPathFixture({ symlink });
    const rejected = path.join(result.root, symlink);
    assert.match(result.diagnostic, /^Export stopped: symlink in allowed input:/);
    assert.ok(!result.canonicalized.includes(rejected), 'must reject before following the symlink');
    assert.ok(!result.traversed.includes(rejected), 'must reject before traversing the symlink');
  }
});

test('every exported file and directory must remain inside the canonical source root', () => {
  for (const escape of [
    'LICENSE', 'gradle', 'app/src', 'app/src/main',
    'app/src/main/subtree', 'app/src/main/subtree/image.png', 'app/src/debug'
  ]) {
    const result = rejectedPathFixture({ escape });
    assert.equal(result.diagnostic, 'Export stopped: path escapes allowed root');
    assert.ok(result.canonicalized.includes(path.join(result.root, escape)));
    assert.ok(!result.traversed.includes(path.join(result.root, escape)));
  }
});
