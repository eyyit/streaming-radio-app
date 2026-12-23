# Streaming Radio Regression Locks

This registry (`docs/REGRESSION-LOCKS.json`) is **append-only** and enforced automatically by `tools/check-regression-locks.cjs` inside `tools/verify-automotive.cjs` and GitHub Actions CI.

## Standing Rules

1. **Never delete, skip (`@Ignore` / `.skip`), rename, or weaken a locked test or static invariant** without explicit owner authorization in the current session.
2. **Every bug fix or accepted behavior change MUST append a new `LOCK-NNN` entry** to `docs/REGRESSION-LOCKS.json` with a real regression test reproducing the exact failure mode (never happy-path-only mocks).
3. **Never change a file covered by an existing `LOCK-NNN`** without first reading the relevant lock entries and verifying the full `node tools/verify-automotive.cjs` matrix (including `tools/cast-receiver.test.cjs` and `tools/check-regression-locks.test.cjs`).

## Locked Domains (`LOCK-001` – `LOCK-024`)

- **Cast Playback & Receiver (`LOCK-001` – `LOCK-007`):** Stale-track MIME protection on AAC↔MP3 and extensionless station switches, single-LOAD `autoplay=false` → `PLAY` handshake, `>= 25s` multi-speaker buffering stall runway, Pause-during-buffering reload + unsolicited `PAUSE` watchdog recovery, notification update deduplication, multi-speaker sheet/R8/GMS commit guards, `ownerToken` + `CAST-01` sticky clear, ProGuard `PhoneCastOptionsProvider` keep rules, and release `PhoneCastVerboseLog.ENABLED = false`.
- **AAOS Hardware & Native Host (`LOCK-008` – `LOCK-010`):** Steering-wheel/console Next/Prev/Play/Pause, legacy & Media3 system controller trust, cold-boot idle prime + physical dial resumption, repeat-off lock, codec/bitrate toggle, and Discover fallback.
- **Phone Bluetooth, Android Auto & Lifecycle (`LOCK-011` – `LOCK-013`):** Bluetooth AVRCP ICY track + station-name album sync, Android Auto Coolwalk tabs/subtitle/queue/voice/swipe survival, and phone swipe-away playback stop preserving AAOS/AA.
- **Playlists, Artwork & Privacy (`LOCK-014` – `LOCK-020`):** Tokenized remote playlist identity/order, v49 upgrade migration, mobile library scroll-top stability, Directory filters/quality-sort/probe/SafeHttp deadlines, fuzzy/Deezer hip-hop artwork matching, first-frame logos/zero-blink/3D cube carousel, and `StreamArtwork` HTTPS exact-host allowlist.
- **Billing, Brand & CI Enforcement (`LOCK-021` – `LOCK-024`):** Play Billing 9 `oneTimePurchaseOfferDetailsList` + `offerToken`, Phone play-mode vectors/captions + waveform launcher, CI wiring of `tools/cast-receiver.test.cjs` + `tools/check-regression-locks.test.cjs` inside `tools/verify-automotive.cjs`, and GMS Cast Dynamite drift detection + idle recycle / bounded `:restart` trampoline self-heal (`LOCK-024`).
