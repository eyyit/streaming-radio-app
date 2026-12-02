export const LIMIT = 1048576;
const MAX_STATIONS = 500;
export const HEX = /^[a-f0-9]{64}$/;

export function pairing(fragment) {
  const pairingFields = new URLSearchParams(fragment.replace(/^#/, ''));
  const sessionId = pairingFields.get('s');
  const sessionSecret = pairingFields.get('k');
  if (!HEX.test(sessionId || '') || !HEX.test(sessionSecret || '')) {
    throw new Error('Rescan the active QR code from the parked car. If it has expired, open a new QR code.');
  }
  return {id: sessionId, secret: sessionSecret};
}

export function payload(kind, value, name = '') {
  if (!['url', 'file'].includes(kind) || typeof value !== 'string' ||
      typeof name !== 'string' || name.length > 512 || name.includes('\u0000') || !value.length ||
      new TextEncoder().encode(value).length > LIMIT) {
    throw new Error('Use a playlist up to 1 MiB and a name up to 512 characters.');
  }
  if (kind === 'url') {
    let playlistAddress;
    try {
      playlistAddress = new URL(value);
    } catch {
      throw new Error('Enter a valid playlist URL.');
    }
    if (playlistAddress.protocol !== 'https:' || playlistAddress.username || playlistAddress.password ||
        value.length > 4096 || playlistAddress.href.length > 4096) {
      throw new Error('Enter an HTTPS playlist URL without credentials, up to 4096 characters.');
    }
    value = playlistAddress.href;
  } else {
    if (value.includes('\u0000') || !validUnicode(value)) {
      throw new Error('Choose a UTF-8 M3U station list without NUL bytes.');
    }
    let stationCount = 0;
    // Kotlin lineSequence accepts all three line endings. Preserve the file bytes.
    for (const rawLine of value.split(/\r\n|\r|\n/)) {
      const line = rawLine.trim();
      if (/^#EXT-X-/i.test(line)) {
        throw new Error('Choose a station playlist, not an HLS media manifest.');
      }
      if (!/^https?:\/\//i.test(line)) continue;
      let stationAddress;
      try {
        stationAddress = new URL(line);
      } catch { continue; }
      if (!['http:', 'https:'].includes(stationAddress.protocol)) continue;
      // Android counts playable rows before removing duplicate stream addresses.
      stationCount += 1;
      if (stationCount > MAX_STATIONS) {
        throw new Error('Choose a station list with at most 500 station entries.');
      }
    }
    if (stationCount === 0) {
      throw new Error('Choose an M3U station list containing absolute HTTP or HTTPS stream URLs.');
    }
  }
  return {kind, value, name};
}

function validUnicode(text) {
  for (let index = 0; index < text.length; index += 1) {
    const unit = text.charCodeAt(index);
    if (unit >= 0xd800 && unit <= 0xdbff) {
      const next = text.charCodeAt(++index);
      if (!(next >= 0xdc00 && next <= 0xdfff)) return false;
    } else if (unit >= 0xdc00 && unit <= 0xdfff) {
      return false;
    }
  }
  return true;
}

export function configuration(config) {
  if (config.enabled !== true || !/^[A-Za-z0-9_-]{20,}$/.test(config.apiKey || '')) {
    throw new Error('Phone transfer is not configured yet.');
  }
  const providerEndpoint = new URL(config.databaseUrl);
  if (providerEndpoint.protocol !== 'https:' || providerEndpoint.username || providerEndpoint.password || providerEndpoint.port ||
      providerEndpoint.pathname !== '/' || providerEndpoint.search || providerEndpoint.hash ||
      !/^[a-z0-9-]+(?:\.[a-z0-9-]+)?\.(?:firebaseio\.com|firebasedatabase\.app)$/.test(providerEndpoint.hostname)) {
    throw new Error('Invalid Firebase database configuration.');
  }
  return {...config, databaseUrl: providerEndpoint.origin};
}

export async function jsonRequest(url, options = {}, fetcher = fetch) {
  const transferOptions = {
    ...options,
    redirect: 'error',
    credentials: 'omit',
    cache: 'no-store',
    referrerPolicy: 'no-referrer',
    signal: AbortSignal.timeout(15000),
    headers: {'Content-Type': 'application/json', ...options.headers},
  };
  const transferResponse = await fetcher(url, transferOptions);
  if (!transferResponse.ok) {
    throw new Error('Transfer unavailable or expired. Try a new QR code.');
  }
  return transferResponse.json();
}

export function databaseRequest(config, token, path, method = 'GET', value) {
  const transferEndpoint = `${config.databaseUrl}/${path}.json?auth=${encodeURIComponent(token)}`;
  const databaseOptions = {
    method,
    ...(value === undefined ? {} : {body: JSON.stringify(value)}),
  };
  return jsonRequest(transferEndpoint, databaseOptions);
}

export function removePair(config, token, id) {
  if (!HEX.test(id)) throw new Error('Invalid session.');
  // Delete both records together while the claim still authorizes cleanup.
  const pairedRecordDeletion = {
    [`claims/${id}`]: null,
    [`transfers/${id}`]: null,
  };
  return databaseRequest(config, token, '', 'PATCH', pairedRecordDeletion);
}
