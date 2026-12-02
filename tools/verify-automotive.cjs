'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const ROOT = path.resolve(__dirname, '..');
const TASKS = [
  ':app:assembleAutomotiveDebugAndroidTest',
  ':app:testAutomotiveDebugUnitTest', ':app:testAutomotiveReleaseUnitTest',
  ':app:testPhoneDebugUnitTest', ':app:testPhoneReleaseUnitTest',
  ':app:lintPhoneRelease', ':app:lintAutomotiveRelease',
  ':app:bundleAutomotiveRelease', ':app:bundlePhoneRelease',
  ':app:writeAutomotiveReleaseInventory', ':app:writePhoneReleaseInventory'
];
const SIGNING = [
  'STREAMING_RADIO_KEYSTORE', 'STREAMING_RADIO_STORE_FILE',
  'STREAMING_RADIO_STORE_PASSWORD', 'STREAMING_RADIO_KEY_ALIAS',
  'STREAMING_RADIO_KEY_PASSWORD', 'STREAMING_RADIO_STORE_PASSWORD_FILE',
  'STREAMING_RADIO_KEY_PASSWORD_FILE'
];

class VerificationError extends Error {
  constructor(code) {
    super(code);
    this.code = code;
  }
}

function locateSdkManager(sdk, platform, env = process.env) {
  if (env.SDKMANAGER && fs.existsSync(env.SDKMANAGER)) return env.SDKMANAGER;

  const searchDirectories = (env.PATH || '').split(path.delimiter);
  for (const searchDirectory of searchDirectories) {
    const managerExecutable = path.join(
      searchDirectory, platform === 'win32' ? 'sdkmanager.bat' : 'sdkmanager'
    );
    if (fs.existsSync(managerExecutable)) return managerExecutable;
  }

  const commandLineToolsDirectory = path.join(sdk, 'cmdline-tools');
  let installedVersions = [];
  try {
    installedVersions = fs.readdirSync(commandLineToolsDirectory)
      .filter(versionName => versionName === 'latest' || /^\d+$/.test(versionName));
  } catch {}
  installedVersions.sort((leftVersion, rightVersion) =>
    leftVersion === 'latest' ? -1 : rightVersion === 'latest' ? 1 : Number(rightVersion) - Number(leftVersion));
  for (const installedVersion of installedVersions) {
    const executableNames = platform === 'win32'
      ? ['sdkmanager.bat', 'sdkmanager.cmd', 'sdkmanager']
      : ['sdkmanager'];
    for (const executableName of executableNames) {
      const managerExecutable = path.join(
        commandLineToolsDirectory, installedVersion, 'bin', executableName
      );
      if (fs.existsSync(managerExecutable)) return managerExecutable;
    }
  }
  throw new VerificationError('ANDROID_SDKMANAGER_MISSING');
}

function inspectPrerequisites(root = ROOT, env = process.env, options = {}) {
  const verificationPlatform = options.platform || process.platform;
  const sdkDirectory = env.ANDROID_SDK_ROOT || env.ANDROID_HOME;
  if (!sdkDirectory) throw new VerificationError('ANDROID_SDK_ENV_MISSING');
  if (!fs.existsSync(path.join(sdkDirectory, 'platforms/android-36/android.jar'))) {
    throw new VerificationError('ANDROID_PLATFORM_36_MISSING');
  }

  const resourceCompiler = path.join(
    sdkDirectory, 'build-tools/35.0.0', verificationPlatform === 'win32' ? 'aapt2.exe' : 'aapt2'
  );
  if (!fs.existsSync(resourceCompiler) || (verificationPlatform !== 'win32' &&
    (fs.statSync(resourceCompiler).mode & 0o111) === 0)) {
    throw new VerificationError('ANDROID_BUILD_TOOLS_35_MISSING');
  }
  const sdkManagerExecutable = locateSdkManager(sdkDirectory, verificationPlatform, env);
  const wrapperArchive = path.join(root, 'gradle/wrapper/gradle-wrapper.jar');
  if (!fs.existsSync(wrapperArchive)) throw new VerificationError('GRADLE_WRAPPER_JAR_MISSING');

  const javaExecutable = env.JAVA_HOME
    ? path.join(env.JAVA_HOME, 'bin', verificationPlatform === 'win32' ? 'java.exe' : 'java')
    : 'java';
  if (env.JAVA_HOME && !fs.existsSync(javaExecutable)) {
    throw new VerificationError('JAVA_VERSION_UNAVAILABLE');
  }
  const queryJavaVersion = options.runJavaVersion || (executable => spawnSync(executable, ['-version'], {
    encoding: 'utf8', windowsHide: true, env: cleanChildEnv(env)
  }));
  const javaVersionResult = queryJavaVersion(javaExecutable);
  const javaVersionOutput = [javaVersionResult.stdout, javaVersionResult.stderr].filter(Boolean).join('\n');
  const javaMajorVersion = javaVersionOutput.split('version "')[1]?.split('"')[0]?.split('.')[0];
  if (javaVersionResult.error || javaVersionResult.status !== 0 || !javaMajorVersion) {
    throw new VerificationError('JAVA_VERSION_UNAVAILABLE');
  }
  if (Number(javaMajorVersion) !== 17) throw new VerificationError('JAVA_17_REQUIRED');

  const powerShellExecutable = verificationPlatform === 'win32' ? 'pwsh.exe' : 'pwsh';
  const queryPowerShellVersion = options.runPowerShellVersion || (executable => spawnSync(executable,
    ['-NoProfile', '-NonInteractive', '-Command', '$PSVersionTable.PSVersion.Major'],
    { encoding: 'utf8', windowsHide: true, timeout: 10000, env: cleanChildEnv(env) }));
  const powerShellVersionResult = queryPowerShellVersion(powerShellExecutable);
  const powerShellMajorVersion = Number(powerShellVersionResult.stdout?.trim());
  if (powerShellVersionResult.error || powerShellVersionResult.status !== 0 ||
    !Number.isInteger(powerShellMajorVersion) || powerShellMajorVersion < 7) {
    throw new VerificationError('POWERSHELL_7_REQUIRED');
  }
  return {
    java: javaExecutable,
    sdk: sdkDirectory,
    sdkManager: sdkManagerExecutable,
    wrapper: wrapperArchive,
    powershell: powerShellExecutable
  };
}

function cleanChildEnv(env) {
  const verificationEnvironment = { ...env };
  for (const signingVariable of SIGNING) delete verificationEnvironment[signingVariable];
  return verificationEnvironment;
}

function run(command, args, root, env, code) {
  const commandResult = spawnSync(command, args, {
    cwd: root, env: cleanChildEnv(env), stdio: 'inherit', windowsHide: true
  });
  if (commandResult.error || commandResult.status !== 0) throw new VerificationError(code);
}

function sourceCheck(root, env) {
  run(process.execPath, [path.join(root, 'tools/check-source-tree.cjs')], root, env,
    'SOURCE_TREE_CHECK_FAILED');
}

function toolTests(root, env) {
  const verificationTests = [
    'check-dependencies.test.cjs', 'check-source-tree.test.cjs',
    'verify-automotive.test.cjs', 'export-public-source.test.cjs', 'docker-build.test.cjs'
  ].map(testFile => path.join(root, 'tools', testFile));
  run(process.execPath, [
    '--test', ...verificationTests,
    path.join(root, 'phone-transfer/tests/protocol.test.mjs'),
    path.join(root, 'phone-transfer/tests/app.test.mjs')
  ], root, env, 'TOOL_TESTS_FAILED');
}

function writeReceipt(root, data) {
  const receiptFile = path.join(root, 'app/build/reports/verification/verification.json');
  fs.mkdirSync(path.dirname(receiptFile), { recursive: true });
  fs.writeFileSync(receiptFile, JSON.stringify(data, null, 2) + '\n');
}

function errorMessage(code) {
  const prerequisiteMessages = {
    ANDROID_SDK_ENV_MISSING: 'Set ANDROID_SDK_ROOT or ANDROID_HOME to an installed Android SDK.',
    ANDROID_SDKMANAGER_MISSING: 'Set SDKMANAGER or install Android command-line tools under cmdline-tools.',
    ANDROID_PLATFORM_36_MISSING: 'Install Android SDK platform 36 with sdkmanager.',
    ANDROID_BUILD_TOOLS_35_MISSING: 'Install Android build-tools 35.0.0 with sdkmanager.',
    GRADLE_WRAPPER_JAR_MISSING: 'Restore gradle/wrapper/gradle-wrapper.jar from the repository.',
    JAVA_VERSION_UNAVAILABLE: 'Install Java 17 or set JAVA_HOME to a Java 17 installation.',
    JAVA_17_REQUIRED: 'Use Java 17; the detected Java version is unsupported.',
    POWERSHELL_7_REQUIRED: 'Install PowerShell 7 or newer and put pwsh on PATH for the isolated developer-script tests.'
  };
  return prerequisiteMessages[code] || 'See the failed verification stage for details.';
}

function main(args = process.argv.slice(2), options = {}) {
  const verificationRoot = path.resolve(options.root || ROOT);
  const verificationEnvironment = options.env || process.env;
  const preflightOnly = args.length === 1 && args[0] === '--preflight';
  if (args.length && !preflightOnly) {
    process.stderr.write('Usage: node tools/verify-automotive.cjs [--preflight]\n');
    return 2;
  }

  const unsignedEnvironment = cleanChildEnv(verificationEnvironment);
  const revisionResult = spawnSync('git', ['-C', verificationRoot, 'rev-parse', 'HEAD'], {
    encoding: 'utf8', env: unsignedEnvironment
  });
  const treeStatusResult = spawnSync('git', ['-C', verificationRoot, 'status', '--porcelain'], {
    encoding: 'utf8', env: unsignedEnvironment
  });
  const verificationReceipt = {
    started: new Date().toISOString(),
    revision: revisionResult.status === 0 ? revisionResult.stdout.trim() : null,
    workingTree: treeStatusResult.status === 0
      ? (treeStatusResult.stdout.trim() ? 'dirty' : 'clean')
      : 'unknown',
    signing: 'unsigned',
    stages: []
  };

  const stage = (name, action) => {
    const stageReceipt = { name, status: 'running', started: new Date().toISOString() };
    verificationReceipt.stages.push(stageReceipt);
    try {
      action();
      stageReceipt.status = 'passed';
    } catch (stageError) {
      stageReceipt.status = 'failed';
      stageReceipt.error = stageError.code || 'STAGE_FAILED';
      throw stageError;
    } finally {
      stageReceipt.finished = new Date().toISOString();
      writeReceipt(verificationRoot, verificationReceipt);
    }
  };

  try {
    let verifiedToolchain;
    stage('prerequisites', () => {
      verifiedToolchain = inspectPrerequisites(verificationRoot, unsignedEnvironment, options);
    });
    stage('source-tree', () => sourceCheck(verificationRoot, unsignedEnvironment));
    stage('tool-tests', () => toolTests(verificationRoot, unsignedEnvironment));
    if (preflightOnly) {
      verificationReceipt.status = 'preflight-passed';
      verificationReceipt.finished = new Date().toISOString();
      writeReceipt(verificationRoot, verificationReceipt);
      process.stdout.write('Preflight passed; Gradle and OSV were not run.\n');
      return 0;
    }

    stage('gradle', () => run(verifiedToolchain.java, [
      '-classpath', verifiedToolchain.wrapper,
      'org.gradle.wrapper.GradleWrapperMain', '--no-daemon', '--parallel', ...TASKS
    ], verificationRoot, unsignedEnvironment, 'GRADLE_FAILED'));
    stage('osv', () => run(process.execPath, [
      path.join(verificationRoot, 'tools/check-dependencies.cjs'),
      '--inventory', path.join(verificationRoot, 'app/build/reports/release/runtime-components.json'),
      '--output', path.join(verificationRoot, 'app/build/reports/release/dependency-security-scan.json')
    ], verificationRoot, unsignedEnvironment, 'OSV_FAILED'));

    stage('osv-phone', () => run(process.execPath, [
      path.join(verificationRoot, 'tools/check-dependencies.cjs'),
      '--inventory', path.join(verificationRoot, 'app/build/reports/release/phone-runtime-components.json'),
      '--output', path.join(verificationRoot, 'app/build/reports/release/phone-dependency-security-scan.json')
    ], verificationRoot, unsignedEnvironment, 'OSV_FAILED'));

    verificationReceipt.status = 'passed';
    verificationReceipt.finished = new Date().toISOString();
    writeReceipt(verificationRoot, verificationReceipt);
    process.stdout.write('Automotive verification passed; see app/build/reports/verification/verification.json.\n');
    return 0;
  } catch (verificationError) {
    verificationReceipt.status = preflightOnly ? 'preflight-failed' : 'failed';
    verificationReceipt.finished = new Date().toISOString();
    try { writeReceipt(verificationRoot, verificationReceipt); } catch {}
    const failureCode = verificationError.code || 'VERIFICATION_FAILED';
    process.stderr.write('Automotive verification stopped (' + failureCode + '): ' + errorMessage(failureCode) + '\n');
    return preflightOnly || verificationReceipt.stages.length < 4 ? 2 : 1;
  }
}

if (require.main === module) process.exitCode = main();
module.exports = {
  VerificationError, cleanChildEnv, inspectPrerequisites, locateSdkManager, main, writeReceipt, toolTests
};
