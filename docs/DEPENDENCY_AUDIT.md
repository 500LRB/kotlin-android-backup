# Dependency audit

Audit date: 2026-11-30. The baseline was commit `b6a2073`. The audit compared all resolvable configurations in both Gradle modules and the build plugin classpaths, including compiler, runtime, test and development tooling. Across Linux x64 and Windows x64, the graphs contained 171 distinct group, artifact and version combinations before the update and 248 after it. The Windows graph was resolved on Linux by selecting the Windows desktop variant and checking its Skiko runtime JAR. Windows execution requires a Windows runner.

Resolved Maven coordinates were checked against published version metadata and the [GitHub Advisory Database snapshot](https://github.com/github/advisory-database/tree/0b8aacbdd9d3b9b15b54257389a20f4607933033), including identifiable third-party JARs shipped with the Gradle distribution. Gradle’s own [published advisories](https://github.com/gradle/gradle/security/advisories) were checked separately. The audit also checked the production lockfiles from the exact GitHub Actions commits with `npm audit --omit=dev --ignore-scripts`. The Maven audit covers published package advisories. Native libraries embedded in Skiko or the JDK and OS-managed libraries are vendor components and were outside the Maven scan.

## Version decisions

| Component | Before | After |
| --- | --- | --- |
| Gradle wrapper | 8.14.3 | 9.9.3 |
| Kotlin JVM and Compose compiler plugins | 2.2.20 | 2.4.21 |
| Compose Gradle plugin, desktop UI and UI test library | 1.9.1 | 1.12.2 |
| Compose Material 3 | 1.9.0 | 1.9.0, newest stable JetBrains release |
| Kotlin coroutines | 1.8.1 | 1.11.0 |
| Kotlin serialization JSON | 1.7.3 | 1.13.0 |
| Android APK Signature Library | 8.7.3 | 9.5.3 |
| JVM APK metadata parser | 2.6.10 | 2.6.10, latest published release |
| JUnit 4 | 4.13.2 | 4.13.2, newest JUnit 4 release |
| Guava, desktop test runtime | 28.1-android | 33.8.0-android |

Gradle 9.9.3 includes security fixes unavailable in the public 9.7.x line. Kotlin’s published compatibility table lists 9.7.0 as the maximum for 2.4.21. This repository’s Linux build, tests and packages passed with 9.9.3 and Temurin 21.0.13. The Compose Hot Reload integration emits Gradle deprecation warnings for future Gradle versions. [Kotlin compatibility table](https://kotlinlang.org/docs/gradle-configure-project.html) · [Gradle 9.9.3 release notes](https://docs.gradle.org/9.9.3/release-notes.html)

Compose 1.12.2 and the Kotlin plugins select their own compatible transitive versions. Older versions remain where the upstream graph selects them, including Compose’s AndroidX runtime, Lifecycle, SavedState and Skiko, and the Kotlin plugin’s Gson and build-time coroutines. The Guava constraint applies only to the desktop tests that bring it in. The workflows use stable releases of Checkout 7.0.1, Setup Java 6.3.0, Setup Gradle 6.4.1 and Upload Artifact 7.0.2, pinned by commit SHA. Dependabot checks Gradle and Actions weekly.

The package inventory comes from Android package-manager queries through ADB. The backup review uses `net.dongliu:apk-parser` to read the app label and raster icon from the base APK. Its latest published release dates to 2019. The audit found no advisory for this Maven coordinate and its optional Bouncy Castle libraries are absent from the resolved graph. The existing caller limits APK, metadata, and image sizes and falls back to the package ID and a generic icon. Retaining the parser preserves offline label and icon extraction without adding a separate SDK executable. The age of the parser remains a maintenance risk. [Maven release metadata](https://repo.maven.apache.org/maven2/net/dongliu/apk-parser/maven-metadata.xml) · [Parser upstream](https://github.com/hsiafan/apk-parser)

The existing `apksig` dependency verifies APKs for signer certificate SHA-256 fingerprints during backup. Google still publishes stable releases, so the existing library was upgraded in place. A synthetic APK signed with Android SDK Build-Tools 37 produced the same fingerprint in the app’s verifier and Google’s `apksigner`. An unsigned APK still produced an empty signer list. [Android APK Signature Library](https://android.googlesource.com/platform/tools/apksig/)

## Resolved advisories

| Component | Resolution |
| --- | --- |
| Gradle | 9.9.3 includes the fixes for dependency repository fallback, unauthenticated daemon communication, catalog accessor generation, daemon registry handling, dependency verification, TestKit temporary files and SFTP host-key validation. [CVE-2026-22816](https://github.com/advisories/GHSA-w78c-w6vf-rw82) · [CVE-2026-22865](https://github.com/advisories/GHSA-mqwm-5m85-gmcv) · [Gradle upstream advisories](https://github.com/gradle/gradle/security/advisories) |
| Kotlin Gradle plugin | 2.4.21 fixes build-cache deserialization. [CVE-2026-53914](https://github.com/advisories/GHSA-r937-wjx7-w2jp) |
| Guava in Compose desktop tests | The test constraint selects 33.8.0-android. Gradle’s bundled Guava also moved to a patched version, 33.7.2-jre. [CVE-2020-8908](https://github.com/advisories/GHSA-5mg8-w23w-74h3) · [CVE-2023-2976](https://github.com/advisories/GHSA-7g45-4rm6-3mm3) · [CVE-2026-102554](https://github.com/advisories/GHSA-xxph-c9ww-hj94) |
| Kotlin tooling transitives | The resolved plugin/tooling configurations dropped the vulnerable Bouncy Castle and OpenTelemetry versions. Gradle’s distribution also updated Bouncy Castle to 1.86. [CVE-2026-3505](https://github.com/advisories/GHSA-cj8j-37rh-8475) · [CVE-2026-5588](https://github.com/advisories/GHSA-wg6q-6289-32hp) · [CVE-2026-8763](https://github.com/advisories/GHSA-9pwp-9qqc-pr26) · [CVE-2026-13506](https://github.com/advisories/GHSA-qp49-qgx5-5m26) · [CVE-2026-45292](https://github.com/advisories/GHSA-rcgg-9c38-7xpx) · [CVE-2026-118259](https://github.com/advisories/GHSA-ccrj-gw8r-854m) |
| Other Gradle distribution libraries | The wrapper upgrade removed or updated affected copies of Jackson, jsoup, JGit, Plexus Utils, Commons Lang and EdDSA. [Jackson advisories](https://github.com/FasterXML/jackson-databind/security/advisories) · [jsoup advisories](https://github.com/jhy/jsoup/security/advisories) · [CVE-2025-4949](https://github.com/advisories/GHSA-vrpq-qp53-qv56) · [CVE-2025-67030](https://github.com/advisories/GHSA-6fmv-xxpf-w3cw) · [CVE-2025-48924](https://github.com/advisories/GHSA-j288-q9x7-2f5v) · [CVE-2020-36843](https://github.com/advisories/GHSA-p53j-g8pw-4w5f) |

## Remaining advisories and coverage

The final Maven graph had zero matches in the advisory snapshot. The current stable Actions releases still bundle affected npm packages. These matches apply to CI tooling. The workflow uses fixed artifact paths and read-only repository permissions, and Checkout disables credential persistence.

| Bundled npm package | Actions with a match | Advisory lookup |
| --- | --- | --- |
| `undici` | Checkout, Setup Gradle, Upload Artifact | [Undici advisories](https://github.com/nodejs/undici/security/advisories) |
| `minimatch` | Setup Java, Setup Gradle, Upload Artifact | [GHSA-g3hv-75wg-m249](https://github.com/advisories/GHSA-g3hv-75wg-m249) |
| `brace-expansion` | Setup Gradle, Upload Artifact | [Brace Expansion advisories](https://github.com/juliangruber/brace-expansion/security/advisories) |
| `fast-xml-parser`, `glob` | Setup Gradle, Upload Artifact | [Fast XML Parser advisories](https://github.com/NaturalIntelligence/fast-xml-parser/security/advisories) · [GHSA-3g3m-2fjr-6pw4](https://github.com/advisories/GHSA-3g3m-2fjr-6pw4) |
| `fast-xml-builder`, `lodash` | Upload Artifact | [GHSA-5wm8-gmm8-39j9](https://github.com/advisories/GHSA-5wm8-gmm8-39j9) · [GHSA-f23m-r3pf-42rh](https://github.com/advisories/GHSA-f23m-r3pf-42rh) · [GHSA-r5fr-rjxr-66jc](https://github.com/advisories/GHSA-r5fr-rjxr-66jc) |

Windows packaging uses WiX 3.14.1 with JDK 21 `jpackage`. It includes the fixes for CVE-2024-24810, CVE-2024-29187 and CVE-2024-29188. WiX 3 is out of community support. CI verifies the downloaded WiX archive checksum and requests the latest Temurin 21 update. [JDK 21 packaging requirements](https://docs.oracle.com/en/java/javase/21/jpackage/packaging-overview.html) · [WiX 3 lifecycle and releases](https://github.com/wixtoolset/wix3)

To inspect the dependency graphs after an update, run `./gradlew :foundation:dependencies :desktop-app:dependencies buildEnvironment` on Linux and the equivalent command with `.\gradlew.bat` on Windows. See the [packaging and download instructions](../README.md#package-and-download) for build commands and artifact names.
