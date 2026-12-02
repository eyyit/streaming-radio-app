# Frozen synthetic HLS artwork test vectors

Author / Rights Holder: Elliott Friedman / Impostor Labs (test-only synthetic silence vectors, licensed under Apache-2.0 with this repository).
Origin: Copied 2026-11-05 from internal Impostor Labs relay test fixtures (`streams/go-relay/internal/hls/testdata/artwork`).
Content: Offline-generated synthetic silence audio and packed ID3/AAC/MP3 test frames, not broadcaster recordings or third-party music. Android unit tests verify exact fixture ranges without regenerating vectors. The wire contract is documented in `HLS_ARTWORK.md`.

Verified file inventory (1 December 2026):
- `HLS_ARTWORK.md` (3195 bytes) `sha256:dc3fb6c7f3e637ab253d01a43e65f88ae0457b5044ec58f1ae09b24cb9280a3b`
- `manifest.json` (4827 bytes) `sha256:e9b56d636994d58dd5e62070b95614f05510975f4b8a28abfecd6f70feb25668`
- `invalid-art-clears-and-title-controls.packed` (10389 bytes) `sha256:f7eeab0ac104d4fd27851929033b90c5b78a6950ad200287f4c1ce714dcf2fd7`
- `snapshots-and-artwork-changes.packed` (17443 bytes) `sha256:bea0726c9e6226a487c00913513fa2b819c1945627cd76f604f2cf11e43ac707`
- `source-silence.aac` (602 bytes) `sha256:f801a9c81231bbcaabe92ae6a2fef192b34024fb079030f98d017cf184896f1d`
- `source-silence.mp3` (16718 bytes) `sha256:6f2e9108a6dea74fee9208e778533a02927f9b352be2cf35610baf9a231d285b`
- `timestamp-wrap-and-discontinuity.packed` (814 bytes) `sha256:2a488b2d306256334941196ddb2937b3a0ffc7b9c324a9b668622368b7a1eddb`
