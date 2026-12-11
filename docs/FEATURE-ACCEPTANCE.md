# Streaming Radio feature acceptance inventory

Use this baseline with the [feature preservation gate](WORKSTREAMS.md#feature-preservation-gate).
Every applicable check needs evidence from the candidate being released. A prior
approval defines expected behavior; a prior test result does not verify a new
artifact. Reconcile missing features with the owner-approved baseline before
release. Failed or unverified checks hold the affected release.

## Phone and tablet

- **Player navigation.** Exercise portrait compact and full-screen playback,
  the portrait wheel transition in both directions, and landscape L3-C. Check
  station-details tap, compact-cover tap and vertical cover swipe. Destination
  artwork stays hidden until the shared cover arrives. Include tablet evidence
  where supported and compare with the [design system](DESIGN-SYSTEM.md).
- **Horizontal carousel.** Apply the
  [drag acceptance check](WORKSTREAMS.md#feature-preservation-gate) in compact
  and full-screen views, in both directions. The current and actual neighboring
  covers share their moving edge halfway through the drag; the turn completes
  before finger release. Check cancellation, rounded artwork, stable bounds,
  metadata settling with the incoming cover, and next/previous with shuffle.
- **Library and artwork.** Apply the
  [first-frame check](WORKSTREAMS.md#feature-preservation-gate) during cold launch,
  manual scrolling and automatic scrolling. Available logos or station-specific
  fallbacks appear on the first visible frame, including offline with cached
  art. Keep that choice stable while the row is visible; newly available artwork
  may appear on its next entry. All stations and Favorites browse independently
  of Playing from. Opening the library from station details centers the active
  station on its first frame. Check unavailable logos, disabled or missing album
  artwork, image fit and layout stability.
- **Playlists and onboarding.** Exercise local M3U and hosted HTTPS imports,
  logo previews, cancellation, errors, Settings > Playlists, name/order edits
  and queue scope after playlist selection. Preview, cancel and failure must
  not change the saved library. Explicit imports survive restart. Check the
  listening-time ordering baseline below. The gesture guide appears once with
  a loaded station and stays dismissed on later visits.
- **Transport and metadata.** Check play/pause, previous/next and the
  owner-approved Phone play-mode design: original Impostor Labs vector drawables
  `ic_play_mode_ordered_phone.xml`, `ic_play_mode_most_listened_phone.xml` and
  `ic_play_mode_shuffle_phone.xml`, paired respectively with the visible
  captions `Saved order`, `Most listened` and `Shuffle`, as implemented in
  [PhonePlaybackActivity.kt](../app/src/phone/java/com/impostorlabs/streamingradio/phone/PhonePlaybackActivity.kt).
  The legacy phone dot-shuffle PNGs were removed with owner approval.
  Check favorites, connecting/buffering without layout movement, long metadata,
  AAC profile and bitrate labels. Verify the two-line playback-buffer dialog
  and notification controls, including artwork while paused and the accepted
  media-card seek bar, shuffle, heart and navigation.
- **Cast.** Use actual receiver evidence for discovery, speaker-only playback,
  volume, phone handoff and notification routing. Exercise MP3, AAC/HLS and
  FLAC, an actual error and recovery, and Disconnect while the receiver keeps
  playing. Unknown stream-format evidence must not produce a speculative warning.

## AAOS

- Verify entry through the native media host, browsing, collection selection,
  playback and next/previous/shuffle. Keep native management parked-only.
  Use the [two-flavor verifier](../tools/verify-automotive.cjs) for Gradle
  Debug/Release unit tests and the existing
  [instrumentation smoke tests](../app/src/androidTestAutomotive/java/com/impostorlabs/streamingradio/automotive/PrototypeSmokeInstrumentation.kt)
  for runtime acceptance, alongside the [design system](DESIGN-SYSTEM.md).
  The verifier assembles the automotive instrumentation APK; running its tests
  requires a separate runtime check. Standalone screenshot and internal-check
  archives are excluded from the public source tree.
  The OEM host owns the driving player; a parked prototype is not its replacement.
- Compare the approved player-only/split references, empty and populated
  Favorites, artwork picker/fallback, long metadata, audio-profile labels,
  Settings, artwork-loading descriptions and legal notices. Obtain runtime
  evidence for the actual host wherever the behavior depends on it.
- **AAOS Hardware Media Buttons & Station Navigation (RELEASE-BLOCKING CONTRACT).**
  Never regress steering-wheel or console Next/Previous/Play/Pause controls on
  AAOS. Every AAOS candidate must pass automated contract tests in
  `StartupResumptionServiceTest` verifying:
  1. `StreamingRadioLibraryCallback.onConnect()` and `onMediaButtonEvent()`
     accept **any** controller (including OEM `SYSTEM_UID`, cross-user car
     input services, `UNKNOWN_UID`, and untrusted third-party controllers) for
     standard transport (`Play`/`Pause`/`Next`/`Previous`/`Skip`/`Step`) while
     keeping privileged custom commands (`editFavorites`, `refreshArtwork`,
     mode cycling) and library browsing gated by `MediaControllerAccessPolicy`.
  2. `ActiveStreamPlayerProxy` removes `COMMAND_SET_REPEAT_MODE` and locks
     `repeatMode = Player.REPEAT_MODE_OFF` so the car host can never trap Next
     in single-station repeat.
  3. Repeated Next and Previous presses (both via `onMediaButtonEvent` and
     `seekToNext`/`seekToPrevious`) advance sequentially through distinct
     stations in `All stations` / active collection without repeating the same
     station, in both `Saved order` and `Shuffle`.
  4. Verify on physical Volvo hardware before promoting from closed testing to
     Production: steering-wheel `<` / `>`, center-console `<` / `>`, and
     Now Playing station/collection/play-mode display with `Show codec and
     bitrate` OFF and ON.
- Verify cold physical play/pause-dial resumption from the Home media tile
  without first opening the app. Preserve `StreamingRadioService.onCreate()`
  idle priming of `preferredResumeStation()` (non-`STATE_NONE`, `playWhenReady = false`,
  no `prepare()`, no spurious visit), `ActiveStreamPlayerProxy` auto-prepare on
  `play()`/`setPlayWhenReady(true)`, 3-arg `onPlaybackResumption(session, controller, isForPlayback)`,
  the Media3 media-button receiver, and AAOS transport-button access.
- Verify AAOS Settings toggles: `Show track and station artwork` (renamed from
  `Automatic track and station artwork`) and `Show codec and bitrate` (default
  OFF; hides codec/bitrate so Line 3 shows `Station · Collection [· Shuffle/Most
  listened]` with default `Saved order` omitted; ON moves Station to Line 2 and
  shows `$codec/$bitrate` on Line 3).
- Firebase QR phone-to-car playlist transfer and ZXing Core were removed; AAOS
  adds stations via the built-in Radio Browser directory or playlist URL entry.
- AAOS Media Center first-launch & Discover contract (approved 11 December 2026):
  1. `Discover` (`ROUTE_DISCOVER`, backed live by `DirectoryLookupClient` / radio-browser.info
     with 15-minute in-memory caching) is exposed as a top-level AAOS browse tab:
     shown as the **sole root tab** (`[Discover]`) when the saved library is empty so clean
     installs immediately present playable stations with zero empty/broken tabs, and
     automatically expanding to `[All stations, Playlists, Discover]` once 1+ station is saved.
  2. Playing a `Discover` station builds a scrollable `Discover` queue for Next/Previous
     without overwriting `activeBrowseParent` to `ROUTE_DISCOVER`. Favoriting a `Discover`
     station persists it to `StationCatalog` (`Radio Directory`) and `starredIds`.
  3. When offline with an empty saved library, `StreamingRadioService` publishes a session-level
     actionable `"Browse directory"` error resolution (`PlaybackException` with
     `EXTRAS_KEY_ERROR_RESOLUTION_ACTION_*_COMPAT`) that launches `AutomotiveSettingsActivity`
     directly in `Browse directory` mode, clearing automatically once stations load or are added.
  4. `verifiedSystemMediaTrust` trusts verified system `MEDIA_CONTENT_CONTROL` / `SYSTEM_UID`
     controllers for both legacy and Media3 controllers while keeping third-party apps denied.

## Shared and distribution

- Run the existing two-flavor verifier. Check playlist edits and ordering,
  favorites, queue scope, stream formats, metadata and artwork through both
  entry points. Verify saved data when upgrading from the prior release.
  Follow the [shared release contract](WORKSTREAMS.md#shared-update-and-release-contract)
  for matched visible versions and separate artifact evidence.
- Preserve listening-time ordering for All stations and Favorites, including
  local and Cast listening where applicable. Ties retain saved order; disabling
  the option restores saved order. Individual playlists retain M3U order.
  Earlier acceptance notes called the phone control Station order / Most
  listened (by time) and the AAOS control Sort stations by listening time.
  Reconcile those historical labels with the candidate's Most listened mode
  and Play mode controls; a label difference cannot waive the behavior check.
- Preserve the missing-track grace of 30 seconds or two ICY intervals, capped
  at five minutes, the `.artwork` authority and the approved design rules.
  Keep separate Privacy policy and Open-source licenses viewers with no About
  screen.
- Inspect each artifact's package, version code, target track, waveform app
  artwork, source provenance, empty public starter and privacy disclosures.
  Record store state separately from source, build and runtime results.
- Complete the attribution review below for both phone and automotive artifacts.
  Apache-2.0 remains the application license; dependencies and adapted assets
  retain their own notices.

## Release attribution evidence

Use the [application license](../LICENSE),
[third-party inventory](../THIRD-PARTY-NOTICES.md) and
[bundled application notices](../app/src/main/assets/legal/open-source-notices.txt)
as the starting record. The bundled application attribution names
Copyright (C) 2026 Elliott Friedman / Impostor Labs. Preserve that attribution
and all applicable dependency and asset notices.

For each candidate:

1. Record the actual resolved runtime components for each flavor using
   `:app:writePhoneReleaseInventory` (99 components) and
   `:app:writeAutomotiveReleaseInventory` (80 components), including phone Cast
   transitive dependencies, and run `tools/check-dependencies.cjs`
   against both inventories. Match those records to the APK/AAB digest and
   packaged legal assets.
2. Check that the artifact includes the
   [Apache text](../app/src/main/assets/legal/apache-2.0.txt),
   [application notices](../app/src/main/assets/legal/open-source-notices.txt),
   [direct dependency notices](../app/src/main/assets/legal/dependency-notices.txt),
   [runtime notices](../app/src/main/assets/legal/runtime-dependency-notices.txt),
   [Lucide ISC and Feather MIT text](../app/src/main/assets/legal/lucide-isc.txt)
   and [OpenAI MIT text](../app/src/main/assets/legal/openai-loading-indicator-MIT.txt).
   Retain the applicable copyright, permission and disclaimer text, including
   Lucide contributors, Cole Bemis/Feather and Copyright 2025 OpenAI.
3. Open Settings > Open-source licenses on both variants and confirm the
   packaged notices are readable. Capture the result for the exact candidate.
   Do not add an About screen to satisfy attribution.
4. Reconcile any additional contribution or permission claim against an
   identifiable record naming the contributor, covered material and permission
   scope. Workstream responsibility is not a copyright assignment. An assertion
   without supporting evidence remains unresolved and blocks distribution of
   material whose required permission or credit cannot be established.
5. Review the candidate's applicable Google SDK terms separately. Application
   licensing does not establish rights to station streams, names, logos or
   recordings. Preserve the empty public starter until scoped rights exist.

A complete receipt identifies the evidence path, artifact and review result.
A notice file in source alone does not prove that the installed app contains it.

## Historical acceptance and credit notes

Earlier versions of this inventory cited private phone conversations and
recordings: the v17 wide-cube transition, L3-C selection, second-Pixel carousel
recordings, first-visible-frame logos reconfirmed on 15 November, import and
onboarding approvals, the two-line buffer dialog, media-card controls and Cast
volume/disconnect behavior. The AAOS notes cited the v14 return to the native
host and approved S8/P8 references. These are retained as reported approval
history; the recordings and conversations are not supplied here. Obtain the
relevant evidence before marking a candidate accepted.

The standalone repository includes a root `NOTICE` file exported alongside
`LICENSE` and `THIRD-PARTY-NOTICES.md` by `tools/export-public-source.cjs`.
Preserve the Impostor Labs attribution and all third-party dependency and
adapted-asset notices documented in `THIRD-PARTY-NOTICES.md` and packaged in
`app/src/main/assets/legal/`.

## Candidate receipt rows

Copy these stable IDs into the candidate receipt. Assign **pass**, **fail** or
**unverified** to each applicable row, with evidence. Explain platform exclusions;
do not use them to hide missing runtime evidence.

Record source SHA, or source-manifest digest for an export without a Git SHA;
variant (phone, tablet or AAOS); version code; artifact SHA-256; build and runtime
environment; device model and OS/build; app version; receiver/host if relevant;
test date; command or procedure; and evidence location. Unsigned artifacts can
support local checks; release artifacts must be signed. Automated logs and
runtime captures must identify the same candidate. Recheck changed inputs.

| ID | Variant | Baseline and available automated coverage | Required candidate evidence |
|---|---|---|---|
| PHONE-COVER-DRAG | Phone, tablet | [Design](DESIGN-SYSTEM.md); [drag baseline](WORKSTREAMS.md#feature-preservation-gate). [PhoneFlowUiTest](../app/src/testPhone/java/com/impostorlabs/streamingradio/phone/PhoneFlowUiTest.kt) does not prove physical dragging or rendering. | Record compact and full-screen drags in both directions: shared moving edge halfway, completed turn before release and metadata settling with the cover. Include L3-C and tablet where applicable. |
| PHONE-ROW-FIRST-FRAME | Phone, tablet | [First-frame baseline](WORKSTREAMS.md#feature-preservation-gate); [PhoneFlowUiTest](../app/src/testPhone/java/com/impostorlabs/streamingradio/phone/PhoneFlowUiTest.kt) is not cold-frame evidence. | Record cold launch and manual/automatic scrolling. Available logos or station-specific fallbacks appear immediately. Repeat offline with cached art. |
| PHONE-IMPORT-PERSIST | Phone, tablet | [Phone baseline](#phone-and-tablet); [PhoneImportFlowTest](../app/src/testPhone/java/com/impostorlabs/streamingradio/phone/PhoneImportFlowTest.kt), [ImportedPlaylistTest](../app/src/test/java/com/impostorlabs/streamingradio/data/ImportedPlaylistTest.kt). | Capture file-picker and HTTPS imports, previews, cancellation and errors. Confirm explicit imports survive process/activity restart, edits persist and playlist selection scopes the queue. Include Settings > Playlists. |
| PHONE-ONBOARDING | Phone, tablet | [Phone baseline](#phone-and-tablet); [PhoneFlowUiTest](../app/src/testPhone/java/com/impostorlabs/streamingradio/phone/PhoneFlowUiTest.kt) establishes only its explicit assertions. | Show independent All stations/Favorites browsing, active-station centering on the first frame and the one-time loaded-station guide remaining dismissed on return. |
| PHONE-PLAYBACK | Phone, tablet | [Transport baseline](#phone-and-tablet); [PhoneFlowUiTest](../app/src/testPhone/java/com/impostorlabs/streamingradio/phone/PhoneFlowUiTest.kt) is not real-stream evidence. | Verify transport, play-mode vectors and visible captions, favorites, metadata/profile labels, buffering and notification actions on device. Record a working stream and paused state without layout jumps. |
| PHONE-CAST | Phone, tablet | [Cast baseline](#phone-and-tablet); [controller Part1](../app/src/testPhone/java/com/impostorlabs/streamingradio/phone/PhoneCastControllerTestPart1.kt), [Part2](../app/src/testPhone/java/com/impostorlabs/streamingradio/phone/PhoneCastControllerTestPart2.kt), [Part3](../app/src/testPhone/java/com/impostorlabs/streamingradio/phone/PhoneCastControllerTestPart3.kt), [volume tests](../app/src/testPhone/java/com/impostorlabs/streamingradio/phone/PhoneCastLegacyRouteVolumeTest.kt). | On a physical receiver record discovery, speaker-only MP3/AAC-HLS/FLAC playback, volume, phone handoff, notifications, Disconnect with continuing audio and recovery from an actual error. Verify no speculative format warning. |
| AAOS-NATIVE | AAOS | [AAOS baseline](#aaos), [design](DESIGN-SYSTEM.md); [verifier](../tools/verify-automotive.cjs), [resumption tests](../app/src/test/java/com/impostorlabs/streamingradio/playback/StartupResumptionServiceTest.kt), [instrumentation smoke](../app/src/androidTestAutomotive/java/com/impostorlabs/streamingradio/automotive/PrototypeSmokeInstrumentation.kt). Standalone screenshot and internal-check archives are excluded from the public source tree. | Record parked host entry, cold physical-dial resumption without opening the app, browsing, collections, transport/shuffle, empty Favorites, artwork, Settings and legal notices. Keep player-only/split mock comparison separate from host runtime evidence. |
| AAOS-TRANSFER | AAOS; paired phone where enabled | [Transfer baseline](WORKSTREAMS.md#phonetablet-workstream), [privacy](privacy.html); [client tests](../app/src/test/java/com/impostorlabs/streamingradio/transfer/PhoneTransferClientTest.kt), [store tests](../app/src/test/java/com/impostorlabs/streamingradio/transfer/PrivateTransferStoreTest.kt), [QR tests](../app/src/test/java/com/impostorlabs/streamingradio/transfer/PairingQrTest.kt). | Demonstrate QR scan, file and URL handoff, import confirmation, expiry, cancellation, errors and retained provider configuration after restart on the actual paired devices. |
| DISTRIBUTION-IDENTITY | Phone, tablet, AAOS | [Distribution baseline](#shared-and-distribution), [attribution evidence](#release-attribution-evidence), [privacy](privacy.html), [license inventory](../THIRD-PARTY-NOTICES.md). Launcher tests and builds cover only their explicit assertions. | Inspect package, version/track, waveform artwork, provenance, empty starter and privacy disclosures. Reconcile each artifact's resolved dependencies and packaged notices, preserve required credits and capture the existing legal viewer. Attach evidence for any additional permission claim. Record Play state separately. |
| SHARED-UPDATE | Phone, tablet, AAOS | [Shared release contract](WORKSTREAMS.md#shared-update-and-release-contract); [verifier](../tools/verify-automotive.cjs). | Install over the prior release on each supported variant. Confirm saved playlists, order, favorites and playback state survive; identify both artifacts and entry points. |
| SHARED-LISTENING-SORT | Phone, tablet, AAOS | [Ordering baseline](#shared-and-distribution); [PlaylistLibraryTest](../app/src/test/java/com/impostorlabs/streamingradio/data/PlaylistLibraryTest.kt), [ImportedPlaylistTest](../app/src/test/java/com/impostorlabs/streamingradio/data/ImportedPlaylistTest.kt), [PhoneFlowUiTest](../app/src/testPhone/java/com/impostorlabs/streamingradio/phone/PhoneFlowUiTest.kt), [verifier](../tools/verify-automotive.cjs). | Enable listening-time ordering on phone and AAOS, listen to two stations for different durations and check All stations/Favorites ordering. Include Cast duration on phone, saved-order ties, unchanged M3U playlist order and restoration of saved order when disabled. Record the candidate's control labels. |
