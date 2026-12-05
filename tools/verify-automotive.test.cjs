'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {
  VerificationError,
  cleanChildEnv,
  inspectPrerequisites,
  main,
  toolTests,
  writeReceipt,
} = require('./verify-automotive.cjs');

const repositoryRoot = path.resolve(__dirname, '..');
const receiptRelativePath = 'app/build/reports/verification/verification.json';
const readRepositorySource = relativePath =>
  fs.readFileSync(path.join(repositoryRoot, relativePath), 'utf8');

function createWorkspaceFixture(context, purpose) {
  const fixtureRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'radio-' + purpose + '-'));
  context.after(() => fs.rmSync(fixtureRoot, {recursive: true, force: true}));
  return fixtureRoot;
}

function createToolchainFixture(context) {
  const root = createWorkspaceFixture(context, 'toolchain');
  const sdk = path.join(root, 'sdk');
  const windowsHost = process.platform === 'win32';
  const sdkmanager = windowsHost ? 'sdkmanager.bat' : 'sdkmanager';
  const compilerPath = path.join(sdk, 'build-tools', '35.0.0', windowsHost ? 'aapt2.exe' : 'aapt2');
  const managerPath = path.join(sdk, 'cmdline-tools', 'latest', 'bin', sdkmanager);
  const wrapperPath = path.join(root, 'gradle', 'wrapper', 'gradle-wrapper.jar');
  for (const fixturePath of [
    path.join(sdk, 'platforms', 'android-36', 'android.jar'),
    compilerPath,
    managerPath,
    wrapperPath,
  ]) {
    fs.mkdirSync(path.dirname(fixturePath), {recursive: true});
    fs.writeFileSync(fixturePath, '');
  }
  if (!windowsHost) fs.chmodSync(compilerPath, 0o755);
  return {root, sdk, sdkmanager, compilerPath, managerPath, wrapperPath};
}

function inspectFixture(root, sdk, version = '17.0.12') {
  return inspectPrerequisites(root, {ANDROID_SDK_ROOT: sdk}, {
    platform: process.platform,
    runPowerShellVersion: () => ({status: 0, stdout: '7'}),
    runJavaVersion: () => ({
      status: 0,
      stdout: '',
      stderr: 'openjdk version "' + version + '"',
    }),
  });
}

function expectVerificationFailure(action, code) {
  assert.throws(action, error => error instanceof VerificationError && error.code === code);
}

function readReceipt(root) {
  const receiptText = fs.readFileSync(path.join(root, receiptRelativePath), 'utf8');
  assert.equal(receiptText.at(-1), '\n', 'receipt must end with a newline');
  return JSON.parse(receiptText);
}

test('PowerShell discovery rejects unavailable, unsuccessful and unsupported probes', context => {
  const toolchain = createToolchainFixture(context);
  const rejectedProbes = [
    {status: null, error: new Error('ENOENT')},
    {status: 1},
    {status: 0, stdout: '5'},
    {status: 0, stdout: 'invalid'},
  ];
  for (const powershellProbe of rejectedProbes) {
    expectVerificationFailure(
      () => inspectPrerequisites(toolchain.root, {ANDROID_SDK_ROOT: toolchain.sdk}, {
        platform: process.platform,
        runJavaVersion: () => ({status: 0, stderr: 'openjdk version "17.0.12"'}),
        runPowerShellVersion: () => powershellProbe,
      }),
      'POWERSHELL_7_REQUIRED'
    );
  }
});

test('missing command-line tools produce the SDK manager diagnostic', context => {
  const toolchain = createToolchainFixture(context);
  fs.rmSync(path.join(toolchain.sdk, 'cmdline-tools'), {recursive: true});
  expectVerificationFailure(
    () => inspectFixture(toolchain.root, toolchain.sdk),
    'ANDROID_SDKMANAGER_MISSING'
  );
});

test('a numbered command-line tools installation supplies the SDK manager', context => {
  const toolchain = createToolchainFixture(context);
  const numberedDirectory = path.join(toolchain.sdk, 'cmdline-tools', '14');
  fs.renameSync(path.join(toolchain.sdk, 'cmdline-tools', 'latest'), numberedDirectory);
  assert.equal(
    inspectFixture(toolchain.root, toolchain.sdk).sdkManager,
    path.join(numberedDirectory, 'bin', toolchain.sdkmanager)
  );
});

test('platform and build-tools omissions have distinct diagnostics', context => {
  const missingComponents = [
    ['platforms', 'ANDROID_PLATFORM_36_MISSING'],
    ['build-tools', 'ANDROID_BUILD_TOOLS_35_MISSING'],
  ];
  for (const [componentDirectory, diagnosticCode] of missingComponents) {
    const toolchain = createToolchainFixture(context);
    fs.rmSync(path.join(toolchain.sdk, componentDirectory), {recursive: true});
    expectVerificationFailure(
      () => inspectFixture(toolchain.root, toolchain.sdk),
      diagnosticCode
    );
  }
});

test('Java 17 is required even when the Android toolchain is complete', context => {
  const toolchain = createToolchainFixture(context);
  expectVerificationFailure(
    () => inspectFixture(toolchain.root, toolchain.sdk, '21.0.1'),
    'JAVA_17_REQUIRED'
  );
});

test('a complete toolchain resolves the SDK, manager and wrapper', context => {
  const toolchain = createToolchainFixture(context);
  const detectedTools = inspectFixture(toolchain.root, toolchain.sdk);
  assert.equal(detectedTools.sdk, toolchain.sdk);
  assert.equal(detectedTools.sdkManager, toolchain.managerPath);
  assert.equal(detectedTools.wrapper, toolchain.wrapperPath);
  assert.equal(detectedTools.java, 'java');
  assert.equal(detectedTools.powershell, process.platform === 'win32' ? 'pwsh.exe' : 'pwsh');
});

test('child processes receive an independent environment without signing entries', () => {
  const parentEnvironment = Object.freeze({
    PATH: '/tools',
    JAVA_HOME: '/jdk',
    STREAMING_RADIO_KEYSTORE: '/key',
    STREAMING_RADIO_STORE_FILE: '/legacy-key',
    STREAMING_RADIO_STORE_PASSWORD: 'secret',
    STREAMING_RADIO_KEY_ALIAS: 'alias',
    STREAMING_RADIO_KEY_PASSWORD: 'secret',
    STREAMING_RADIO_STORE_PASSWORD_FILE: '/run/secrets/store-password',
    STREAMING_RADIO_KEY_PASSWORD_FILE: '/run/secrets/key-password',
  });
  const childEnvironment = cleanChildEnv(parentEnvironment);
  assert.notEqual(childEnvironment, parentEnvironment);
  assert.deepEqual(childEnvironment, {PATH: '/tools', JAVA_HOME: '/jdk'});
  assert.equal(parentEnvironment.STREAMING_RADIO_KEYSTORE, '/key');
  assert.equal(parentEnvironment.STREAMING_RADIO_STORE_PASSWORD, 'secret');
});

test('preflight failure emits a readable receipt identifying the failed prerequisite', context => {
  const receiptRoot = createWorkspaceFixture(context, 'preflight');
  assert.equal(main(['--preflight'], {root: receiptRoot, env: {}}), 2);
  const failureReceipt = readReceipt(receiptRoot);
  assert.equal(failureReceipt.status, 'preflight-failed');
  assert.equal(failureReceipt.stages.length, 1);
  const prerequisiteStage = failureReceipt.stages[0];
  assert.equal(prerequisiteStage.name, 'prerequisites');
  assert.equal(prerequisiteStage.status, 'failed');
  assert.equal(prerequisiteStage.error, 'ANDROID_SDK_ENV_MISSING');
});

test('receipt serialization preserves the supplied document and newline', context => {
  const receiptRoot = createWorkspaceFixture(context, 'receipt');
  const suppliedReceipt = {status: 'preflight-passed', stages: []};
  writeReceipt(receiptRoot, suppliedReceipt);
  assert.deepEqual(readReceipt(receiptRoot), suppliedReceipt);
});

test('the shared test gate includes both phone protocol and browser ownership tests', context => {
  assert.equal(typeof toolTests, 'function');
  const gateRoot = createWorkspaceFixture(context, 'phone-gate');
  const gateEnvironment = {...process.env};
  delete gateEnvironment.NODE_TEST_CONTEXT;

  const supportingTests = [
    'tools/check-dependencies.test.cjs',
    'tools/check-source-tree.test.cjs',
    'tools/verify-automotive.test.cjs',
    'tools/install-and-root-state.test.cjs',
    'tools/export-public-source.test.cjs',
    'tools/docker-build.test.cjs',
    'phone-transfer/tests/protocol.test.mjs',
    'phone-transfer/tests/app.test.mjs',
  ];
  for (const relativeTestPath of supportingTests) {
    const fixtureTestPath = path.join(gateRoot, relativeTestPath);
    fs.mkdirSync(path.dirname(fixtureTestPath), {recursive: true});
    fs.writeFileSync(fixtureTestPath, '');
  }

  assert.doesNotThrow(() => toolTests(gateRoot, gateEnvironment));
  for (const requiredPhoneTest of ['protocol.test.mjs', 'app.test.mjs']) {
    const phoneTestPath = path.join(gateRoot, 'phone-transfer', 'tests', requiredPhoneTest);
    fs.writeFileSync(phoneTestPath, "throw new Error('phone transfer gate fixture');\n");
    expectVerificationFailure(() => toolTests(gateRoot, gateEnvironment), 'TOOL_TESTS_FAILED');
    fs.writeFileSync(phoneTestPath, '');
    assert.doesNotThrow(() => toolTests(gateRoot, gateEnvironment));
  }
});

function requireManifestComponent(manifestSource, tagName, componentName, requiredActions) {
  const componentPattern = new RegExp('<' + tagName + '\\b[^>]*>[\\s\\S]*?<\\/' + tagName + '>', 'g');
  const componentBlocks = manifestSource.match(componentPattern) || [];
  const matchingComponents = componentBlocks.filter(componentBlock => {
    const openingTag = componentBlock.slice(0, componentBlock.indexOf('>') + 1);
    return openingTag.match(/\bandroid:name\s*=\s*["']([^"']+)["']/)?.[1] === componentName;
  });
  assert.equal(matchingComponents.length, 1, componentName + ' must be declared exactly once');
  const componentBlock = matchingComponents[0];
  const openingTag = componentBlock.slice(0, componentBlock.indexOf('>') + 1);
  assert.match(openingTag, /\bandroid:exported\s*=\s*["']true["']/);
  const declaredActions = [...componentBlock.matchAll(
    /<action\b[^>]*\bandroid:name\s*=\s*["']([^"']+)["'][^>]*>/g
  )].map(actionMatch => actionMatch[1]);
  for (const actionName of requiredActions) {
    assert.ok(declaredActions.includes(actionName), componentName + ' must handle ' + actionName);
  }
}

function requireSourceContracts(relativePath, contracts) {
  const sourceText = readRepositorySource(relativePath);
  for (const contract of contracts) assert.match(sourceText, contract, relativePath);
  return sourceText;
}

function requireDurationTracking(sourceText, methodNames) {
  const trackerBinding = sourceText.match(
    /\b(?:val|var)\s+(\w+)\s*=\s*PlaybackDurationTracker\s*\(/
  );
  assert.ok(trackerBinding, 'listening duration tracker must be constructed');
  for (const methodName of methodNames) {
    assert.match(
      sourceText,
      new RegExp('\\b' + trackerBinding[1] + '\\s*\\.\\s*' + methodName + '\\s*\\('),
      'duration tracker must call ' + methodName
    );
  }
}

test('cold media-button integration exposes the media service and checks controller access', () => {
  const manifestSource = readRepositorySource('app/src/main/AndroidManifest.xml');
  requireManifestComponent(
    manifestSource, 'receiver', 'androidx.media3.session.MediaButtonReceiver',
    ['android.intent.action.MEDIA_BUTTON']
  );
  requireManifestComponent(
    manifestSource, 'service', '.playback.StreamingRadioService',
    [
      'androidx.media3.session.MediaLibraryService',
      'android.media.browse.MediaBrowserService',
      'android.intent.action.MEDIA_BUTTON',
    ]
  );

  const playbackSource = readRepositorySource(
    'app/src/main/java/com/impostorlabs/streamingradio/playback/StreamingRadioService.kt'
  );
  const callbackFileSource = readRepositorySource(
    'app/src/main/java/com/impostorlabs/streamingradio/playback/StreamingRadioLibraryCallback.kt'
  );
  assert.match(playbackSource, /\baccess\s*\([^)]*\bverifiedLegacyMediaTrust\s*\(/);
  assert.match(playbackSource, /\bStreamingRadioLibraryCallback\s*\(/);
  assert.match(callbackFileSource, /\boverride\s+fun\s+onPlaybackResumption\s*\(/);
  for (const callbackName of ['onMediaButtonEvent', 'onConnect', 'onCustomCommand']) {
    const callbackPattern = new RegExp(
      '\\boverride\\s+fun\\s+' + callbackName + '\\s*\\([\\s\\S]*?(?=\\boverride\\s+fun\\s+|$)'
    );
    const callbackSource = callbackFileSource.match(callbackPattern)?.[0];
    assert.ok(callbackSource, callbackName + ' must remain implemented');
    assert.match(callbackSource, /\bcontrollerAccess\s*\(/, callbackName + ' must check controller access');
  }
});

test('listening-time ordering connects preferences, both players, both settings surfaces and acceptance docs', () => {
  const sharedDataDirectory = 'app/src/main/java/com/impostorlabs/streamingradio/data/';
  const phoneDirectory = 'app/src/phone/java/com/impostorlabs/streamingradio/phone/';
  requireSourceContracts(sharedDataDirectory + 'AppPreferences.kt', [
    /\bconst\s+val\s+KEY_PLAY_MODE\s*=\s*"play_mode"/,
    /\bconst\s+val\s+KEY_MOST_LISTENED_ENABLED\s*=\s*"most_listened_mode_enabled"/,
    /listen_ms_/,
    /\bvar\s+playMode\s*:\s*QueuePlayMode/,
    /\bvar\s+mostListenedModeEnabled\s*:\s*Boolean/,
    /\bfun\s+listeningTimeMs\s*\(\s*channelId\s*:\s*String\s*\)\s*:\s*Long/,
    /\bfun\s+addListeningTimeMs\s*\(\s*channelId\s*:\s*String\s*,\s*deltaMs\s*:\s*Long\s*\)/,
  ]);
  requireSourceContracts(sharedDataDirectory + 'PlaybackOrdering.kt', [
    /\benum\s+class\s+QueuePlayMode\s*\(/,
    /\bclass\s+PlaybackDurationTracker\s*\(/,
    /\bfun\s+update\s*\(\s*stationId\s*:\s*String\?\s*\)\s*:\s*Boolean/,
    /\bfun\s+checkpoint\s*\(\s*\)\s*:\s*Boolean/,
    /\bfun\s+stop\s*\(\s*\)\s*:\s*Boolean/,
  ]);
  requireSourceContracts(sharedDataDirectory + 'PlaylistLibrary.kt', [/\bfun\s+sortByListeningTime\s*\(/]);
  requireSourceContracts(sharedDataDirectory + 'StationCatalog.kt', [
    /\bPlaylistLibrary\s*\.\s*sortByListeningTime\s*\(/,
  ]);

  const playbackSource = requireSourceContracts(
    'app/src/main/java/com/impostorlabs/streamingradio/playback/StreamingRadioService.kt',
    [
      /\bAppPreferences\s*\.\s*KEY_PLAY_MODE\b/,
      /\bAppPreferences\s*\.\s*KEY_MOST_LISTENED_ENABLED\b/,
    ]
  );
  requireDurationTracking(playbackSource, ['update', 'checkpoint', 'stop']);
  requireDurationTracking(readRepositorySource(phoneDirectory + 'PhoneCastRouting.kt'), ['update']);
  requireSourceContracts(phoneDirectory + 'PhoneSettingsActivity.kt', [/\bprefs\s*\.\s*mostListenedModeEnabled\b/]);
  requireSourceContracts(phoneDirectory + 'PhoneLibraryActivity.kt', [/Play mode/, /\bprefs\s*\.\s*playMode\b/]);

  const automotiveSettings = readRepositorySource(
    'app/src/automotive/java/com/impostorlabs/streamingradio/automotive/RadioManagement.kt'
  );
  const toggleCount = [...automotiveSettings.matchAll(
    /"Enable Most listened mode"\s*,\s*prefs\s*\.\s*mostListenedModeEnabled\b/g
  )].length;
  const modeRowCount = [...automotiveSettings.matchAll(
    /Play mode · \$\{\s*prefs\s*\.\s*playMode\s*\.\s*label\s*\}/g
  )].length;
  assert.ok(toggleCount >= 2, 'full-area and dialog settings each need the listening-mode toggle');
  assert.ok(modeRowCount >= 2, 'full-area and dialog settings each need a play-mode selector');
  requireSourceContracts('docs/FEATURE-ACCEPTANCE.md', [/\|\s*SHARED-LISTENING-SORT\s*\|/]);
});

function runVerificationFixture({preflight = false, failedInventory, scanStatus = 1} = {}) {
  const {runInNewContext} = require('node:vm');
  const calls = [];
  let receipt;
  const signingVariables = [
    'STREAMING_RADIO_KEYSTORE', 'STREAMING_RADIO_STORE_FILE',
    'STREAMING_RADIO_STORE_PASSWORD', 'STREAMING_RADIO_KEY_ALIAS',
    'STREAMING_RADIO_KEY_PASSWORD', 'STREAMING_RADIO_STORE_PASSWORD_FILE',
    'STREAMING_RADIO_KEY_PASSWORD_FILE'
  ];
  const parentEnvironment = Object.freeze({
    ANDROID_SDK_ROOT: path.join(repositoryRoot, 'fixture-sdk'),
    PATH: '/fixture-tools',
    ...Object.fromEntries(signingVariables.map(name => [name, 'synthetic']))
  });
  const fixtureModule = {exports: {}};
  const fixtureFs = {
    existsSync: () => true,
    statSync: () => ({mode: 0o755}),
    mkdirSync: () => {},
    writeFileSync: (destination, contents) => {
      assert.equal(destination, path.join(repositoryRoot, receiptRelativePath));
      receipt = JSON.parse(contents);
    },
  };
  const fakeSpawn = (command, args, options) => {
    calls.push({command, args: Array.from(args), options});
    if (args.length === 1 && args[0] === '-version') {
      return {status: 0, stdout: '', stderr: 'openjdk version "17.0.12"'};
    }
    if (args.includes('$PSVersionTable.PSVersion.Major')) {
      return {status: 0, stdout: '7', stderr: ''};
    }
    const inventoryIndex = args.indexOf('--inventory');
    const failedScan = inventoryIndex >= 0 &&
      path.basename(args[inventoryIndex + 1]) === failedInventory;
    return {status: failedScan ? scanStatus : 0, stdout: '', stderr: ''};
  };
  runInNewContext(readRepositorySource('tools/verify-automotive.cjs'), {
    require: name => {
      if (name === 'node:fs') return fixtureFs;
      if (name === 'node:child_process') return {spawnSync: fakeSpawn};
      return require(name);
    },
    module: fixtureModule,
    __dirname: path.join(repositoryRoot, 'tools'),
    process: {
      platform: process.platform,
      execPath: process.execPath,
      env: parentEnvironment,
      stdout: {write: () => {}},
      stderr: {write: () => {}},
    },
  });
  const status = fixtureModule.exports.main(preflight ? ['--preflight'] : [], {
    root: repositoryRoot,
    env: parentEnvironment,
  });
  return {status, receipt, calls, parentEnvironment, signingVariables};
}

test('full verification generates and scans both release inventories separately', () => {
  const {status, receipt, calls} = runVerificationFixture();
  assert.equal(status, 0);
  assert.equal(receipt.status, 'passed');
  const gradleCalls = calls.filter(call => call.args.includes('org.gradle.wrapper.GradleWrapperMain'));
  assert.equal(gradleCalls.length, 1);
  for (const task of [':app:writePhoneReleaseInventory', ':app:writeAutomotiveReleaseInventory']) {
    assert.equal(gradleCalls[0].args.filter(argument => argument === task).length, 1);
  }
  const scans = calls.filter(call => call.args.includes('--inventory'));
  assert.equal(scans.length, 2);
  assert.ok(calls.indexOf(gradleCalls[0]) < calls.indexOf(scans[0]));
  const reportRoot = path.join(repositoryRoot, 'app/build/reports/release');
  assert.deepEqual(scans.map(call => call.args), [
    [
      path.join(repositoryRoot, 'tools/check-dependencies.cjs'),
      '--inventory', path.join(reportRoot, 'runtime-components.json'),
      '--output', path.join(reportRoot, 'dependency-security-scan.json'),
    ],
    [
      path.join(repositoryRoot, 'tools/check-dependencies.cjs'),
      '--inventory', path.join(reportRoot, 'phone-runtime-components.json'),
      '--output', path.join(reportRoot, 'phone-dependency-security-scan.json'),
    ],
  ]);
  for (const call of [...gradleCalls, ...scans]) {
    assert.equal(call.options.env.STREAMING_RADIO_STORE_PASSWORD, undefined);
  }
  assert.deepEqual(receipt.stages.slice(-2).map(stage => [stage.name, stage.status]), [
    ['osv', 'passed'], ['osv-phone', 'passed'],
  ]);
});

test('advisories or scan errors in either inventory fail verification and identify the stage', () => {
  for (const [failedInventory, stageName] of [
    ['runtime-components.json', 'osv'],
    ['phone-runtime-components.json', 'osv-phone'],
  ]) {
    for (const scanStatus of [1, 2]) {
      const {status, receipt} = runVerificationFixture({failedInventory, scanStatus});
      assert.equal(status, 1);
      assert.equal(receipt.status, 'failed');
      assert.equal(receipt.stages.at(-1).name, stageName);
      assert.equal(receipt.stages.at(-1).status, 'failed');
      assert.equal(receipt.stages.at(-1).error, 'OSV_FAILED');
    }
  }
});

test('preflight does not build or scan either release inventory', () => {
  const {status, receipt, calls} = runVerificationFixture({preflight: true});
  assert.equal(status, 0);
  assert.equal(receipt.status, 'preflight-passed');
  assert.ok(calls.every(call => !call.args.includes('org.gradle.wrapper.GradleWrapperMain')));
  assert.ok(calls.every(call => !call.args.includes('--inventory')));
});


test('all verifier subprocesses strip all seven signing variables, including preflight probes', () => {
  for (const preflight of [false, true]) {
    const {status, calls, parentEnvironment, signingVariables} = runVerificationFixture({preflight});
    assert.equal(status, 0);
    assert.equal(signingVariables.length, 7);
    for (const requiredCall of [
      call => call.args.includes('rev-parse'),
      call => call.args.includes('status'),
      call => call.args.length === 1 && call.args[0] === '-version',
      call => call.args.includes('$PSVersionTable.PSVersion.Major'),
      call => call.args.includes(path.join(repositoryRoot, 'tools/check-source-tree.cjs')),
      call => call.args.includes('--test')
    ]) {
      assert.ok(calls.some(requiredCall), 'expected subprocess must actually run');
    }
    for (const call of calls) {
      assert.ok(call.options.env, 'every subprocess must receive an explicit environment');
      assert.notEqual(call.options.env, parentEnvironment);
      assert.equal(call.options.env.PATH, parentEnvironment.PATH);
      assert.equal(call.options.env.ANDROID_SDK_ROOT, parentEnvironment.ANDROID_SDK_ROOT);
      for (const variable of signingVariables) {
        assert.ok(!Object.hasOwn(call.options.env, variable), 'signing entry leaked: ' + variable);
        assert.equal(parentEnvironment[variable], 'synthetic', 'parent environment was mutated');
      }
    }
  }
});

test('artwork DNS uses a bounded daemon executor and the whole-call deadline', () => {
  const source = readRepositorySource(
    'app/src/main/java/com/impostorlabs/streamingradio/ui/BitmapArtworkLoader.kt'
  );
  assert.match(source, /resolverExecutor = ThreadPoolExecutor\(\s*2,\s*2,\s*0L,\s*TimeUnit\.MILLISECONDS,\s*SynchronousQueue<Runnable>\(\),[\s\S]*?isDaemon = true[\s\S]*?ThreadPoolExecutor\.AbortPolicy\(\)/);
  assert.equal([...source.matchAll(/InetAddress\.getAllByName\(/g)].length, 1);
  assert.match(source, /val addresses = window\.resolve\(hostname\)/);

  const resolve = source.slice(source.indexOf('        fun resolve(hostname: String)'),
    source.indexOf('        fun attach(connection: HttpURLConnection)'));
  assert.match(resolve, /val future = FutureTask<Array<InetAddress>> \{ InetAddress\.getAllByName\(hostname\) \}/);
  assert.match(resolve, /activeResolution\.set\(future\)\s*try \{\s*checkActive\(\)\s*resolverExecutor\.execute\(future\)/);
  assert.match(resolve, /val remainingMillis = socketTimeoutMillis\(\)\.toLong\(\)\s*val addresses = future\.get\(remainingMillis, TimeUnit\.MILLISECONDS\)\s*checkActive\(\)/);
  assert.match(resolve, /catch \(timeout: TimeoutException\)[\s\S]*?SocketTimeoutException/);
  assert.match(resolve, /catch \(cancelled: CancellationException\)[\s\S]*?checkActive\(cancelled\)/);
  assert.match(resolve, /catch \(interrupted: InterruptedException\)[\s\S]*?Thread\.currentThread\(\)\.interrupt\(\)/);
  assert.match(resolve, /finally \{\s*activeResolution\.compareAndSet\(future, null\)\s*future\.cancel\(true\)/);
  assert.match(source, /private fun stop\(reason: StopReason\)[\s\S]*?activeResolution\.getAndSet\(null\)\?\.cancel\(true\)[\s\S]*?activeConnection\.getAndSet\(null\)/);
  assert.match(source, /override fun close\(\) \{\s*activeResolution\.getAndSet\(null\)\?\.cancel\(true\)/);
  assert.match(source, /val remaining = endsAt - System\.nanoTime\(\)/);
});
