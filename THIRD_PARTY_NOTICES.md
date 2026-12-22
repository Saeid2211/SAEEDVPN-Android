# Third-party notices — SAEED VPN

This project is distributed under **GNU General Public License v3.0 or later**. The app bundles and/or depends on the following third-party software. Their respective licenses remain applicable to those components.

## sing-box / libbox 1.13.14

- Upstream: <https://github.com/SagerNet/sing-box>
- License: GNU General Public License v3.0 (see upstream `LICENSE` and any additional terms included by the upstream project).
- This distribution includes `app/libs/libbox.aar`, containing the Android libbox classes and the `arm64-v8a` native library.
- The corresponding upstream source for the bundled version must be made available with any public binary distribution, along with this application's complete corresponding source, under the applicable GPL terms.
- This application is an independent project. It is not the sing-box project, is not endorsed by SagerNet, and does not claim affiliation with the upstream maintainers. Do not use upstream names or marks to imply endorsement.

## WireGuard Android tunnel library

- Artifact: `com.wireguard.android:tunnel:1.0.20230706`
- Upstream: <https://git.zx2c4.com/wireguard-android/>
- License: Apache License 2.0 (`LICENSES/Apache-2.0.txt`).

## AndroidX, Jetpack Compose and Kotlin

The AndroidX, Jetpack Compose and Kotlin dependencies are distributed under their respective upstream Apache License 2.0 or other applicable licenses. The resolved dependency inventory must be generated from the exact release build using `./gradlew :app:dependencies --configuration releaseRuntimeClasspath` and published with the release.

## Notices and source availability

The canonical source repository URL is written to `app/src/main/assets/NOTICE.txt` by `tools/configure_app.py`. A release is blocked until that URL is configured. Publish the matching source for each distributed APK version; do not rely on the ZIP alone if you publish a binary elsewhere.
