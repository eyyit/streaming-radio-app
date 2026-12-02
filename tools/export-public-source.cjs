#!/usr/bin/env node
'use strict';

const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { TextDecoder } = require('node:util');
const { spawnSync } = require('node:child_process');

const exportRoot = fs.realpathSync(path.resolve(__dirname, '..'));
const outputOptionIndex = process.argv.indexOf('--output');
if (outputOptionIndex >= 0 && !process.argv[outputOptionIndex + 1]) {
  throw new Error('--output requires a path');
}
const exportDestination = path.resolve(outputOptionIndex >= 0
  ? process.argv[outputOptionIndex + 1]
  : path.join(exportRoot, 'dist/public-source'));
const exportEntries = new Map();
const exportWarnings = [];

function fail(m) {
  console.error('Export stopped: ' + m);
  process.exit(1);
}

function inside(base, p) {
  const resolvedPath = path.resolve(p);
  if (resolvedPath !== base && !resolvedPath.startsWith(base + path.sep)) {
    fail('path escapes allowed root');
  }
  return resolvedPath;
}

// Check every component before following it, including allowlisted roots and
// ancestors. Canonical containment is independent of the lexical path check.
function checkedSource(rel, optional = false) {
  const sourcePath = inside(exportRoot, path.join(exportRoot, rel));
  const components = ['', ...path.relative(exportRoot, sourcePath).split(path.sep).filter(Boolean)];
  let current = exportRoot;
  let sourceStatus;
  for (let index = 0; index < components.length; index++) {
    current = path.join(current, components[index]);
    try {
      sourceStatus = fs.lstatSync(current);
    } catch (error) {
      if (optional && error.code === 'ENOENT') return null;
      fail('unavailable allowed input: ' + rel);
    }
    if (sourceStatus.isSymbolicLink()) {
      fail('symlink in allowed input: ' + path.relative(exportRoot, current));
    }
    let canonicalPath;
    try {
      canonicalPath = fs.realpathSync(current);
    } catch {
      fail('unavailable allowed input: ' + rel);
    }
    inside(exportRoot, canonicalPath);
    if (index < components.length - 1 && !sourceStatus.isDirectory()) {
      fail('invalid allowed ancestor: ' + rel);
    }
  }
  return { sourcePath, sourceStatus };
}

function addFile(rel, dest = rel) {
  const { sourcePath, sourceStatus } = checkedSource(rel);
  if (!sourceStatus.isFile()) {
    fail('invalid allowed input: ' + rel);
  }
  if (dest.startsWith('/') || dest.split(/[\\/]/).includes('..')) {
    fail('invalid destination');
  }
  exportEntries.set(dest.replace(/\\/g, '/'), { source: sourcePath });
}

function addTree(rel, optional = false) {
  const tree = checkedSource(rel, optional);
  if (!tree) return;
  if (!tree.sourceStatus.isDirectory()) {
    fail('missing allowed tree: ' + rel);
  }

  function walk(d) {
    const directory = checkedSource(path.relative(exportRoot, d));
    if (!directory.sourceStatus.isDirectory()) fail('invalid allowed directory');
    const directoryEntries = fs.readdirSync(directory.sourcePath, { withFileTypes: true });
    directoryEntries.sort((leftEntry, rightEntry) => leftEntry.name.localeCompare(rightEntry.name));
    for (const directoryEntry of directoryEntries) {
      const relativePath = path.relative(exportRoot, path.join(d, directoryEntry.name));
      const { sourcePath, sourceStatus } = checkedSource(relativePath);
      if (sourceStatus.isDirectory()) {
        walk(sourcePath);
      } else if (sourceStatus.isFile()) {
        addFile(relativePath);
      } else {
        fail('unsupported file type in allowed tree');
      }
    }
  }

  walk(tree.sourcePath);
}

function readSource(source) {
  const { sourcePath, sourceStatus } = checkedSource(path.relative(exportRoot, source));
  if (!sourceStatus.isFile()) fail('invalid allowed input');
  return fs.readFileSync(sourcePath);
}

for (const sourceFile of [
  '.gitignore', 'LICENSE', 'NOTICE', 'THIRD-PARTY-NOTICES.md', 'gradlew', 'gradlew.bat',
  'gradle.properties', 'settings.gradle.kts', 'build.gradle.kts', 'app/build.gradle.kts',
  'gradle/wrapper/gradle-wrapper.jar', 'gradle/wrapper/gradle-wrapper.properties',
  'tools/aaos-fixture-server.cjs'
]) {
  addFile(sourceFile);
}
for (const sourceSet of ['main', 'automotive', 'test', 'androidTest']) {
  addTree('app/src/' + sourceSet);
}
for (const flavor of ['debug', 'phone', 'testPhone', 'testAutomotive', 'androidTestAutomotive']) {
  addTree('app/src/' + flavor, true);
}
for (const variant of ['automotiveDebug', 'automotiveRelease']) {
  addTree('app/src/' + variant, true);
}
for (const documentName of ['README.md', 'BUILD.md', 'SECURITY.md', 'CHANGELOG.md']) {
  addFile('docs/public/' + documentName, documentName);
  addFile('docs/public/' + documentName);
}
addFile('tools/export-public-source.cjs');
addFile('AGENTS.md');
addFile('tools/check-source-tree.cjs');
for (const sourceFile of [
  'tools/emulator-host-layout/Set-AAOS-pinned-player.ps1',
  'tools/emulator-host-layout/Set-AAOS-wide-controls.ps1'
]) {
  addFile(sourceFile);
}
for (const sourceFile of [
  'tools/check-source-tree.test.cjs', 'tools/verify-automotive.cjs',
  'tools/verify-automotive.test.cjs'
]) {
  addFile(sourceFile);
}
for (const transferFile of [
  'README.md', 'SETUP.md', 'package.json', 'firebase.json',
  'database.rules.json', 'generate-rules.mjs'
]) {
  addFile('phone-transfer/' + transferFile);
}
addTree('phone-transfer/public');
addTree('phone-transfer/tests');
addFile('docs/WORKSTREAMS.md');
addFile('docs/FEATURE-ACCEPTANCE.md');
addFile('docs/DESIGN-SYSTEM.md');
addFile('docs/privacy.html');
addFile('docs/cast-receiver.html');
for (const sourceFile of [
  'docker/Dockerfile', 'docker/entrypoint.sh', 'docker/.dockerignore',
  'tools/docker-build.sh', 'docs/DOCKER-BUILD.md',
  'tools/export-public-source.test.cjs', 'tools/docker-build.test.cjs'
]) {
  addFile(sourceFile);
}
addFile('.cursor/rules/streaming-radio-design.mdc');
addFile('.cursor/rules/streaming-radio-parity.mdc');
addFile('.cursor/rules/streaming-radio-feature-preservation.mdc');
for (const sourceFile of [
  'tools/check-dependencies.cjs', 'tools/check-dependencies.test.cjs',
  'tools/cast-receiver.test.cjs',
  '.github/workflows/android-ci.yml', '.github/dependabot.yml'
]) {
  addFile(sourceFile);
}

const revisionResult = spawnSync('git', ['-C', exportRoot, 'rev-parse', 'HEAD'], {
  encoding: 'utf8', windowsHide: true
});
const gitHead = revisionResult.status === 0 ? revisionResult.stdout.trim() : null;
const statusResult = spawnSync('git', [
  '-C', exportRoot, 'status', '--porcelain', '--untracked-files=all'
], { encoding: 'utf8', windowsHide: true });
const workingTree = statusResult.status === 0
  ? (statusResult.stdout.trim() ? 'dirty' : 'clean')
  : 'unknown';
if (!gitHead) {
  exportWarnings.push('Git HEAD unavailable; file hashes identify the exported contents.');
}
if (workingTree !== 'clean') {
  exportWarnings.push('Working tree is ' + workingTree + '; Git HEAD does not identify the exported file contents.');
}

const credentialPatterns = [
  ['private key', /-----BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----/i],
  ['GitHub token', /\bgh[pousr]_[A-Za-z0-9_]{30,}\b/],
  ['AWS access key', /\bAKIA[0-9A-Z]{16}\b/],
  ['Slack token', /\bxox[baprs]-[A-Za-z0-9-]{20,}\b/],
  ['Google API key', /\bAIza[0-9A-Za-z_-]{30,}\b/],
  ['OpenAI-style secret', /\bsk-(?:proj-)?[A-Za-z0-9_-]{24,}\b/],
  ['authorization bearer', /\bBearer\s+[A-Za-z0-9._~+/-]{20,}/i],
  ['URL user information', /https?:\/\/[^\s/:@]+:[^\s/@]+@/i],
  ['credential assignment', /(?:password|passwd|secret|api[_-]?key|access[_-]?token)\s*[:=]\s*["'][^"']{12,}["']/i]
];
const credentialFindings = [];

function syntheticUserInfo(line, dest) {
  if (!dest.startsWith('app/src/test/')) return false;
  const fixtureUrls = line.match(/https?:\/\/[^\s"']+:[^\s"']+@[^\s"']+/g) || [];
  return fixtureUrls.length > 0 && fixtureUrls.every(fixtureUrl => {
    try {
      const parsedFixtureUrl = new URL(fixtureUrl);
      const diagnosticFixture =
        dest === 'app/src/test/java/com/impostorlabs/streamingradio/playback/DiagnosticUrlsTest.kt' &&
        parsedFixtureUrl.username === 'listener' &&
        parsedFixtureUrl.password === 'example-password' &&
        parsedFixtureUrl.hostname === 'radio.example' &&
        parsedFixtureUrl.pathname === '/signed-path' &&
        parsedFixtureUrl.search === '?access_token=example-token' &&
        parsedFixtureUrl.hash === '#example-fragment';
      return diagnosticFixture || (
        parsedFixtureUrl.username === 'user' &&
        ['pass', 'secret'].includes(parsedFixtureUrl.password) &&
        (parsedFixtureUrl.hostname === 'example.com' || parsedFixtureUrl.hostname.endsWith('.example'))
      );
    } catch {
      return false;
    }
  });
}

for (const [exportPath, exportEntry] of exportEntries) {
  const sourceBytes = exportEntry.generated || readSource(exportEntry.source);
  // Screen every input, including .mjs, HTML and extensionless scripts.
  // Do not let an extension or an embedded NUL bypass credential screening.
  // Decode BOM-marked UTF-16 scripts as well as ordinary UTF-8 text.
  let sourceText;
  if (sourceBytes[0] === 0xff && sourceBytes[1] === 0xfe) {
    sourceText = sourceBytes.subarray(2).toString('utf16le');
  } else if (sourceBytes[0] === 0xfe && sourceBytes[1] === 0xff) {
    sourceText = new TextDecoder('utf-16be').decode(sourceBytes.subarray(2));
  } else {
    sourceText = sourceBytes.toString('utf8');
  }
  const sourceLines = sourceText.split(/\r?\n/);
  for (let lineIndex = 0; lineIndex < sourceLines.length; lineIndex++) {
    for (const [patternName, credentialPattern] of credentialPatterns) {
      credentialPattern.lastIndex = 0;
      if (!credentialPattern.test(sourceLines[lineIndex])) continue;
      if (patternName === 'URL user information' && syntheticUserInfo(sourceLines[lineIndex], exportPath)) {
        exportWarnings.push('Reviewed reserved-domain rejection fixture in ' + exportPath + ':' + (lineIndex + 1));
      } else {
        credentialFindings.push({ dest: exportPath, line: lineIndex + 1, name: patternName });
      }
    }
  }
  if (/[A-Za-z]:[\\/]+Users[\\/]+elliott/i.test(sourceText)) {
    credentialFindings.push({ dest: exportPath, line: 0, name: 'personal local path' });
  }
  if (/https?:\/\/(?:localhost|127\.0\.0\.1|10\.0\.2\.2|10\.0\.0\.\d+)(?=[:/\s"']|$)/i.test(sourceText)) {
    exportWarnings.push('Local or emulator endpoint appears in ' + exportPath + '.');
  }
}
if (credentialFindings.length) {
  for (const finding of credentialFindings) {
    console.error('Potential ' + finding.name + ' at ' + finding.dest + ':' + finding.line + ' (value suppressed).');
  }
  fail('secret-pattern scan found possible credentials; inspect privately before export');
}
exportWarnings.push('Secret-pattern scan is limited and is not a comprehensive secret, privacy, license, or security audit.');

if (fs.existsSync(exportDestination)) {
  const destinationStatus = fs.lstatSync(exportDestination);
  if (destinationStatus.isSymbolicLink() || !destinationStatus.isDirectory()) {
    fail('destination is not a regular directory');
  }
  if (fs.readdirSync(exportDestination).length) {
    fail('destination is nonempty; move it aside manually before export');
  }
} else {
  let existingParent = path.dirname(exportDestination);
  while (existingParent !== path.dirname(existingParent) && !fs.existsSync(existingParent)) {
    existingParent = path.dirname(existingParent);
  }
  if (fs.existsSync(existingParent) && fs.realpathSync(existingParent) !== existingParent) {
    fail('destination parent resolves through a symlink');
  }
  fs.mkdirSync(exportDestination, { recursive: true });
}

const resolvedDestination = fs.realpathSync(exportDestination);
if (resolvedDestination !== exportDestination) fail('destination resolves through symlink');
const integrityRecords = [];
const orderedEntries = [...exportEntries].sort((leftEntry, rightEntry) => leftEntry[0].localeCompare(rightEntry[0]));
for (const [exportPath, exportEntry] of orderedEntries) {
  const destinationFile = inside(resolvedDestination, path.join(resolvedDestination, exportPath));
  fs.mkdirSync(path.dirname(destinationFile), { recursive: true });
  const sourceBytes = exportEntry.generated || readSource(exportEntry.source);
  fs.writeFileSync(destinationFile, sourceBytes, { flag: 'wx' });
  if (['gradlew', 'tools/docker-build.sh', 'docker/entrypoint.sh'].includes(exportPath)) {
    fs.chmodSync(destinationFile, 0o755);
  }
  integrityRecords.push({
    path: exportPath,
    size: sourceBytes.length,
    sha256: crypto.createHash('sha256').update(sourceBytes).digest('hex')
  });
}

const exportManifest = {
  formatVersion: 1,
  project: 'Streaming Radio independent source candidate',
  gitHead,
  workingTree,
  hashAlgorithm: 'SHA-256',
  selfHashExcluded: true,
  manifestFilesExcludedFromIncludedFiles: ['SOURCE-MANIFEST.json', 'SOURCE-MANIFEST.sha256'],
  includedFiles: integrityRecords,
  warnings: exportWarnings
};
const manifestBytes = Buffer.from(JSON.stringify(exportManifest, null, 2) + '\n', 'utf8');
fs.writeFileSync(path.join(resolvedDestination, 'SOURCE-MANIFEST.json'), manifestBytes, { flag: 'wx' });
const manifestDigest = crypto.createHash('sha256').update(manifestBytes).digest('hex');
fs.writeFileSync(
  path.join(resolvedDestination, 'SOURCE-MANIFEST.sha256'),
  manifestDigest + '  SOURCE-MANIFEST.json\n',
  { flag: 'wx' }
);
console.log('Exported ' + integrityRecords.length + ' allowlisted files. Manifest SHA-256: ' + manifestDigest);
for (const exportWarning of exportWarnings) console.log('Warning: ' + exportWarning);
