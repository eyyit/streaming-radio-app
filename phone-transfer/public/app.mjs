import rawConfig from './config.mjs';
import {pairing, payload, configuration, jsonRequest, databaseRequest, removePair, LIMIT} from './protocol.mjs';

const transferElement = id => document.getElementById(id);
const transferStatus = (text, failure = false) => {
  const notice = transferElement('status');
  notice.textContent = text;
  notice.classList.toggle('failure', failure);
};
const TRANSFER_STORAGE_KEY = 'streaming-radio-phone-transfer-v1';
const TRANSFER_TAB_LOCK = 'streaming-radio-phone-transfer-tab-v1';
const pairingFragment = location.hash;
history.replaceState(null, '', location.pathname + location.search);

let transferJournal, transferConfig, phoneIdentity, pairingDetails, remoteTransfer;
let playlistFile = null;
let transferBusy = false;
let transferEnded = false;
let transferSubmitted = false;
let terminalCleanupComplete = false;
const deletedTransferPairs = new Set();
let releaseTransferTab;
const transferTabLifetime = new Promise(resolve => { releaseTransferTab = resolve; });

// Reading the policy must leave the capability and active transfer in this tab.
const privacyLink = transferElement('privacy').querySelector('a');
if (privacyLink) {
  privacyLink.target = '_blank';
  privacyLink.rel = 'noopener noreferrer';
}

const saveTransferJournal = (journal = transferJournal) =>
  localStorage.setItem(TRANSFER_STORAGE_KEY, JSON.stringify(journal));
const transferRequest = (path, method, value) =>
  databaseRequest(transferConfig, phoneIdentity.idToken, path, method, value);

async function deleteTransferPair(id) {
  if (!deletedTransferPairs.has(id)) {
    await removePair(transferConfig, phoneIdentity.idToken, id);
    deletedTransferPairs.add(id);
  }
  const nextJournal = {
    ...transferJournal,
    pending: transferJournal.pending.filter(record => record.id !== id),
  };
  // Keep both the durable and in-memory journal intact if persistence fails.
  // A retry after remote deletion only needs to finish this local write.
  saveTransferJournal(nextJournal);
  transferJournal = nextJournal;
}

function hideTransferPanel(id) {
  const panel = transferElement(id);
  // Move focus before hiding: browsers may otherwise silently focus the body.
  if (panel.contains(document.activeElement)) {
    const heading = transferElement('heading');
    heading.setAttribute('tabindex', '-1');
    heading.focus();
  }
  panel.hidden = true;
}

function setTransferBusy(busy) {
  if (busy && (transferElement('form').contains(document.activeElement) ||
      transferElement('cancel') === document.activeElement)) {
    const heading = transferElement('heading');
    heading.setAttribute('tabindex', '-1');
    heading.focus();
  }
  transferBusy = busy;
  transferElement('form').setAttribute('aria-busy', String(busy));
  transferElement('send').disabled = busy;
}

function clearTransferErrors() {
  for (const id of ['url', 'file', 'name']) {
    transferElement(id).removeAttribute('aria-invalid');
  }
}

function showTransferEntry(file = playlistFile) {
  playlistFile = file;
  const hasFile = Boolean(file);
  transferElement('heading').textContent = hasFile ? 'Send a file' : 'Send a playlist';
  transferElement('form').hidden = false;
  if (hasFile) hideTransferPanel('url-fields');
  else transferElement('url-fields').hidden = false;
  transferElement('url').disabled = hasFile;
  if (hasFile) transferElement('file-details').hidden = false;
  else hideTransferPanel('file-details');
  transferElement('file-note').hidden = !hasFile;
  transferElement('file-note').textContent =
    'Ready to send to car. Changes to this file will not automatically update the car.';
  transferElement('or').hidden = hasFile;
  transferElement('choose').textContent = hasFile ? 'Choose another file' : 'Choose M3U file';
  for (const elementId of ['sent', 'error', 'cancel', 'result-note']) {
    hideTransferPanel(elementId);
  }
  if (hasFile) hideTransferPanel('privacy');
  else transferElement('privacy').hidden = false;
  clearTransferErrors();
  if (hasFile) {
    transferElement('filename').textContent = file.name;
    const kilobytes = Math.max(1, Math.ceil(file.size / 1024));
    transferElement('filesize').textContent = `${kilobytes} KB · M3U playlist`;
  }
  transferStatus(hasFile ? '' : 'Connected to your car');
}

function showTransferSent(name) {
  transferSubmitted = true;
  clearTransferErrors();
  transferElement('heading').textContent = 'Sent to your car';
  transferStatus('Confirm on the car screen');
  for (const elementId of ['form', 'error', 'privacy']) {
    hideTransferPanel(elementId);
  }
  for (const elementId of ['sent', 'cancel', 'result-note']) {
    transferElement(elementId).hidden = false;
  }
  transferElement('sent-name').textContent = name || 'Your playlist';
  transferElement('result-note').textContent =
    'After adding, the car attempts to delete the temporary transfer.';
}

function showTransferFileError(error) {
  transferElement('heading').textContent = 'Could not send';
  transferElement('file').setAttribute('aria-invalid', 'true');
  transferStatus(playlistFile?.size > LIMIT
    ? 'This file is too large. Choose a file up to 1 MiB.'
    : error.message, true);
  transferElement('error-detail').textContent = error.message.includes('HLS')
    ? 'It appears to be an HLS playback manifest. Use an M3U station list containing station stream URLs.'
    : error.message;
  hideTransferPanel('form');
  transferElement('error').hidden = false;
  hideTransferPanel('privacy');
  transferElement('result-note').hidden = false;
  transferElement('result-note').textContent = 'Nothing was changed in your car.';
}

async function closeTransfer() {
  if (transferBusy || terminalCleanupComplete || !pairingDetails || !phoneIdentity) return;
  setTransferBusy(true);
  transferEnded = true;
  transferElement('heading').textContent = 'Closing transfer';
  for (const elementId of ['form', 'error', 'sent']) {
    hideTransferPanel(elementId);
  }
  const cleanupButton = transferElement('cancel');
  cleanupButton.hidden = false;
  cleanupButton.disabled = true;
  cleanupButton.setAttribute('aria-busy', 'true');
  try {
    await deleteTransferPair(pairingDetails.id);
    terminalCleanupComplete = true;
    transferElement('heading').textContent = 'Transfer closed';
    transferStatus('Temporary transfer deleted.');
    hideTransferPanel('cancel');
  } catch {
    transferStatus('Cleanup is pending. Reconnect and retry.', true);
    cleanupButton.textContent = 'Retry cleanup';
  } finally {
    setTransferBusy(false);
    cleanupButton.disabled = false;
    cleanupButton.setAttribute('aria-busy', 'false');
    if (terminalCleanupComplete) {
      // Release in the next task, after cleanup, persistence and UI settlement.
      // All handlers are inert before another tab can acquire the journal.
      setTimeout(releaseTransferTab, 0);
    }
  }
}

async function authenticateTransferPhone() {
  if (!transferJournal.refreshToken) {
    return jsonRequest(
      `https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${encodeURIComponent(transferConfig.apiKey)}`,
      {method: 'POST', body: JSON.stringify({returnSecureToken: true})}
    );
  }
  const tokenReply = await jsonRequest(
    `https://securetoken.googleapis.com/v1/token?key=${encodeURIComponent(transferConfig.apiKey)}`,
    {
      method: 'POST',
      headers: {'Content-Type': 'application/x-www-form-urlencoded'},
      body: new URLSearchParams({
        grant_type: 'refresh_token',
        refresh_token: transferJournal.refreshToken,
      }).toString(),
    }
  );
  return {
    idToken: tokenReply.id_token,
    localId: tokenReply.user_id,
    refreshToken: tokenReply.refresh_token,
  };
}

async function expireTransfer() {
  if (transferEnded || transferSubmitted) return;
  if (transferBusy) {
    // Submission owns the session until its bounded request settles.
    setTimeout(expireTransfer, 250);
    return;
  }
  await closeTransfer();
  if (transferElement('cancel').hidden) {
    transferStatus('Transfer expired. Open a new QR code.');
  }
}

async function beginTransferSession() {
  transferConfig = configuration(rawConfig);
  transferJournal = JSON.parse(
    localStorage.getItem(TRANSFER_STORAGE_KEY) || '{"pending":[]}'
  );
  if (!Array.isArray(transferJournal.pending)) {
    throw new Error('Browser storage unavailable.');
  }

  phoneIdentity = await authenticateTransferPhone();
  transferJournal.refreshToken = phoneIdentity.refreshToken;
  saveTransferJournal();

  for (const cleanupRecord of [...transferJournal.pending]) {
    if (!(cleanupRecord.expiresAt <= Date.now())) continue;
    try {
      await deleteTransferPair(cleanupRecord.id);
    } catch {
      // Keep the record so a later session can retry deletion.
    }
  }

  pairingDetails = pairing(pairingFragment);
  const alreadyRecorded = transferJournal.pending.some(record => record.id === pairingDetails.id);
  if (!alreadyRecorded) {
    if (transferJournal.pending.length >= 16) {
      throw new Error('Previous transfers need cleanup. Reconnect and try again.');
    }
    // Save deletion details before a claim whose response could be lost.
    transferJournal.pending.push({id: pairingDetails.id, expiresAt: Date.now() + 300000});
    saveTransferJournal();
  }

  await transferRequest(`claims/${pairingDetails.id}`, 'PUT', {
    phoneUid: phoneIdentity.localId,
    secret: pairingDetails.secret,
  });
  remoteTransfer = await transferRequest(`transfers/${pairingDetails.id}`);
  if (remoteTransfer.status !== 'waiting') {
    throw new Error('This transfer was already sent. Open a new QR code.');
  }
  const activeRecord = transferJournal.pending.find(record => record.id === pairingDetails.id);
  activeRecord.expiresAt = remoteTransfer.expiresAt;
  saveTransferJournal();
  showTransferEntry(null);
  setTimeout(expireTransfer, Math.max(0, remoteTransfer.expiresAt - Date.now()));
}

function chooseTransferFile() {
  if (transferBusy || transferEnded || transferSubmitted) return;
  transferElement('file').click();
}

async function submitTransfer(event) {
  event.preventDefault();
  if (transferBusy || transferEnded || transferSubmitted) return;
  setTransferBusy(true);
  clearTransferErrors();
  try {
    let transferPayload;
    const name = transferElement('name').value.trim();
    if (name.length > 512 || name.includes('\u0000')) {
      transferElement('name').setAttribute('aria-invalid', 'true');
      transferStatus('Use a name up to 512 characters without NUL bytes.', true);
      return;
    }
    try {
      if (playlistFile && playlistFile.size > LIMIT) {
        throw new Error('Choose a file up to 1 MiB.');
      }
      const playlistValue = playlistFile
        ? new TextDecoder('utf-8', {fatal: true}).decode(await playlistFile.arrayBuffer())
        : transferElement('url').value.trim();
      transferPayload = payload(
        playlistFile ? 'file' : 'url', playlistValue, name
      );
    } catch (error) {
      const fileProblem = error instanceof TypeError
        ? new Error('Choose a UTF-8 M3U station list.')
        : error;
      if (playlistFile) showTransferFileError(fileProblem);
      else {
        transferElement('url').setAttribute('aria-invalid', 'true');
        transferStatus(fileProblem.message, true);
      }
      return;
    }
    if (!transferPayload) return;

    try {
      if (transferEnded || Date.now() >= remoteTransfer.expiresAt) {
        throw new Error('Transfer expired. Open a new QR code.');
      }
      await transferRequest(`transfers/${pairingDetails.id}`, 'PUT', {
        ...remoteTransfer,
        status: 'submitted',
        payload: transferPayload,
      });
      showTransferSent(transferPayload.name || playlistFile?.name);
    } catch {
      // Read back a one-use submission before offering another attempt.
      try {
        const submittedTransfer = await transferRequest(`transfers/${pairingDetails.id}`);
        if (submittedTransfer?.status === 'submitted') {
          showTransferSent(submittedTransfer.payload?.name || playlistFile?.name);
        } else {
          transferStatus('Could not send. Reconnect and try Send to car again.', true);
        }
      } catch {
        transferStatus('Transfer unavailable or expired. Reconnect to retry or cancel.', true);
      }
      transferElement('cancel').hidden = false;
    }
  } finally {
    setTransferBusy(false);
  }
}

function showTransferStartupError(error) {
  const transferEnabled = Boolean(rawConfig.enabled);
  transferElement('heading').textContent = transferEnabled
    ? 'Could not connect'
    : 'Phone transfer is not active yet';
  transferStatus(
    transferEnabled ? error.message : 'Use Add playlist in the car to enter a playlist URL.',
    transferEnabled
  );
  if (pairingDetails && phoneIdentity) {
    transferElement('cancel').hidden = false;
    transferElement('cancel').textContent = 'Retry cleanup';
  }
}

async function ownTransferTab() {
  if (!navigator?.locks?.request) {
    transferElement('heading').textContent = 'Could not connect';
    transferStatus('This browser cannot safely manage a transfer. Use a supported browser.', true);
    hideTransferPanel('form');
    return;
  }
  await navigator.locks.request(
    TRANSFER_TAB_LOCK,
    {mode: 'exclusive', ifAvailable: true},
    async tabOwnership => {
      if (!tabOwnership) {
        transferElement('heading').textContent = 'Transfer already open';
        transferStatus('Close the other transfer tab, then rescan the active QR code in the car. Reloading cannot restore this link.', true);
        hideTransferPanel('form');
        return;
      }
      try {
        await beginTransferSession();
      } catch (error) {
        showTransferStartupError(error);
      }
      // Keep ownership through submission, cleanup retries and journal writes.
      await transferTabLifetime;
    }
  );
}

transferElement('choose').addEventListener('click', chooseTransferFile);
transferElement('recover-file').addEventListener('click', chooseTransferFile);
transferElement('recover-url').addEventListener('click', () => {
  if (!transferBusy && !transferEnded && !transferSubmitted) showTransferEntry(null);
});
transferElement('file').addEventListener('change', () => {
  const picker = transferElement('file');
  if (!transferBusy && !transferEnded && !transferSubmitted && picker.files[0]) {
    showTransferEntry(picker.files[0]);
  }
  // Allow another change event when the user selects the same file again.
  picker.value = '';
});
transferElement('form').addEventListener('submit', submitTransfer);
transferElement('cancel').addEventListener('click', closeTransfer);

ownTransferTab().catch(showTransferStartupError);
