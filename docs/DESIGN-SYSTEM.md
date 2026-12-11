## Approved retail sizing - S8 revision 2 / P8 revision 3 and native management

PL09 approved 4 November: show the actual full source URL on the plain canvas.
Use a single line with a middle ellipsis only when width requires it, without
pre-truncating the stored URL. Local sources keep their name. Put station count
and equal-width neutral Open/Remove buttons underneath, with no enclosing card.

Approved 4 November 2026. Native full-area Settings and its Manage playlists
surfaces share 36sp primary labels, equal minimum 112dp rows scaled for system
font size, a 36sp/80dp heading, and a themed 28sp/72dp Done control. Equivalent
native management actions use 28sp/72dp controls where they fit; native form fields use the action scale, while P8
station-row actions retain their existing typography and geometry. The artwork switch is a 108x54dp themed
pill with a 44dp white circular thumb; it retains a minimum 72dp touch height.
Content scrolls when it exceeds the available app area. These shared sizes do not
change unrelated typography or image-picker geometry.

Playlist station rows retain 128dp height, 112dp artwork, existing text labels
and typography. Their heart/image actions use 80dp targets with 56dp glyphs,
centered vertically on the right. Caption and Remove-action widths must exclude
that action column, including on narrower windows. All Done controls retain
the current accent/onAccent colors. The media host still owns playback layout.
Mocks define app-owned geometry; exact physical vehicle scaling needs testing.

# Streaming Radio official design system

Effective2026-11-02. Applies to every app-owned screen, dialog, state, icon, mock and future feature. The latest explicitly approved mock/user instruction wins if a conflict arises. This codifies the established UI; the full-screen Settings/management flows and latest PL04/PL06 linked station actions were approved for implementation on 2 November 2026.

## Art direction

Modern dark media player: neutral charcoal, clear hierarchy, generous touch targets, rounded surfaces and restrained accents. Match the approved v11 image picker and established player rather than inventing adjacent layouts. No purple-tinted dialog backgrounds, white square panels, unnecessary branding headers or arbitrary gradients. Broadcaster artwork keeps its own colors. Native AAOS CarMedia and cluster layout are host-owned and outside this visual contract.

Use AutomotiveDesign constants for neutral colors: canvas#0d0e12; surface#20252c; control#333a43; field#15191e; text#f4f5f7; muted#bdc6d0; border#778390. Accent comes from AppearanceTheme, never a new hardcoded red/blue. Blue default; ROYGBIV previews (Red/Orange/Yellow/Green/Blue/Indigo/Violet) use representative play/pause, enabled toggle and heart; no slider samples. Blue is the default. Previews, with no color-name labels or disabled toggle. Semantic warning red is independent of the theme. Shape/wording also communicates state, not color alone.

## Preserve the approved composition

- Single bottom transport row: settings far left; previous/play-pause/next centered with approved gaps; shuffle then heart far right. Never move them onto another row incidentally.
- Expand at player top-right changes split→player-only; restore in same location returns to station list. No redundant Show playlist/Streaming Radio/Now playing header. No full-playlist mode or Android car player menu.
- Station row identity is always station name in larger type; current artist/track or useful stream description appears below. Do not replace station name with track/artist. Outline/filled hearts toggle Favorites. Explicit up/down reorder controls; disable movement at boundaries. No fake drag handles.
- Player prioritizes artwork and track/artist; station and bitrate/codec remain separate, readable metadata. Native host/cluster shows available service metadata but controls its own layout.
- Use the approved rounded-outline gear A and exact approved transport/refresh vectors. Reuse existing assets, never approximate with text glyphs/emoji. AAOS retains `ic_shuffle_on_aa.xml` / `ic_shuffle_off_aa.xml`; its shuffle selected state uses a dot, not a switch. The owner-approved Phone play-mode design uses original Impostor Labs vector drawables `ic_play_mode_ordered_phone.xml`, `ic_play_mode_most_listened_phone.xml` and `ic_play_mode_shuffle_phone.xml`, paired respectively with the visible text captions `Saved order`, `Most listened` and `Shuffle`, as implemented in `PhonePlaybackActivity.kt`. The legacy phone dot-shuffle PNGs were removed with owner approval.

## Dialog and typography contract

Approved floating image picker keeps its large square preview, inline search, compact Previous/Next, generic-image choice, balanced Cancel/Use footer and clipped decoration. No decorative element escapes the preview bounds. Keep approved dimensions rather than silently scaling controls or moving rows. Existing management dialogs adopt the neutral palette now; the approved full-screen management area sits above the persistent playback dock.

Station/candidate names stay single-line with end ellipsis. Reserve stable heights for status/detail text so different results do not move the preview/actions. Input supports long queries without resizing the dialog. IME overlays image picker with ADJUST_NOTHING and stable pre-keyboard height; verify keyboard-open screenshot, focus and dismissal. App-level action buttons remain consistent rounded controls; avoid platform default rectangular/legacy styling.

Use established sizes/hierarchy and minimum48dp interactive targets; compact19dp artwork glyph may sit within a larger touch target. Content descriptions must name icon action and selected state. Test long station names, empty lists, font scale and keyboard; do not claim accessibility acceptance from static colors alone.

## Artwork, busy and failure states

- Never search Google Images implicitly: current station discovery is DirectoryLookupClient directory logo matching. State that accurately. Do not report no results for network/download/quality errors.
- Only downloaded station originals at least512x512 on both axes qualify. Do not upscale favicons. Retain existing small originals without showing them at large size; use sharp generic initials fallback. Resolution does not establish copyright/license or subjective sharpness.
- Cache chosen artwork. Searching/previewing does not save; Cancel preserves saved state. Generic choice persists only on Use and suppresses automatic logo requests. Online-artwork off intercepts entry with approved warning popup/OK/Open Settings.
- Spinner appears only during actual image work, over artwork in refresh's corner/location. Native display-timed vector,19dp, approved partial-circle arc, translucent off-white with dark translucent keyline for white artwork; no gray backing disc. Refresh returns to the same position/path after completion. No misleading tiny fake busy flash for a skipped request.
- Never show Playing live as a status. Audio Connecting/Buffering describes playback only; image loading is independent. Save failure uses the approved red warning triangle. Disabled/off/no-result/outage/low-quality/download/save states remain distinct and preserve the existing image.
- Keep audio first: bounded image requests/decode/cache off Main/playback threads; no speculative broad image fanout or animation work when hidden.

## Change and acceptance process

For new layout/flow/art-direction changes, show identified mocks in actual AAOS dimensions and obtain explicit selection before implementation. Preserve options not mentioned by the user. Targeted approved correctness/style fixes do not authorize broader redesign. Update the implementation matrix/handoff to distinguish mock-only, source-only, built, installed and verified.

Compare the installed artifact to approved references and capture relevant states (not every unrelated screen repeatedly). Build/lint/unit tests cannot prove rendering, audible quality, driving safety or rights. Verify split/player-only, Favorites including empty, management, theme, picker ready/busy/results/empty/error/off/generic, long names and IME overlay. Record remaining gaps honestly.

Enforcement: AGENTS.md and .cursor/rules/streaming-radio-design.mdc point here; AutomotiveDesign supplies shared runtime tokens. Public source export must include this contract so future maintainers receive it. No commit/push/publication is implied by writing these rules.


PL04 station rows use112dp square transparent rounded logos within128dp rows; separate name/subtitle and one Remove… entry action. PL06 heading Remove from App? opens before mutation, two explanation cards for Hide from All stations and Remove from App, only top-right Cancel (no bottom duplicate). ROYGBIV/Blue default does not overwrite saved selections. RM01 retains exact refresh arc, withdraws arrow while rotation begins, returns arrow on real work completion; use display-timed animation, no fixed frame timer.


Button typography rule (2 November): Back/Done/Cancel and management action buttons share AutomotiveDesign.BUTTON_TEXT_SP=18sp, sans-serif-medium, consistent case/alignment. Artwork toolbar ART01–04 is pending approval, not implementation.

Artwork controls ART05–08 approved for implementation: icon-only vertical rail below expand/restore, Hide/Show then Refresh/loading; no artwork overlay or centered labelled toggle. Minimum48dp targets, accessible action names, no visible button discs; preserve artwork, metadata, dock and list controls. ART01–04 horizontal toolbar is superseded. (2 November 2026)


Player uses no Paused text; transport glyph indicates pause/play. Utility-column refresh renders28dp proportional to28dpneighbors, preservingpath/animation and56dptarget; otherloadingindicatorsretain19dp.

Empty library: show styled clickable Add a playlist instead of Choose a station; direct Add playlist form, no intervening manager. During playing with no artist/title show No track info received; clear when data arrives. No permanent station-support inference and no Paused label. Installed API33 verified, library remains0.


Missing-track notice:14sp dim footer above fixed dock,28dp reserved strip. Wait actualplayback max30s/twoICYintervals (cap5min) before factual No track info received; no stationpermanentunsupportedclaim. User keys generated only by user; do not generate/upload implicitly.

Settings sizing rule (3 November 2026): all Settings action and toggle cells are56dp high, including artwork and animation switches. Center captions and48dp switch touch targets within the cell; retain8dp row gaps. Screenshot documentation must say emulator/app-content captures, exclude generic emulator bars without depicting them as Volvo UI, and identify fictional demo content.

## Preserve approved design; consistency is mandatory

- A requested height/width/alignment fix changes only that property. Preserve font size, weight, line height, padding, colors, radii, icon geometry, labels, ordering and navigation unless explicitly requested or strictly necessary. State any necessary adjacent change before doing it. Never shrink text to make a row fit silently.
- Equivalent items on the same screen use the same label typography, row dimensions, alignment and spacing. A switch does not create a new heading level or justify larger text/cells. Differences must come from an approved hierarchy, not widget defaults.
- Use shared tokens/components rather than independent per-row literals. Prototype Settings labels are22sp; every prototype Settings row56dp and switches48dp. Native full-area Settings and its playlist overview use the approved36sp/112dp scale and28sp/72dp Done/action controls; native fields use the action scale; P8 station rows preserve their separate typography and geometry. Preserve unrelated management views.
- Review the entire affected view, including plain rows, switches, long labels, disabled states and bottom controls. Compare before/after against approved references. Build success is not proof of visual correctness. Capture and inspect the installed result before claiming completion.
- Keep approved controls, touch targets, icons, content and artwork positions stable during unrelated fixes. Match established charcoal surfaces and theme semantics on every screen. Do not add headers, hide controls, redesign navigation or introduce a new font hierarchy as a side effect.
- New flows/structural redesigns require identified mocks and approval. Narrow corrections to these existing requirements do not require the user to repeat or reapprove them.
- Published screenshots must match the current source visually, identify emulator/app-content capture and fictional demo data, exclude misleading OS chrome without pretending it is Volvo UI, and never expose personal playlists or unlicensed broadcaster artwork.
- Update handoff docs and regression coverage for any discovered inconsistency. Record source/build/install/render/CI/publication status separately. Never describe an unpushed workflow fix as a passing GitHub run.

Settings caption font is shared sans-serif regular (weight400),22sp for both action and toggle rows. Done/Back/Cancel keep their existing18sp medium action style. The settings-typography instrumentation mode checks8captions,22sp,400weight and56dp rows and captures actual app content without replacing the user library.

Done-button rule (3 November): every app-owned Done action uses the selected theme accent background and on-accent text, matching Theme. Back and Cancel remain neutral. Preserve caption typography, dimensions and control positions. Shared button defaults enforce the Done treatment.

Done accent state must refresh when returning from Theme, not only when the Settings screen is created. Verify a nondefault theme roundtrip and restore the original user selection after tests.

Read-only management dismissal contract (3 November): Settings, Manage playlists, individual playlist views, hidden/removed listings and any station-image listing close with themed Done, not a neutral Back label. Existing dismiss/parent behavior is unchanged; Android Back remains navigation. Forms retain neutral Cancel and accented explicit Save/apply actions. The Station images Settings entry is removed; use per-station image controls in playlist management. Derived playlist names expose host and path/filename, omit credentials/query/fragment, are bounded safely, and use middle ellipsis to keep host/file ends visible; custom names remain intact.


## Approved collection and artwork contract (5 November 2026)

M10-C/D and M11-01/02/03 are approved: Settings has a gap below its header, aligned captions and a neutral standard large switch; Add playlist puts URL first and optional Name second. Native Playlists exposes playable All stations, Favorites and imported collection entries, not separate ordered/shuffle sub-actions. A chosen collection determines Next/Previous and shuffle; browsing alone does not choose a queue. Keep the current member when switching collections; empty selections preserve audio. The native player description temporarily shows only Loading artwork... during real work, then active collection plus compact quality. The Volvo host owns placement, overflow and truncation; emulator rendering does not establish identical retail behavior. No additional custom driving player or full-title details screen is approved.

StreamArtwork is a custom ICY extension associated with StreamTitle. Prefer its safe downloaded image over catalog fallback, honor online-artwork settings and generation/cancellation guards, clear explicit empty artwork, and never reinterpret StreamUrl as artwork. The relay integration is a separate task; do not claim Nova end-to-end support until that relay actually emits the tag.

Stream artwork trust boundary: broadcaster-supplied URLs use a separate HTTPS exact-host allowlist, including every redirect, and default HTTPS port only. Initial verified Nova artwork hosts are nova.fr and www.nova.fr. An unrecognized image host fails closed to the existing catalog fallback. Add hosts only with provider evidence and review; do not infer permission from an arbitrary metadata URL. Catalog and explicitly imported playlist network behavior are unchanged. This constrains source trust and is not a DNS-pinning transport guarantee.


## Phone artwork loading - 10 November 2026

The user selected a gradient ring for phone loading: a white leading tip and
continuous opacity fade around a true circle, 800ms linear rotation and a
150ms crossfade with the existing idle refresh glyph. Preserve the current
32dp glyph bounds and 48dp touch target. Animate only while real work is
active and the view is visible; honor system animation preferences. Preserve
the owner-approved Phone play-mode vectors and visible `Saved order`,
`Most listened` and `Shuffle` captions described above; the legacy phone
dot-shuffle PNGs are removed. AAOS retains its existing RM01
implementation; this phone selection does not change the AAOS indicator.

## Phone Cast and Settings - 11 November 2026

The approved first-time Cast tip highlights the existing Android Cast button in
place. While casting, a compact station and receiver row above the playback
dock opens the expanded player. The dock supplies transport controls. Settings
uses the same Cast row with Play/Pause at the bottom. The expanded player shows
the receiver with the station details.

Phone Settings uses English labels for Artwork, Theme, Most listened mode, Playback
buffer, Playlists, Quick guide, Privacy policy, Open-source licenses, Share
diagnostic logs, and Support Streaming Radio, with a themed Done action. Keep
third-party license notices in Open-source licenses.
Preserve the original Impostor Labs Phone play-mode vectors and their visible
`Saved order`, `Most listened` and `Shuffle` captions when changing the dock.

## UI/UX accessibility, contrast, focus & parity update - 11 December 2026

Owner-approved before/after mocks applied across Phone and AAOS:
- All accent-filled foregrounds (active browse tabs, Play/Pause glyph, Cast checkmarks) use `AppearanceTheme.onAccent` (`#07151d`) for WCAG AAA/AA contrast across all 7 themes.
- Interactive surfaces, buttons, rows, switches, and inputs provide `RippleDrawable` tap feedback and visible keyboard/rotary focus rings (`2dp` Phone, `3dp` AAOS `#f4f5f7`), preserving `GradientDrawable` at `RippleDrawable.getDrawable(0)` on AAOS.
- All Android touch targets meet `>= 48dp` with `>= 8dp` spacing; `PhoneDirectoryActivity` and `RadioManagement` inputs respect `WindowInsetsCompat.Type.ime()` and dismiss the IME on screen close.
- Settings parity: Phone Settings exposes `Theme`, inline current-value summaries, trailing chevrons, and full-row switch toggling; AAOS Settings exposes `Playback buffer` at matching S8/compact scales; AAOS Browse Directory exposes all `DirectoryFilter` values, clearable search, and audio preview.
- Neutral charcoal alert dialogs (`ThemeOverlay_StreamingRadioPhone_BufferDialog`, `automotive/themes.xml` `#20252C` / `#159FE0`) and semantic danger-red (`#d93848` / `#ff8b8b`) destructive CTAs (`Remove playlist`, PL06 `Remove from App`) separate irreversible removal from reversible `Hide from All stations` (neutral). PL06 retains elevated `#20252C` cards and header-only `Cancel`.

## Visual asset provenance

This inventory follows [THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md#visual-assets-and-adaptations)
and the bundled [open-source notices](../app/src/main/assets/legal/open-source-notices.txt).
It covers all 53 resources in the four directories below, including XML shapes
and animation wrappers, plus the phone gradient loading implementation. Resource
names identify source assets; they do not imply use in every flavor.

Directory keys in the table are relative to the repository root:

- **Shared:** `app/src/main/res/drawable/`
- **Automotive:** `app/src/automotive/res/drawable/`
- **Phone:** `app/src/phone/res/drawable/`
- **Phone raster:** `app/src/phone/res/drawable-nodpi/`

Original Impostor Labs assets carry the application attribution,
Copyright (C) 2026 Elliott Friedman / Impostor Labs, under
[Apache License 2.0](../LICENSE). Lucide attribution is Copyright (c) 2026
Lucide Icons and Contributors; Feather-derived portions carry Copyright (c)
2013-present Cole Bemis. Preserve both licenses and notices in the bundled
[Lucide ISC / Feather MIT text](../app/src/main/assets/legal/lucide-isc.txt).

| Category and exact resources | Creator / source | License | Modification record |
|---|---|---|---|
| Shared identity: `ic_launcher_background.xml`, `ic_launcher_foreground.xml`, `ic_radio.xml`, `station_artwork_fallback.xml` | Impostor Labs; original application artwork in Shared. | Apache-2.0 | Project-authored launcher background shape, foreground and radio vectors, and station fallback composition. The related adaptive launcher wrapper is `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml`. |
| Shared transport: `ic_transport_play.xml`, `ic_transport_pause.xml`, `ic_transport_previous.xml`, `ic_transport_next.xml` | Impostor Labs; original geometric transport controls in Shared. | Apache-2.0 | Project-authored Android vectors with 48dp intrinsic dimensions and 24-by-24 viewports. |
| Shared shuffle and play modes: `ic_control_shuffle.xml`, `ic_shuffle_off_aa.xml`, `ic_shuffle_on_aa.xml`, `ic_play_mode_ordered_aa.xml`, `ic_play_mode_shuffle_aa.xml`, `ic_play_mode_most_listened_aa.xml` | Impostor Labs; project shuffle and play-mode compositions in Shared. | Apache-2.0 | Project vector compositions, including state colors and selected shuffle dot. Preserve existing geometry and resource names. |
| Phone play modes: `ic_play_mode_ordered_phone.xml`, `ic_play_mode_shuffle_phone.xml`, `ic_play_mode_most_listened_phone.xml` | Impostor Labs; project play-mode compositions in Phone. | Apache-2.0 | Phone vector compositions with 24dp intrinsic dimensions and 24-by-24 viewports; `session_icons.xml` maps `ic_session_shuffle_on` and `ic_session_shuffle_off` to these original vector drawables. |
| Phone redrawn volume: `phone_ic_volume.xml` | Impostor Labs; freshly authored geometry in Phone, with Copyright 2026 Impostor Labs in the resource. | Apache-2.0 | Replaces the former Material volume-up paths with an outlined speaker and two distinct concentric circular sound-wave arcs centered at (12, 12), radii 4 and 8. No former Material paths incorporated; resource name, 24dp size and 24-by-24 viewport retained. |
| Phone redrawn close: `phone_ic_close.xml` | Impostor Labs; freshly authored geometry in Phone, with Copyright 2026 Impostor Labs in the resource. | Apache-2.0 | Replaces the former filled Material close paths with two round-capped diagonal strokes forming an X. No former Material paths incorporated; resource name, 24dp size and 24-by-24 viewport retained. |
| Shared outline controls: `ic_check.xml`, `ic_expand_more.xml`, `ic_control_chevron.xml`, `ic_control_grid.xml`, `ic_control_list.xml`, `ic_control_menu.xml` | Lucide Icons and Contributors; Cole Bemis for Feather-derived portions. Source: Lucide/Feather icon family recorded in the notices. | Lucide ISC; Feather MIT for derived portions. | Adapted to Android paths, dimensions, strokes, colors and compositions. No upstream release number is recorded. |
| Refresh/loading: Shared `ic_artwork_refresh.xml`, `ic_artwork_loading.xml`, `avd_artwork_loading.xml`; Automotive `ic_artwork_refresh.xml`; Phone `phone_ic_artwork_refresh.xml` | Lucide Icons and Contributors; Cole Bemis for Feather-derived portions. Source: adapted Lucide/Feather refresh geometry recorded in the notices. | Upstream geometry: ISC / applicable Feather MIT. Project XML wrappers and animation resources: Apache-2.0. | Android path, sizing, stroke, color and composition adaptations. Shared loading uses an animated-vector wrapper and `app/src/main/res/animator/artwork_loading_rotation.xml`; native loading implementations animate the adapted refresh geometry. These resources are separate from the OpenAI phone gradient indicator. |
| Automotive outline controls: `ic_move_up.xml`, `ic_move_down.xml`, `ic_settings_gear.xml`, `ic_station_image.xml`, `ic_track_art_hide.xml`, `ic_view_expand.xml`, `ic_view_restore.xml` | Lucide Icons and Contributors; Cole Bemis for Feather-derived portions. Source: Lucide/Feather icon family; artwork-hide explicitly identifies Lucide `image-off`. | Lucide ISC; Feather MIT for derived portions. | Android path conversion, sizing, stroke, color and composition adaptations for automotive controls. No upstream release number is recorded. |
| Phone outline controls: `phone_cast.xml`, `phone_ic_delete.xml`, `phone_ic_settings_gear.xml`, `phone_ic_track_art_hide.xml`, `phone_ic_view_expand.xml`, `phone_ic_view_restore.xml` | Lucide Icons and Contributors; Cole Bemis for Feather-derived portions. Source: Lucide/Feather icon family; artwork-hide explicitly identifies Lucide `eye-off`. | Lucide ISC; Feather MIT for derived portions. | Android path conversion, sizing, stroke, color and composition adaptations for phone controls. `phone_cast.xml` is this adapted resource; SDK-supplied Cast resources retain their separate terms. No upstream release number is recorded. |
| Shared favorite hearts: `ic_star_filled.xml`, `ic_star_filled_aa.xml`, `ic_star_outline.xml`, `ic_star_outline_aa.xml` | Google, Inc.; Google Material Icons favorite-heart geometry retained in Shared. | Apache-2.0; bundled [license text](../app/src/main/assets/legal/apache-2.0.txt). | Material heart paths retained in Android vectors with application fill/tint and state variants. Historical `ic_star_*` names remain for caller compatibility. These are not original Impostor Labs geometry. |
| Phone device icons: `phone_ic_phone_device.xml`, `phone_ic_speaker.xml`, `phone_ic_speaker_group.xml`, `phone_ic_tv_display.xml` | Google, Inc.; Google Material Icons device geometry retained in Phone. | Apache-2.0; bundled [license text](../app/src/main/assets/legal/apache-2.0.txt). | Material device paths retained in Android vector resources. Attribution remains separate from the Material Components runtime dependency and from the redrawn volume/close icons. |
| Phone gradient loading: `app/src/phone/java/com/impostorlabs/streamingradio/phone/PhoneGradientLoadingView.kt` | OpenAI, Copyright 2025 OpenAI; OpenAI Apps SDK UI `LoadingIndicator`, adapted for this application. | MIT; bundled [OpenAI notice](../app/src/main/assets/legal/openai-loading-indicator-MIT.txt). | Native Android Canvas/SweepGradient and ValueAnimator adaptation: white leading tip, continuous opacity trail, 800ms linear rotation, 150ms idle-refresh crossfade, visibility/lifecycle guards and system animation preference handling. Applies only to phone gradient loading. |

Recorded upstream references are the
[Lucide license](https://raw.githubusercontent.com/lucide-icons/lucide/main/LICENSE),
the phone resource's [Lucide eye-off source](https://github.com/lucide-icons/lucide/blob/main/icons/eye-off.svg),
the [OpenAI LoadingIndicator stylesheet](https://github.com/openai/apps-sdk-ui/blob/main/src/components/Indicator/LoadingIndicator.module.css),
and the [OpenAI Apps SDK UI license](https://raw.githubusercontent.com/openai/apps-sdk-ui/main/LICENSE).
These references do not establish an immutable upstream revision. The Material
entries identify the source family recorded in both notice inventories; no
unrecorded download URL or version is assigned.

Application XML wrappers, animation resources and project changes retain the
application license; incorporated upstream geometry retains its upstream
attribution. Keep this table, both notice inventories and bundled license texts
consistent when an asset changes. Preserve applicable copyright, permission
and warranty-disclaimer text.

Downloaded or user-supplied station logos and album artwork retain their owners'
rights. Generated initials, QR codes and application-drawn UI do not grant
redistribution rights to underlying media or station identities. Framework and
dependency-supplied resources retain their supplying components' licenses and
terms, including the separate Google Cast SDK terms.

Legal notices remain in the existing Settings > Open-source licenses viewer on
phone and automotive. No About screen or additional About UI is introduced.
