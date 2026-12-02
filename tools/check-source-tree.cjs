'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { execFileSync } = require('node:child_process');

const ROOT = path.resolve(__dirname, '..');
const SOURCE_PREFIX = 'app/src/';

function fail(code) {
  throw new Error(code);
}

function readExpectedSources(root) {
  const manifestPath = path.join(root, 'SOURCE-MANIFEST.json');
  let manifestStatus;
  try {
    manifestStatus = fs.lstatSync(manifestPath);
  } catch {
    fail('SOURCE_MANIFEST_UNREADABLE');
  }
  if (manifestStatus.isSymbolicLink() || !manifestStatus.isFile()) {
    fail('SOURCE_MANIFEST_UNREADABLE');
  }

  let inventoryDocument;
  try {
    inventoryDocument = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
  } catch {
    fail('SOURCE_MANIFEST_INVALID_JSON');
  }
  if (!inventoryDocument || Array.isArray(inventoryDocument) ||
      inventoryDocument.formatVersion !== 1 ||
      !Array.isArray(inventoryDocument.includedFiles)) {
    fail('SOURCE_MANIFEST_INVALID');
  }

  const manifestPaths = new Set();
  const expectedSources = new Set();
  for (const inventoryEntry of inventoryDocument.includedFiles) {
    if (!inventoryEntry || Array.isArray(inventoryEntry) ||
        typeof inventoryEntry.path !== 'string') {
      fail('SOURCE_MANIFEST_INVALID');
    }
    const sourcePath = inventoryEntry.path;
    if (!sourcePath || sourcePath.includes('\\') ||
        path.posix.isAbsolute(sourcePath) ||
        path.posix.normalize(sourcePath) !== sourcePath ||
        sourcePath.split('/').includes('..')) {
      fail('SOURCE_MANIFEST_INVALID_PATH');
    }
    if (manifestPaths.has(sourcePath)) fail('SOURCE_MANIFEST_DUPLICATE_PATH');
    manifestPaths.add(sourcePath);
    if (sourcePath.startsWith(SOURCE_PREFIX)) expectedSources.add(sourcePath);
  }
  return expectedSources;
}

function listIndexedSources(root, runGit = execFileSync) {
  const indexedPathsOutput = runGit('git', ['-C', root, 'ls-files', '-z', '--', 'app/src'], {
    encoding: 'utf8'
  });
  return new Set(indexedPathsOutput.split('\0').filter(Boolean));
}

function listWorkingSources(root) {
  const workingFiles = new Set();
  const unsafeSourcePaths = new Set();
  const sourceScanErrors = new Set();
  const sourceBase = path.join(root, 'app', 'src');
  const inventoryScan = {
    files: workingFiles,
    unsafePaths: unsafeSourcePaths,
    scanErrors: sourceScanErrors
  };
  let sourceAncestor = root;

  for (const sourceSegment of ['app', 'src']) {
    sourceAncestor = path.join(sourceAncestor, sourceSegment);
    const ancestorPath = path.relative(root, sourceAncestor).split(path.sep).join('/');
    let ancestorStatus;
    try {
      ancestorStatus = fs.lstatSync(sourceAncestor);
    } catch (error) {
      sourceScanErrors.add(error.code === 'ENOENT' ? 'app/src' : ancestorPath);
      return inventoryScan;
    }
    if (ancestorStatus.isSymbolicLink()) {
      unsafeSourcePaths.add(ancestorPath);
      return inventoryScan;
    }
    if (!ancestorStatus.isDirectory()) {
      sourceScanErrors.add(ancestorPath);
      return inventoryScan;
    }
  }

  function walk(directory) {
    let directoryEntries;
    try {
      directoryEntries = fs.readdirSync(directory, { withFileTypes: true });
    } catch {
      sourceScanErrors.add(path.relative(root, directory).split(path.sep).join('/'));
      return;
    }
    directoryEntries.sort((left, right) => left.name.localeCompare(right.name));
    for (const directoryEntry of directoryEntries) {
      const workingPath = path.join(directory, directoryEntry.name);
      const sourcePath = path.relative(root, workingPath).split(path.sep).join('/');
      let sourceStatus;
      try {
        sourceStatus = fs.lstatSync(workingPath);
      } catch {
        sourceScanErrors.add(sourcePath);
        continue;
      }

      // Inspect the entry itself before deciding whether traversal is safe.
      if (sourceStatus.isSymbolicLink()) {
        unsafeSourcePaths.add(sourcePath);
        workingFiles.add(sourcePath);
        continue;
      }
      if (sourceStatus.isDirectory()) {
        walk(workingPath);
        continue;
      }
      workingFiles.add(sourcePath);
      if (!sourceStatus.isFile()) unsafeSourcePaths.add(sourcePath);
    }
  }

  walk(sourceBase);
  return inventoryScan;
}

function difference(left, right) {
  return [...left].filter(sourcePath => !right.has(sourcePath)).sort();
}

function inspectSourceTree(root = ROOT, runGit = execFileSync) {
  const inventoryRoot = fs.realpathSync(path.resolve(root));
  const expectedSources = readExpectedSources(inventoryRoot);
  const indexedSources = listIndexedSources(inventoryRoot, runGit);
  const workingInventory = listWorkingSources(inventoryRoot);
  const unexpectedIndexed = difference(indexedSources, expectedSources);
  const missingIndexed = difference(expectedSources, indexedSources);
  const unexpectedWorking = difference(workingInventory.files, expectedSources);
  const missingWorking = difference(expectedSources, workingInventory.files);
  const unsafePaths = [...workingInventory.unsafePaths].sort();
  const scanErrors = [...workingInventory.scanErrors].sort();
  const ok = [
    unexpectedIndexed,
    missingIndexed,
    unexpectedWorking,
    missingWorking,
    unsafePaths,
    scanErrors
  ].every(inventoryIssues => inventoryIssues.length === 0);

  return {
    ok,
    count: expectedSources.size,
    expected: [...expectedSources].sort(),
    indexed: [...indexedSources].sort(),
    working: [...workingInventory.files].sort(),
    unexpectedIndexed,
    missingIndexed,
    unexpectedWorking,
    missingWorking,
    unsafePaths,
    scanErrors
  };
}

function main(root = ROOT) {
  let inventoryReport;
  try {
    inventoryReport = inspectSourceTree(root);
  } catch (error) {
    console.error(`Could not verify prepared app source tree: ${error.message}`);
    return 1;
  }

  if (inventoryReport.ok) {
    console.log(`Prepared app source tree verified: ${inventoryReport.count} files.`);
    return 0;
  }

  console.error('App source tree differs from the prepared source inventory.');
  for (const sourcePath of inventoryReport.unexpectedIndexed) {
    console.error(`Unexpected indexed app source: ${sourcePath}`);
  }
  for (const sourcePath of inventoryReport.missingIndexed) {
    console.error(`Missing indexed prepared source: ${sourcePath}`);
  }
  const reportedIndexedSources = new Set(inventoryReport.indexed);
  for (const sourcePath of inventoryReport.unexpectedWorking) {
    if (!reportedIndexedSources.has(sourcePath)) {
      console.error(`Untracked app source: ${sourcePath}`);
    }
  }
  for (const sourcePath of inventoryReport.missingWorking) {
    console.error(`Missing prepared source in working tree: ${sourcePath}`);
  }
  for (const sourcePath of inventoryReport.unsafePaths) {
    console.error(`Unsafe symlink or special source path: ${sourcePath}`);
  }
  for (const sourcePath of inventoryReport.scanErrors) {
    console.error(`Could not scan app source path: ${sourcePath}`);
  }
  return 1;
}

if (require.main === module) process.exitCode = main();

module.exports = {
  inspectSourceTree,
  listIndexedSources,
  listWorkingSources,
  main,
  readExpectedSources
};
