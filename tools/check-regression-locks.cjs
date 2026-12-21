#!/usr/bin/env node
'use strict';

const fs = require('node:fs');
const path = require('node:path');

const ROOT = path.resolve(__dirname, '..');
const REGISTRY_REL = 'docs/REGRESSION-LOCKS.json';

function escapeRegex(value) {
  return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function safeReadText(root, relPath) {
  if (!relPath || relPath.includes('\\') || path.posix.isAbsolute(relPath) ||
      relPath.split('/').includes('..')) {
    throw Object.assign(new Error('Invalid relative path: ' + relPath), { code: 'INVALID_LOCK_PATH' });
  }
  const fullPath = path.join(root, relPath);
  let stat;
  try {
    stat = fs.lstatSync(fullPath);
  } catch {
    throw Object.assign(new Error('Missing locked file: ' + relPath), { code: 'MISSING_LOCKED_FILE' });
  }
  if (stat.isSymbolicLink() || !stat.isFile()) {
    throw Object.assign(new Error('Unsafe locked file: ' + relPath), { code: 'UNSAFE_LOCKED_FILE' });
  }
  return fs.readFileSync(fullPath, 'utf8');
}

function checkKotlinTest(source, lockId, check) {
  const escaped = escapeRegex(check.test);
  const fnPattern = new RegExp(`(^|\\n)([^\\n]*\\bfun\\s+${escaped}\\s*\\()`, 'm');
  const match = fnPattern.exec(source);
  if (!match) {
    throw Object.assign(
      new Error(`${lockId}: missing Kotlin test '${check.test}' in ${check.file}`),
      { code: 'MISSING_LOCKED_TEST' }
    );
  }
  const fnStart = match.index + match[1].length;
  const precedingWindow = source.slice(Math.max(0, fnStart - 240), fnStart);
  const annotationBlock = precedingWindow.split(/\n\s*\n/).pop() || '';
  if (/@(?:org\.junit\.)?Ignore\b/.test(annotationBlock) || /@(?:org\.junit\.)?Ignore\b/.test(match[2])) {
    throw Object.assign(
      new Error(`${lockId}: locked Kotlin test '${check.test}' in ${check.file} is @Ignore'd`),
      { code: 'SKIPPED_LOCKED_TEST' }
    );
  }
}

function checkNodeTest(source, lockId, check) {
  const escaped = escapeRegex(check.test);
  const skippedPattern = new RegExp(
    `\\btest\\s*\\.\\s*(?:skip|todo)\\s*\\(\\s*(['"])${escaped}\\1|` +
    `\\btest\\s*\\(\\s*(['"])${escaped}\\2\\s*,\\s*\\{[^}]*\\b(?:skip|todo)\\s*:\\s*true\\b`
  );
  if (skippedPattern.test(source)) {
    throw Object.assign(
      new Error(`${lockId}: locked Node test '${check.test}' in ${check.file} is skipped`),
      { code: 'SKIPPED_LOCKED_TEST' }
    );
  }
  const activePattern = new RegExp(`\\btest\\s*\\(\\s*(['"])${escaped}\\1\\s*,`);
  if (!activePattern.test(source)) {
    throw Object.assign(
      new Error(`${lockId}: missing Node test '${check.test}' in ${check.file}`),
      { code: 'MISSING_LOCKED_TEST' }
    );
  }
}

function checkFileRegex(source, lockId, check) {
  const regex = new RegExp(check.pattern, check.flags || 'm');
  if (!regex.test(source)) {
    throw Object.assign(
      new Error(`${lockId}: required static contract /${check.pattern}/ missing in ${check.file}`),
      { code: 'FAILED_STATIC_CONTRACT' }
    );
  }
}

function checkNumericMin(source, lockId, check) {
  const regex = new RegExp(check.pattern, check.flags || 'm');
  const match = regex.exec(source);
  if (!match || match[1] === undefined) {
    throw Object.assign(
      new Error(`${lockId}: numeric invariant /${check.pattern}/ missing in ${check.file}`),
      { code: 'FAILED_NUMERIC_MIN' }
    );
  }
  const observed = Number(match[1]);
  if (!Number.isFinite(observed) || observed < check.min) {
    throw Object.assign(
      new Error(`${lockId}: ${check.file} observed ${observed} < minimum ${check.min}`),
      { code: 'FAILED_NUMERIC_MIN' }
    );
  }
}

function verifyRegressionLocks(root = ROOT) {
  const registryText = safeReadText(root, REGISTRY_REL);
  let registry;
  try {
    registry = JSON.parse(registryText);
  } catch {
    throw Object.assign(new Error('Invalid JSON in ' + REGISTRY_REL), { code: 'REGISTRY_INVALID_JSON' });
  }
  if (!registry || registry.formatVersion !== 1 || !Array.isArray(registry.locks) || registry.locks.length === 0) {
    throw Object.assign(new Error('Malformed registry in ' + REGISTRY_REL), { code: 'REGISTRY_INVALID' });
  }

  const seenIds = new Set();
  const fileCache = new Map();
  let totalChecks = 0;

  for (const lock of registry.locks) {
    if (!lock || typeof lock.id !== 'string' || !/^LOCK-\d{3,}$/.test(lock.id)) {
      throw Object.assign(new Error('Invalid lock id: ' + String(lock && lock.id)), { code: 'INVALID_LOCK_ID' });
    }
    if (seenIds.has(lock.id)) {
      throw Object.assign(new Error('Duplicate lock id: ' + lock.id), { code: 'DUPLICATE_LOCK_ID' });
    }
    seenIds.add(lock.id);
    if (!Array.isArray(lock.checks) || lock.checks.length === 0) {
      throw Object.assign(new Error(`${lock.id}: lock must declare at least one check`), { code: 'EMPTY_LOCK_CHECKS' });
    }
    for (const check of lock.checks) {
      totalChecks += 1;
      if (!fileCache.has(check.file)) {
        fileCache.set(check.file, safeReadText(root, check.file));
      }
      const source = fileCache.get(check.file);
      switch (check.kind) {
        case 'kotlin-test':
          checkKotlinTest(source, lock.id, check);
          break;
        case 'node-test':
          checkNodeTest(source, lock.id, check);
          break;
        case 'file-regex':
          checkFileRegex(source, lock.id, check);
          break;
        case 'numeric-min':
          checkNumericMin(source, lock.id, check);
          break;
        default:
          throw Object.assign(
            new Error(`${lock.id}: unsupported check kind '${check.kind}'`),
            { code: 'UNSUPPORTED_CHECK_KIND' }
          );
      }
    }
  }

  return { locks: registry.locks.length, checks: totalChecks };
}

if (require.main === module) {
  try {
    const result = verifyRegressionLocks(ROOT);
    process.stdout.write(`Regression locks verified: ${result.locks} locks, ${result.checks} checks.\n`);
  } catch (error) {
    process.stderr.write(`Regression lock verification failed (${error.code || 'ERROR'}): ${error.message}\n`);
    process.exitCode = 1;
  }
}

module.exports = { verifyRegressionLocks };
