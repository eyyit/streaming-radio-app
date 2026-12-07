# Third-party software and notices

Streaming Radio - Impostor Labs  
Copyright (C) 2026 Elliott Friedman / Impostor Labs

Streaming Radio is an independent Impostor Labs application distributed under
[Apache License 2.0](LICENSE). Dependencies and adapted assets retain their own
licenses and attribution. The application license does not grant rights to
station streams, recordings, broadcaster names, station logos, or album artwork.

## Inventory evidence and scope

Direct dependency versions below are requested versions from
[app/build.gradle.kts](app/build.gradle.kts). Android and Kotlin plugin versions
come from [settings.gradle.kts](settings.gradle.kts). The Gradle distribution
version comes from
[gradle/wrapper/gradle-wrapper.properties](gradle/wrapper/gradle-wrapper.properties).

The bundled
[runtime dependency notices](app/src/main/assets/legal/runtime-dependency-notices.txt)
record all resolved runtime components for both release flavors verified on
1 December 2026: 100 components for `phoneReleaseRuntimeClasspath` and 81
components for `automotiveReleaseRuntimeClasspath` (0 OSV advisory matches on
both inventories). That record includes the 80 baseline Apache-2.0 components,
`com.google.zxing:core:3.5.4` (shared), and the 19 phone-only Cast,
MediaRouter, Datatransport, Firebase Encoders, and Google Play Services
components with their resolved POM licenses and embedded AAR third-party
attributions. Advisory counts describe the verified inventories on that date.

The runtime notice file reconciles embedded notices across all six Google Play
Services / Cast AARs listed below. It preserves the complete verbatim Animal
Sniffer MIT, Checker Framework Annotations MIT, and JSR 305 BSD-3-Clause notices
from `play-services-base-18.7.2.aar`, and adds the supplied complete Protocol
Buffers, Protocol Buffers for Go v2, Protocol Buffers for Java, Chromium `cast`,
and lowercase `kotlin` notice texts from `play-services-cast-framework-22.3.1.aar`.
It also lists the combined Apache-2.0 embedded entries across all six AARs.
Embedded notices are mapped to their named components; they are not additional
resolved Maven components.

### Dual release inventory tasks

Release attribution uses separate Gradle tasks for both release configurations:

| Release flavor | Inventory task | Runtime configuration | Output report | Resolved count |
|---|---|---|---|---|
| Automotive | `:app:writeAutomotiveReleaseInventory` | `automotiveReleaseRuntimeClasspath` | `app/build/reports/release/runtime-components.json` | 81 |
| Phone | `:app:writePhoneReleaseInventory` | `phoneReleaseRuntimeClasspath` | `app/build/reports/release/phone-runtime-components.json` | 100 |

Both tasks are defined in [app/build.gradle.kts](app/build.gradle.kts) and keep
their outputs separate so neither flavor overwrites the other's evidence.
Reconcile resolved components, POM licenses, embedded AAR notices, and packaged
legal assets against each release candidate APK/AAB digest.

## Direct runtime dependencies

The following dependencies are requested by both flavors. Each is documented
under Apache License 2.0; resolution may select different versions.

| Maven coordinate | Requested version | Purpose |
|---|---|---|
| `androidx.media3:media3-exoplayer` | 1.11.0 | Stream playback |
| `androidx.media3:media3-exoplayer-hls` | 1.11.0 | HLS playback |
| `androidx.media3:media3-session` | 1.11.0 | Media sessions and media-library service |
| `androidx.media3:media3-datasource` | 1.11.0 | Playback data sources |
| `androidx.media:media` | 1.7.0 | Android media compatibility |
| `androidx.core:core-ktx` | 1.17.0 | Android Kotlin extensions |
| `androidx.appcompat:appcompat` | 1.7.1 | Compatible UI components |
| `androidx.recyclerview:recyclerview` | 1.4.0 | Station and playlist lists |
| `androidx.constraintlayout:constraintlayout` | 2.2.1 | Constraint layouts |
| `com.google.android.material:material` | 1.13.0 | Material UI components |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | 1.10.2 | Coroutine runtime and Android dispatch |
| `com.google.guava:guava` | 33.7.2-android | Collections and future interoperability |
| `com.google.zxing:core` | 3.5.4 | Local pairing QR-code encoding |

License references retained from the dependency documentation:
[Media3](https://raw.githubusercontent.com/androidx/media/1.11.0/LICENSE),
[AndroidX](https://raw.githubusercontent.com/androidx/androidx/androidx-main/LICENSE.txt),
[Material Components](https://raw.githubusercontent.com/material-components/material-components-android/1.13.0/LICENSE),
[Coroutines](https://raw.githubusercontent.com/Kotlin/kotlinx.coroutines/1.10.2/LICENSE.txt),
[Guava](https://raw.githubusercontent.com/google/guava/v33.7.2/LICENSE), and
[ZXing](https://raw.githubusercontent.com/zxing/zxing/zxing-3.5.4/LICENSE).

The ZXing declaration selects `core`, not the separate Java SE image integration
module. Generated pairing QR images are application output, not bundled
third-party icon artwork.

Kotlin's standard library also supports the application at runtime. The
verified dual-release record identifies `org.jetbrains.kotlin:kotlin-stdlib:2.2.21`,
matching the configured Kotlin plugin version. Its primary license is
[Apache-2.0](https://raw.githubusercontent.com/JetBrains/kotlin/v2.2.21/license/LICENSE.txt).

## Phone-specific Google Cast integration

The phone configuration additionally requests
`com.google.android.gms:play-services-cast-framework:22.3.1` for receiver
discovery, sender sessions, playback handoff, and receiver controls. The
automotive configuration does not declare this dependency.

Google's SDK terms apply separately from the application license:

- [Android SDK License Agreement](https://developer.android.com/studio/terms.html).
- [Google Cast SDK Additional Developer Terms](https://developers.google.com/cast/docs/terms), including the Google API terms incorporated there.

The verified phone inventory includes the resolved Cast and Google Play
Services components listed below, together with their transitive dependencies.
Their POM license mappings and embedded third-party notices are retained in
the bundled runtime notice file. Do not assign a blanket Apache-2.0 license
to Google Play Services. Resources supplied by the Cast SDK remain subject
to their upstream notices and terms.

## Phone-specific Google Play Billing integration

The phone configuration additionally requests
`com.android.billingclient:billing-ktx:9.1.0` for the optional Settings Tip Jar
(consumable one-time tips and multi-quantity custom tip). The automotive
configuration does not declare this dependency.

Google's SDK terms apply separately from the application license:

- [Android SDK License Agreement](https://developer.android.com/studio/terms.html).
- [Google Play Billing Library terms](https://developer.android.com/google/play/billing).

## Components in the verified dual-release resolution record

The first four tables organize the 80 baseline shared components in the
bundled record. Each is recorded there under Apache License 2.0. The subsequent
tables add ZXing Core to reach 81 shared components, then the 19 phone-only
components to reach 100 phone components. These are the resolved versions
verified on 1 December 2026. Multiple modules in a cell share the displayed
group and version.

A resolution graph can include metadata-only components and empty compatibility
artifacts. Inclusion does not establish that a component contributes executable
code to an APK.

### Playback and concurrency

| Maven group | Modules | Recorded version |
|---|---|---|
| `androidx.media3` | `media3-common`, `media3-container`, `media3-database`, `media3-datasource`, `media3-decoder`, `media3-exoplayer-hls`, `media3-exoplayer`, `media3-extractor`, `media3-session` | 1.11.0 |
| `androidx.media` | `media` | 1.7.0 |
| `androidx.concurrent` | `concurrent-futures` | 1.2.0 |
| `com.google.guava` | `guava` | 33.7.2-android |
| `com.google.guava` | `failureaccess` | 1.0.3 |
| `com.google.guava` | `listenablefuture` | 9999.0-empty-to-avoid-conflict-with-guava |
| `org.jetbrains.kotlinx` | `kotlinx-coroutines-android`, `kotlinx-coroutines-core`, `kotlinx-coroutines-core-jvm`, `kotlinx-coroutines-bom` | 1.10.2 |

### UI, resources, and graphics

| Maven group | Modules | Recorded version |
|---|---|---|
| `androidx.appcompat` | `appcompat`, `appcompat-resources` | 1.7.1 |
| `androidx.cardview` | `cardview` | 1.0.0 |
| `androidx.constraintlayout` | `constraintlayout` | 2.2.1 |
| `androidx.constraintlayout` | `constraintlayout-core` | 1.1.1 |
| `androidx.coordinatorlayout` | `coordinatorlayout` | 1.1.0 |
| `androidx.core` | `core`, `core-ktx` | 1.17.0 |
| `androidx.core` | `core-viewtree` | 1.0.0 |
| `androidx.cursoradapter` | `cursoradapter` | 1.0.0 |
| `androidx.customview` | `customview` | 1.1.0 |
| `androidx.customview` | `customview-poolingcontainer` | 1.0.0 |
| `androidx.databinding` | `viewbinding` | 8.13.2 |
| `androidx.drawerlayout` | `drawerlayout` | 1.1.1 |
| `androidx.dynamicanimation` | `dynamicanimation` | 1.1.0 |
| `androidx.emoji2` | `emoji2`, `emoji2-views-helper` | 1.3.0 |
| `androidx.exifinterface` | `exifinterface` | 1.3.6 |
| `androidx.graphics` | `graphics-shapes`, `graphics-shapes-android` | 1.0.1 |
| `androidx.interpolator` | `interpolator` | 1.0.0 |
| `androidx.recyclerview` | `recyclerview` | 1.4.0 |
| `androidx.transition` | `transition` | 1.5.0 |
| `androidx.vectordrawable` | `vectordrawable`, `vectordrawable-animated` | 1.1.0 |
| `androidx.viewpager` | `viewpager` | 1.0.0 |
| `androidx.viewpager2` | `viewpager2` | 1.1.0-beta02 |
| `com.google.android.material` | `material` | 1.13.0 |

### Application lifecycle and infrastructure

| Maven group | Modules | Recorded version |
|---|---|---|
| `androidx.activity` | `activity` | 1.8.0 |
| `androidx.arch.core` | `core-common`, `core-runtime` | 2.2.0 |
| `androidx.collection` | `collection`, `collection-jvm` | 1.4.2 |
| `androidx.fragment` | `fragment` | 1.5.4 |
| `androidx.lifecycle` | `lifecycle-common`, `lifecycle-common-jvm`, `lifecycle-livedata`, `lifecycle-livedata-core`, `lifecycle-livedata-core-ktx`, `lifecycle-process`, `lifecycle-runtime`, `lifecycle-runtime-android`, `lifecycle-service`, `lifecycle-viewmodel`, `lifecycle-viewmodel-android`, `lifecycle-viewmodel-savedstate` | 2.8.0 |
| `androidx.loader` | `loader` | 1.0.0 |
| `androidx.profileinstaller` | `profileinstaller` | 1.4.0 |
| `androidx.savedstate` | `savedstate` | 1.2.1 |
| `androidx.startup` | `startup-runtime` | 1.1.1 |
| `androidx.tracing` | `tracing` | 1.2.0 |
| `androidx.versionedparcelable` | `versionedparcelable` | 1.1.1 |

### Language support and annotations

| Maven group | Modules | Recorded version |
|---|---|---|
| `androidx.annotation` | `annotation`, `annotation-jvm` | 1.8.1 |
| `androidx.annotation` | `annotation-experimental` | 1.4.1 |
| `androidx.resourceinspection` | `resourceinspection-annotation` | 1.0.1 |
| `com.google.errorprone` | `error_prone_annotations` | 2.50.0 |
| `com.google.j2objc` | `j2objc-annotations` | 3.1 |
| `org.jetbrains` | `annotations` | 23.0.0 |
| `org.jetbrains.kotlin` | `kotlin-stdlib` | 2.2.21 |
| `org.jetbrains.kotlin` | `kotlin-bom` | 1.8.22 |
| `org.jspecify` | `jspecify` | 1.0.1 |

### Additional shared component

| Maven coordinate | Recorded version | Recorded license |
|---|---|---|
| `com.google.zxing:core` | 3.5.4 | Apache-2.0, inherited from `com.google.zxing:zxing-parent:3.5.4` |

Together with the 80 baseline components, this completes the 81-component
Automotive inventory. All 81 components also appear in the Phone inventory.

### Phone-only Apache-2.0 components

| Maven coordinate | Recorded version |
|---|---|
| `androidx.documentfile:documentfile` | 1.0.0 |
| `androidx.legacy:legacy-support-core-utils` | 1.0.0 |
| `androidx.localbroadcastmanager:localbroadcastmanager` | 1.0.0 |
| `androidx.mediarouter:mediarouter` | 1.8.0-beta01 |
| `androidx.palette:palette` | 1.0.0 |
| `androidx.print:print` | 1.0.0 |
| `com.google.android.datatransport:transport-api` | 3.0.0 |
| `com.google.android.datatransport:transport-backend-cct` | 3.1.3 |
| `com.google.android.datatransport:transport-runtime` | 3.1.3 |
| `com.google.firebase:firebase-encoders-json` | 18.0.0 |
| `com.google.firebase:firebase-encoders-proto` | 16.0.0 |
| `com.google.firebase:firebase-encoders` | 17.0.0 |
| `javax.inject:javax.inject` | 1 |

These 13 components are recorded under Apache License 2.0. MediaRouter includes
`META-INF/androidx/mediarouter/mediarouter/LICENSE.txt`; Datatransport Runtime's
embedded `third_party_licenses.txt` identifies Dagger under Apache-2.0.

### Phone-only Google Play Services and Cast components

| Maven coordinate | Recorded version | Recorded POM license |
|---|---|---|
| `com.google.android.gms:play-services-base` | 18.7.2 | Android Software Development Kit License |
| `com.google.android.gms:play-services-basement` | 18.9.0 | Android Software Development Kit License |
| `com.google.android.gms:play-services-cast-framework` | 22.3.1 | Android Software Development Kit License |
| `com.google.android.gms:play-services-cast` | 22.3.1 | Android Software Development Kit License |
| `com.google.android.gms:play-services-flags` | 18.1.0 | Android Software Development Kit License |
| `com.google.android.gms:play-services-tasks` | 18.3.2 | Android Software Development Kit License |

Google Cast SDK Additional Developer Terms apply to the Cast integration.
These six components complete the 19 phone-only additions and the
100-component Phone inventory.

### Complete six-AAR embedded notice reconciliation

The embedded notice reconciliation covers all six archives:

- `play-services-base-18.7.2.aar`.
- `play-services-basement-18.9.0.aar`.
- `play-services-cast-22.3.1.aar`.
- `play-services-cast-framework-22.3.1.aar`.
- `play-services-flags-18.1.0.aar`.
- `play-services-tasks-18.3.2.aar`.

The combined Apache-2.0 embedded entries across these archives are AndroidX
lifecycle libraries (The Android Open Source Project), Dagger, Error Prone,
Firebase, Google Auto, Guava JDK5, Guava JDK7, HighwayHash, J2ObjC, JSR 250,
JSR 330, JSpecify, Jakarta Inject, JsInterop Annotations, Kotlin, Kotlin
coroutines, `kotlinx_atomicfu`, `kotlinx_serialization`, `java_annotations`,
SafeParcelable library, `apksig`, `gsfclient`, and `mobiledatadownload`.
Each is explicitly listed in the runtime notice file under Apache-2.0,
whose complete text is bundled in
[apache-2.0.txt](app/src/main/assets/legal/apache-2.0.txt).
This is a combined inventory; it does not assert that every embedded entry
appears in every AAR.

The complete verbatim notices for the following embedded components are
reproduced in
[runtime-dependency-notices.txt](app/src/main/assets/legal/runtime-dependency-notices.txt):

| Embedded entry | License and retained attribution |
|---|---|
| Animal Sniffer | MIT; Copyright (c) 2008 Kohsuke Kawaguchi and codehaus.org. |
| Checker Framework Annotations | MIT, including the supplied annotation-scope explanation and complete permission and disclaimer text. |
| JSR 305 | BSD-3-Clause; Copyright (c) 2007-2009, JSR305 expert group; all rights reserved. |
| Protocol Buffers | BSD-3-Clause; Copyright 2008, Google Inc.; all rights reserved. The complete text also preserves the generated-code explanation and the `rust/utf8.rs` MIT exception. |
| Protocol Buffers for Go v2 | BSD-3-Clause; Copyright (c) 2018 The Go Authors. All rights reserved. |
| Protocol Buffers for Java | BSD-3-Clause; Copyright 2008 Google Inc. All rights reserved; includes the generated-code and support-library explanation. |
| `cast` | Chromium Authors BSD-3-Clause; Copyright 2018 The Chromium Authors; preserves the supplied comment-prefixed text and Google LLC non-endorsement condition. |
| `kotlin` | The supplied embedded BSD-3-Clause text, including Copyright 2008 Google Inc. and the generated-code explanation; reproduced separately under its exact lowercase entry name. |

The existing Animal Sniffer, Checker Framework Annotations, and JSR 305
texts from `play-services-base-18.7.2.aar` are preserved; the supplied Cast
Framework extracts contain the same notices. The five additional texts
are reproduced from the supplied `play-services-cast-framework-22.3.1.aar`
notice slices used in the Cast / Cast Framework reconciliation.

The lowercase embedded `kotlin` notice contains the same supplied text as
Protocol Buffers for Java. Preserving it does not replace the separate
Apache-2.0 Kotlin attribution or change the resolved Kotlin standard library's
license mapping.

Preserve all these complete texts, including copyright notices, permission
or redistribution conditions, exceptions, and disclaimers. Embedded entries
do not add resolved Maven components, and their licenses do not relicense
Google Play Services as a whole.

## Visual assets and adaptations

Asset names below are source resource names, not claims that every resource is
used in every flavor. XML wrappers, animation resources, and project changes
retain the application license; incorporated upstream geometry retains its
upstream attribution.

### Original Impostor Labs assets

Original application artwork and geometry are covered by Apache License 2.0
and the Impostor Labs application attribution.

- `app/src/phone/res/drawable/phone_ic_volume.xml`: freshly authored outlined
  speaker with two distinct concentric circular sound-wave arcs.
- `app/src/phone/res/drawable/phone_ic_close.xml`: freshly authored X consisting
  of two round-capped diagonal strokes.
- Shared launcher and identity artwork in `app/src/main/res/drawable/`:
  `ic_launcher_background.xml`, `ic_launcher_foreground.xml`, `ic_radio.xml`,
  and `station_artwork_fallback.xml`; the adaptive launcher composition is
  `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml`.
- Shared geometric transport controls:
  `ic_transport_play.xml`, `ic_transport_pause.xml`,
  `ic_transport_previous.xml`, and `ic_transport_next.xml`.
- Project play-mode and shuffle compositions:
  `ic_control_shuffle.xml`, `ic_shuffle_off_aa.xml`, `ic_shuffle_on_aa.xml`,
  `ic_play_mode_ordered_aa.xml`, `ic_play_mode_shuffle_aa.xml`, and
  `ic_play_mode_most_listened_aa.xml` in the shared drawable directory;
  `ic_play_mode_ordered_phone.xml`, `ic_play_mode_shuffle_phone.xml`, and
  `ic_play_mode_most_listened_phone.xml` in the phone drawable directory.

The replacement volume and close paths do not incorporate the former Material
volume-up or filled close paths. Their resource names, 24dp intrinsic dimensions,
and 24-by-24 viewports remain unchanged. All phone play-mode controls and
`session_icons.xml` shuffle icon aliases use the original Impostor Labs vector
drawables listed above; no third-party or unattributed shuffle rasters are shipped.

### Lucide ISC and Feather MIT icon adaptations

Lucide Icons: Copyright (c) 2026 Lucide Icons and Contributors.  
Feather-derived portions: Copyright (c) 2013-present Cole Bemis.

The application includes adapted outline controls in the Lucide/Feather icon
family, with Android path conversion, sizing, stroke, color, and composition
changes:

- Shared controls in `app/src/main/res/drawable/`: `ic_check.xml`,
  `ic_expand_more.xml`, `ic_control_chevron.xml`, `ic_control_grid.xml`,
  `ic_control_list.xml`, and `ic_control_menu.xml`.
- Refresh/loading resources: shared `ic_artwork_refresh.xml`,
  `ic_artwork_loading.xml`, and `avd_artwork_loading.xml`, together with
  `app/src/main/res/animator/artwork_loading_rotation.xml`;
  automotive `ic_artwork_refresh.xml`; phone `phone_ic_artwork_refresh.xml`.
  Native loading implementations animate the adapted refresh geometry.
- Automotive controls in `app/src/automotive/res/drawable/`:
  `ic_move_up.xml`, `ic_move_down.xml`, `ic_settings_gear.xml`,
  `ic_station_image.xml`, `ic_track_art_hide.xml`, `ic_view_expand.xml`,
  and `ic_view_restore.xml`.
- Phone controls in `app/src/phone/res/drawable/`: `phone_cast.xml`,
  `phone_ic_delete.xml`, `phone_ic_settings_gear.xml`,
  `phone_ic_track_art_hide.xml`, `phone_ic_view_expand.xml`, and
  `phone_ic_view_restore.xml`.

The phone artwork-hide resource explicitly identifies Lucide `eye-off`; the
automotive artwork-hide resource explicitly identifies Lucide `image-off`.
The bundled license also identifies which upstream Lucide icons retain
Feather attribution. No upstream release number is recorded for these
adaptations, so none is assigned here.

The complete
[Lucide ISC and Feather MIT notices](app/src/main/assets/legal/lucide-isc.txt)
include both copyright notices, permission notices, and warranty disclaimers.
Preserve them together. The recorded upstream reference is the
[Lucide license](https://raw.githubusercontent.com/lucide-icons/lucide/main/LICENSE).

### Remaining Google Material icon geometry

Replacing the volume and close resources does not change other legacy icon
geometry. The inspected resources below retain Google Material icon geometry
and are attributed separately to Google, Inc., under Apache License 2.0:

- Shared `ic_star_filled.xml`, `ic_star_filled_aa.xml`,
  `ic_star_outline.xml`, and `ic_star_outline_aa.xml`: favorite-heart geometry.
  The historical resource names remain for caller compatibility.
- Phone `phone_ic_phone_device.xml`, `phone_ic_speaker.xml`,
  `phone_ic_speaker_group.xml`, and `phone_ic_tv_display.xml`: device geometry.

These resources must not be described as original Impostor Labs geometry while
those paths remain. This attribution is separate from the Material Components
runtime dependency. See the bundled
[Apache License 2.0](app/src/main/assets/legal/apache-2.0.txt).

### OpenAI LoadingIndicator adaptation

`app/src/phone/java/com/impostorlabs/streamingradio/phone/PhoneGradientLoadingView.kt`
is a native Android adaptation of the OpenAI Apps SDK UI LoadingIndicator.

Copyright 2025 OpenAI. Licensed under MIT.

The adaptation concerns the phone gradient loading indicator. It does not
reclassify the separate shared and automotive refresh/loading resources as
OpenAI assets.

The complete
[OpenAI MIT notice](app/src/main/assets/legal/openai-loading-indicator-MIT.txt)
contains the copyright, permission notice, and warranty disclaimer.

Recorded references:
[LoadingIndicator stylesheet](https://github.com/openai/apps-sdk-ui/blob/main/src/components/Indicator/LoadingIndicator.module.css)
and [Apps SDK UI license](https://raw.githubusercontent.com/openai/apps-sdk-ui/main/LICENSE).

### Runtime artwork and platform resources

Station logos, album artwork, and other downloaded or user-supplied media retain
their owners' rights. Generated initials, QR codes, and application-drawn UI
are not a redistribution license for the underlying station or media identity.
Android framework, AndroidX, Material Components, and Cast-supplied UI resources
retain the licenses and terms of their supplying components.

## Build and test dependencies

| Component | Declared version | Scope and attribution |
|---|---|---|
| Android Gradle Plugin, `com.android.application` | 8.13.2 | Build tooling; Apache-2.0 |
| Kotlin Gradle Plugin, `org.jetbrains.kotlin.android` | 2.2.21 | Build tooling; Apache-2.0 |
| Gradle distribution selected by the wrapper | 8.14.3 | Build tooling; Gradle, Inc.; Apache-2.0, with bundled third-party notices |
| `junit:junit` | 4.13.2 | Unit-test dependency |
| `org.robolectric:robolectric` | 4.17 | Android unit-test dependency |
| `org.mockito:mockito-core` | 5.24.0 | Test mocking dependency |
| `org.json:json` | 20240303 | Test JSON dependency |

### Standard upstream Gradle build wrapper

The source distribution includes the standard upstream Gradle build wrapper
from Gradle Inc., licensed under Apache License 2.0 (Apache-2.0):

- [`gradle/wrapper/gradle-wrapper.jar`](gradle/wrapper/gradle-wrapper.jar):
  the standard Gradle Wrapper bootstrap JAR.
- [`gradle/wrapper/gradle-wrapper.properties`](gradle/wrapper/gradle-wrapper.properties):
  the standard Gradle 8.14.3 wrapper distribution selector.
- [`gradlew`](gradlew): the POSIX Gradle Wrapper startup script (includes local Impostor Labs modification).
- [`gradlew.bat`](gradlew.bat): the standard Windows Gradle Wrapper startup script.

The wrapper selects the Gradle 8.14.3 distribution configured in
[`gradle/wrapper/gradle-wrapper.properties`](gradle/wrapper/gradle-wrapper.properties).
The three unmodified standard Gradle Wrapper files (`gradle-wrapper.jar`,
`gradle-wrapper.properties`, and `gradlew.bat`) are the sole standard build-tool
wrapper files shared with upstream Gradle distributions. Preserve the scripts' existing original-author copyright headers and the
wrapper/distribution's applicable license and notice files. The POSIX script
also identifies its local Impostor Labs modification. This standard build
wrapper is build tooling, separate from the Android runtime inventories.

Build and test tools are not application runtime declarations. Their transitive
dependencies are not inventoried by either Android release-runtime task.
The Kotlin standard library and generated view-binding runtime are exceptions
to the general build-only distinction: their recorded runtime components are
listed above.

## External services and Cast CAF CDN

Optional network integrations include radio-browser.info (CC0 public directory) for
on-demand station browsing and station-logo discovery, and MusicBrainz/Cover Art Archive
for recording information and cover art. When configured, playlist transfer uses Firebase Authentication, Hosting,
and Realtime Database through HTTPS interfaces. These HTTPS integrations do not
themselves establish that the corresponding Firebase Android SDKs or the
services' server software are bundled in the application. The phone runtime
inventory separately records the three Firebase Encoders components listed
above.

The standalone [Cast receiver page](docs/cast-receiver.html) loads Google's Cast
Application Framework receiver SDK from:

`https://www.gstatic.com/cast/sdk/libs/caf_receiver/v3/cast_receiver_framework.js`

This is a runtime CDN dependency of the receiver page, separate from the phone's
Maven Cast Sender SDK dependency. The URL selects the CAF v3 channel, not an
immutable resolved patch version. Google's Cast SDK Additional Developer Terms
apply; Streaming Radio's Apache-2.0 license does not relicense CAF. The Android
runtime inventory tasks do not inventory this remotely loaded JavaScript.

Media retrieved through any service or supplied in a playlist retains its
respective owner's rights and terms.

## License text included with the application

These explanatory inventories do not replace the distributed legal text:

- [Apache License 2.0](app/src/main/assets/legal/apache-2.0.txt).
- [Application and asset notices](app/src/main/assets/legal/open-source-notices.txt).
- [Direct dependency notices](app/src/main/assets/legal/dependency-notices.txt).
- [Verified dual-release runtime dependency notices and complete embedded license texts](app/src/main/assets/legal/runtime-dependency-notices.txt).
- [Lucide ISC and Feather MIT notices](app/src/main/assets/legal/lucide-isc.txt).
- [OpenAI LoadingIndicator MIT notice](app/src/main/assets/legal/openai-loading-indicator-MIT.txt).

Preserve the extracted Apache license text from ConstraintLayout Core and Guava
failureaccess and the complete Animal Sniffer, Checker Framework Annotations,
JSR 305, Protocol Buffers, Protocol Buffers for Go v2, Protocol Buffers for Java,
Chromium `cast`, and lowercase `kotlin` notices in the runtime notice file.
Preserve the combined Apache-2.0 embedded attribution inventory across all six
Google Play Services / Cast AARs, together with all applicable asset copyright,
permission, and disclaimer text.

Phone and automotive Settings already expose Open-source licenses. These
notices belong in that existing viewer; no About screen is introduced.
