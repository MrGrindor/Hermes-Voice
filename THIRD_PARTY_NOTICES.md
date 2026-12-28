# Third-party notices

Hermes Voice is MIT-licensed (see [LICENSE](LICENSE)), except
`docs/gearslip-openmicrophone.patch`, which is AGPL-3.0-only (see
[`docs/licenses/AGPL-3.0.txt`](docs/licenses/AGPL-3.0.txt)). This file lists the third-party
components used by the app and source tree, with attribution and license details.

## Bundled runtime libraries (in the Android app)

The app bundles the following open-source libraries. Unless noted otherwise they are licensed
under the **Apache License, Version 2.0** (full text:
[`docs/licenses/Apache-2.0.txt`](docs/licenses/Apache-2.0.txt)).

- **AndroidX libraries** — © The Android Open Source Project, Apache-2.0:
  - `androidx.core:core-ktx` 1.15.0 and its transitive AndroidX libraries
    (annotation, collection, concurrent-futures, interpolator, lifecycle, profileinstaller,
    startup, tracing, versionedparcelable)
  - `androidx.lifecycle` 2.8.7 (runtime, runtime-compose, viewmodel-compose)
  - `androidx.activity:activity-compose` 1.9.3
  - AndroidX Compose BOM 2024.12.01 (UI, UI graphics, foundation, runtime)
  - `androidx.compose.material3:material3` (version from the Compose BOM)
  - `androidx.compose.material:material-icons-core` — Material Icons are © Google LLC,
    Apache-2.0
  - `androidx.car.app:app` and `androidx.car.app:app-projected` 1.8.0
  - Other transitive AndroidX libraries: arch.core 2.2.0, autofill 1.0.0, Compose animation and
    material-ripple 1.7.6, customview-poolingcontainer 1.0.0, emoji2 1.3.0, exifinterface 1.3.6,
    graphics-path 1.0.1, media 1.7.0, savedstate 1.2.1
- **AndroidX Media3** — `androidx.media3:media3-session` 1.5.1 and its transitive AndroidX Media3
  modules (`media3-common`, `media3-database`, `media3-datasource`), © The Android Open Source
  Project, Apache-2.0.
- **Guava** — `com.google.guava:guava` 33.3.1-android (ListenableFuture etc., pulled in
  transitively by Media3), © The Guava Authors, Apache-2.0.
- **Guava's transitive dependencies**:
  - `com.google.guava:failureaccess` 1.0.2 — © The Guava Authors, Apache-2.0.
  - `com.google.guava:listenablefuture` 9999.0-empty-to-avoid-conflict-with-guava — an empty
    placeholder jar (no classes) from the Guava project, Apache-2.0.
  - `com.google.errorprone:error_prone_annotations` 2.28.0 — © The Error Prone Authors,
    Apache-2.0.
  - `com.google.j2objc:j2objc-annotations` 3.0.0 — © Google Inc., Apache-2.0.
  - `com.google.code.findbugs:jsr305` 3.0.2 — from the FindBugs project (the artifact names no
    overall copyright holder), Apache-2.0. Its `javax.annotation.concurrent` annotations are
    © 2005 Brian Goetz (<http://www.jcip.net>), licensed under the
    [Creative Commons Attribution License 2.5](http://creativecommons.org/licenses/by/2.5).
  - `org.checkerframework:checker-qual` 3.43.0 — © 2004-present by the Checker Framework
    developers, **MIT License** (full text: [`docs/licenses/MIT.txt`](docs/licenses/MIT.txt)).
- **JSpecify** — `org.jspecify:jspecify` 1.0.0 (pulled in transitively by `androidx.car.app`),
  © The JSpecify Authors, Apache-2.0.
- **Kotlin and kotlinx.coroutines** — Kotlin stdlib 2.1.20 and kotlinx.coroutines 1.9.0,
  © JetBrains s.r.o. and contributors, Apache-2.0.
- **JetBrains Java annotations** — `org.jetbrains:annotations` 23.0.0 (pulled in transitively by
  kotlinx.coroutines), © JetBrains s.r.o., Apache-2.0.
- **OkHttp and Okio** — OkHttp 4.12.0 and its Okio dependency, © Square, Inc., Apache-2.0.
- **Gradle wrapper** — `gradlew`, `gradlew.bat` and `gradle/wrapper/gradle-wrapper.jar`
  (Gradle 8.11.1), © Gradle, Inc. and contributors, Apache-2.0.

## Assets and icons

- The launcher artwork (`app/src/main/res/drawable/ic_launcher_*`, `mipmap-anydpi-v26/`),
  `docs/logo.svg`, `docs/logo.png`, `docs/banner.svg`, `docs/banner.png`, and the Hermes Voice
  UI screenshots are original Hermes Voice artwork.
- The vector drawables `ic_car_mic.xml`, `ic_car_stop.xml`, `ic_car_new_chat.xml`,
  `ic_song_id.xml` and `ic_stat_voice.xml` use Google Material Icons path data,
  © Google LLC, Apache-2.0.
- The two car screenshots in `docs/screenshots/` show the AARE car host UI
  ([AARE](https://github.com/prototux/AARE), GPL-3.0) and include the Plexamp icon
  (Plexamp and Plex are trademarks of Plex, Inc.). See the README for credits.

## Build and test tooling (not shipped in the app)

- **JUnit** 4.13.2 — Eclipse Public License 1.0.
- **kotlinx-coroutines-test** 1.9.0 — Apache-2.0.
- **org.json:json** 20260814 — JSON.org license; test classpath only (the app uses Android's
  platform `org.json`).
- **Android Gradle Plugin** 8.7.3 and **Kotlin Gradle plugin** 2.0.21 — Apache-2.0.
- **shazamio** 0.9.0 — installed at runtime by `host/songid/install.sh` into a host-side
  Python venv; it is not bundled in this repository or the APK. See its upstream distribution
  for its license.

## Patch file

- `docs/gearslip-openmicrophone.patch` is derived from
  [Gearslip](https://github.com/twinksoftware/Gearslip), © 2026 Twink Software LLC and
  contributors, and is licensed under **AGPL-3.0-only**; see
  [`docs/licenses/AGPL-3.0.txt`](docs/licenses/AGPL-3.0.txt).
