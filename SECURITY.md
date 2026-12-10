# Security status

Streaming Radio is published by Impostor Labs under Apache License 2.0 (`LICENSE`).
Report suspected security vulnerabilities privately to `impostor.labs@gmail.com`;
do not post private playlists, diagnostic logs, or credentials in public issues.

## Current release verification — 5 December 2026 (v54.4)

- **Signed release builds:** Phone (`5440`) and Android Automotive OS (`5441`)
  release bundles are built with R8 code minification and resource shrinking
  (`isMinifyEnabled = true`, `isShrinkResources = true`), with explicit keep
  rules for `PhoneCastOptionsProvider` and dynamically resolved AAOS browse
  icons (`@drawable/*_aa`).
- **Automated verification:** Phone passes 840 JVM tests (debug and release);
  Automotive passes 541 JVM tests (debug and release). Release lint reports 0
  errors on both flavors. GitHub Actions `Android candidate checks` and
  `phone-transfer-rules` pass on `main`.
- **Dependency scanning:** OSV scans report 0 known advisory matches across 81
  Automotive and 100 Phone runtime components. A no-match result reflects known
  advisories at build time and is not proof of vulnerability absence.

## Implemented security controls

- **Network transport (`SafeHttp`, `network_security_config.xml`):**
  `network_security_config.xml` enforces `cleartextTrafficPermitted="false"`
  for all control-plane, metadata, and hosting domains (`googleapis.com`,
  `gstatic.com`, `musicbrainz.org`, `coverartarchive.org`, `radio-browser.info`,
  `impostorlabs.com`) while permitting arbitrary user-configured HTTP radio
  streams. `SafeHttp` enforces per-request deadlines via a shared daemon
  watchdog and bounded disconnect pool, caps redirects at 5, blocks HTTPS to
  HTTP downgrades, rejects userinfo/fragments, requests `Accept-Encoding:
  identity`, bounds response byte sizes, and applies strict UTF-8 decoding.
- **MediaSession & ContentProvider boundaries:** `MediaControllerAccessPolicy`
  authorizes library browsing and custom commands (favorites, artwork refresh,
  play-mode cycling) via `MEDIA_CONTENT_CONTROL`,
  `MediaSessionManager.isTrustedForMediaControl`, and UID-to-package checks.
  On AAOS, standard transport controls (`Play`/`Pause`/`Next`/`Previous` via
  `onMediaButtonEvent` and transport-only `onConnect` commands) are permitted
  for all callers so vehicle steering-wheel bridges and third-party media
  controllers work reliably without exposing private library data or custom
  mutations. `ArtworkContentProvider` enforces caller authorization, 2-segment
  path and query allowlisting, `canonicalFile` containment, symlink refusal, and
  5 MiB / 1024 px decoding limits.
- **Local data protection:** `android:allowBackup="true"` with strict allowlists
  in `backup_rules.xml` and `data_extraction_rules.xml` backs up only user
  settings (`streaming_radio_prefs.xml`, `appearance.xml`) and saved playlists
  (`playlist_library.xml`, `files/playlists`); caches, artwork blobs, databases,
  and all other app-private files remain excluded. `DiagnosticUrls` redacts URL
  paths, credentials, and query parameters from logs while preserving
  host/endpoint context. No advertising, analytics, or Firebase transfer SDK is
  included.
- **Google Cast receiver (`docs/cast-receiver.html`):** Phone-only sender;
  receiver enforces owner-sender / `ownerToken` takeover rules, sticky explicit
  artwork clear semantics, and public-DNS-only HTTPS artwork filtering.

## Release scope notes

- Public builds ship with an empty starter catalog; users import their own
  playlists or browse the Radio Browser directory. No third-party broadcaster
  streams are bundled.
- Before promoting a release from Google Play closed testing to public
  Production, complete an on-device smoke test of the signed release artifact
  on target Phone (playback + Cast) and AAOS vehicle hardware (cold resume,
  steering-wheel Next/Previous, and audio playback).
