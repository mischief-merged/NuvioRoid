# Releasing NuvioRoid

This guide describes how NuvioRoid versions are numbered and the steps required to publish a release.

## Version scheme

NuvioRoid tracks three coordinated version values for every release:

1. **User-visible fork version (four parts):** `<upstream-major>.<upstream-minor>.<upstream-patch>.<fork-release>`
   - Used in the app's Settings and About footer and crash-report version metadata, for the git tag (`nuvioroid-<fork-version>`), GitHub release title and notes, [CHANGELOG.md](../CHANGELOG.md), [README.md](../README.md), and the published DMG filename (`NuvioRoid-<fork-version>-macos-arm64.dmg`).
   - On desktop, `AppVersionPolicy.displayVersionName` decodes the package version with `decodeForkVersion()` in `composeApp/src/commonMain/kotlin/com/nuvio/app/core/build/ForkVersion.kt`. For example, `1.1.3801` displays as `1.1.38.1`; the build number comes directly from `VERSION_CODE`. There is no separate fork-release constant to update. Unrecognized inputs (including suffixes, incomplete versions, release zero, non-numeric or overflowing components) display unchanged.
   - The upstream attribution is separate: `UPSTREAM_DESKTOP_VERSION` in `ForkVersion.kt` records the upstream desktop version (currently `0.1.39`). Update it on an upstream sync. The leading upstream `0` cannot be recovered from the clamped package version. The existing core-version attribution remains derived from `AppVersionConfig.VERSION_NAME`.
   - Upstream Nuvio Desktop `0.1.36-alpha` maps to base `1.1.36` because `jpackageCompatibleVersion` clamps a leading `0` to `1` for macOS packaging, so the first fork release is `1.1.36.1`.

2. **Three-part numeric package version (`VERSION_NAME` in `composeApp/Configuration/DesktopVersion.properties`):**
   ```text
   <upstream-major>.<upstream-minor>.<upstream-patch * 100 + fork-release>
   ```
   - `composeApp/build.gradle.kts` reads `VERSION_NAME` from `composeApp/Configuration/DesktopVersion.properties` (overridable via `-Pnuvio.desktop.versionName`, `NUVIO_DESKTOP_VERSION_NAME`, or `local.properties`) into `desktopReleaseVersionName`, compiles it into `AppVersionConfig.DESKTOP_VERSION_NAME`, and passes it through `jpackageCompatibleVersion()` to set `nativeDistributions.packageVersion` (which writes `CFBundleShortVersionString` and `CFBundleVersion` into `NuvioRoid.app/Contents/Info.plist`).
   - `jpackageCompatibleVersion()` strips any `-` or `+` suffix, splits on `.`, requires **1 to 3 non-negative numeric components**, pads to 3 components, and clamps the first component to at least `1`. Passing a four-part numeric version such as `1.1.36.2` fails the Gradle build, and renaming the DMG file alone does not change the internal version inside the `.app` bundle.
   - Encoding the fork release in the third component (`<upstream-patch * 100 + fork-release>`) keeps a valid three-part numeric package version (`major >= 1`) that strictly increases on every fork release and upstream bump (supporting up to 99 fork releases per upstream patch).

3. **Version code (`VERSION_CODE` in `composeApp/Configuration/DesktopVersion.properties`):**
   ```text
   <upstream-version-code * 100 + fork-release>
   ```
   - `composeApp/build.gradle.kts` reads `VERSION_CODE` (overridable via `-Pnuvio.desktop.versionCode`, `NUVIO_DESKTOP_VERSION_CODE`, or `local.properties`) into `desktopReleaseVersionCode` and compiles it into `AppVersionConfig.DESKTOP_VERSION_CODE` (shown as the build number in Settings > About and diagnostics).
   - Multiplying the upstream code (currently `38`) by `100` and adding `<fork-release>` guarantees a strictly increasing positive integer that stays above upstream codes and never collides when rebasing onto a newer upstream release.

### Version mapping examples

| User-visible fork version | Git tag | `VERSION_NAME` (package version) | `VERSION_CODE` | Published DMG filename |
|---|---|---|---|---|
| `1.1.36.1` | `nuvioroid-1.1.36.1` | `1.1.3601`\* | `3601`\* | `NuvioRoid-1.1.36.1-macos-arm64.dmg` |
| `1.1.36.2` | `nuvioroid-1.1.36.2` | `1.1.3602` | `3602` | `NuvioRoid-1.1.36.2-macos-arm64.dmg` |
| `1.1.36.3` | `nuvioroid-1.1.36.3` | `1.1.3603` | `3603` | `NuvioRoid-1.1.36.3-macos-arm64.dmg` |
| `1.1.37.1` | `nuvioroid-1.1.37.1` | `1.1.3701` | `3701` | `NuvioRoid-1.1.37.1-macos-arm64.dmg` |
| `1.1.38.1` | `nuvioroid-1.1.38.1` | `1.1.3801` | `3801` | `NuvioRoid-1.1.38.1-macos-arm64.dmg` |

\* `1.1.36.1` was built before this release bump process was introduced, while `DesktopVersion.properties` still held upstream `0.1.36-alpha` / `36`. Starting with `1.1.36.2`, every release must update `DesktopVersion.properties` before testing, packaging, and tagging.

### Files to update per release

Update and commit these files before running the release tests, candidate DMG build, and tag:

1. `composeApp/Configuration/DesktopVersion.properties` — set `VERSION_NAME` to the three-part numeric package version and `VERSION_CODE` to the monotonic integer code (directly or with `./scripts/set-version.sh --desktop <package-version> --desktop-code <version-code>`).
2. `CHANGELOG.md` — move the entries under `## [Unreleased]` into a new dated section `## [<fork-version>] - YYYY-MM-DD`, leave an empty `## [Unreleased]` section above it, and update the comparison links at the bottom of the file.
3. `README.md` — update the macOS download link text and target URL so they point to tag `nuvioroid-<fork-version>`.
4. `composeApp/src/commonMain/kotlin/com/nuvio/app/core/build/ForkVersion.kt` *(on the `nuvioroid` branch only, when syncing upstream)* — update `UPSTREAM_DESKTOP_VERSION` to the upstream desktop version without its suffix, e.g. `0.1.38` for upstream `0.1.38-alpha`. A fork-only release bump needs no source edit: its display version and build come from `DesktopVersion.properties`.

## Release branches

- `downloads-suite` is the default branch and combines the fork's changes under the upstream app name.
- `nuvioroid` merges `downloads-suite` and carries the NuvioRoid app name, icon, Settings footer attribution, and macOS bundle identifier. Release tags and macOS DMGs are built from `nuvioroid`.

## In-app updates

The updater is **off by default**. An empty or missing build setting keeps checks, prompts and update controls off. Enable it explicitly when building a release:

```text
-Pnuvioroid.updateFeed=public
```

The same setting can be supplied as `NUVIOROID_UPDATE_FEED=public` in `local.properties` or the build environment. The Gradle property takes priority; otherwise `local.properties` takes priority over the environment. This is compiled into the app. There is no runtime feed override.

`public` selects only `mischief-merged/NuvioRoid` releases. Both published pre-releases and ordinary releases are eligible, since alpha releases are published as pre-releases. Drafts are excluded. The updater compares fork versions and selects the newest eligible version, with exactly `NuvioRoid-<version>-macos-arm64.dmg` (or `macos-x86_64` on that architecture) and `SHA256SUMS.txt` from that same release. Both asset URLs must belong to that fork and tag. The checksum file must list the exact bare DMG filename, without directory names. Conflicting duplicate checksums are refused.

For a private feed, set the build setting to an HTTPS manifest URL or a trusted local manifest path instead of `public`. A minimal manifest is:

```json
{
  "version": "1.1.40.1",
  "url": "NuvioRoid-1.1.40.1-macos-arm64.dmg",
  "notes": "## Fixed\n- A plain-English description of the change."
}
```

Place `SHA256SUMS.txt` beside the DMG. The optional manifest `sha256` value must agree with that file. Network manifests and artifacts, including redirects, require HTTPS. Local manifests may use local DMGs; source files are read only. App folders, plaintext downloads, credentials in URLs, and parent traversal are refused. Artifact filenames use letters, digits, dots, underscores and hyphens.

Transfers are capped at 1 GiB, feed text at 8 MiB, individual release notes at 65,536 characters, and expanded app contents at 2 GiB and 100,000 entries. The payload must have the fork bundle identifier, the advertised version, a version newer than the running app, and a valid signature state matching the running app. Unsigned must match unsigned, ad hoc must match ad hoc, and certificate-signed builds must match their team and designated requirement; signed builds also keep the same signing identifier. A transition between signing states needs a manual install.

Published notes are bundled from this changelog. Fetched notes are saved locally for offline history and the next launch's one-time What's new sheet. Updater bookkeeping lives under `~/Library/Preferences/NuvioRoidUpdater`, outside the account data folder; notes and settings-backup copies live in the app cache. No existing account data is moved or changed. Notes are displayed as plain text. History is never trimmed to a fixed number of versions. If the fetched history cannot be saved within its 8 MiB cache limit, the update is refused without overwriting the saved history. Full update details open before the user starts an update. Automatic checks, including failed attempts, wait at least a day between attempts; manual checks can run sooner.

Before enabling the release build, run the release checklist below and exercise the actual packaged upgrade on a separate test installation. Verify matching signatures, settings backup, Trash, quit/save gates, reopening, and the once-only What's new sheet. Installation waits for downloads, companion saves and any open player session, including a paused or minimized player. New transfers and playback cannot start during replacement. The normal quit/save gates still run before exit.

## Release checklist

Every step below must pass in order before publishing. If any check fails or cannot run, stop and do not publish the release.

### 1. Merge and approve target pull requests

- Confirm every pull request planned for the release has been reviewed, approved, and merged into `downloads-suite`.
- Keep risky changes (sign-in, storage, migrations) small and separate rather than bundling them with unrelated features.

### 2. Update version files and release docs

Before running the release test pass or building the candidate DMG:

1. Update `composeApp/Configuration/DesktopVersion.properties` on `downloads-suite`:
   ```bash
   ./scripts/set-version.sh --desktop <package-version> --desktop-code <version-code>
   ./scripts/set-version.sh --show
   ```
   (For example, for `1.1.36.2`: `--desktop 1.1.3602 --desktop-code 3602`.)
2. Update [CHANGELOG.md](../CHANGELOG.md) (move `## [Unreleased]` into `## [<fork-version>] - YYYY-MM-DD`, leave an empty `## [Unreleased]` above it, and update the comparison links).
3. Update the download link and version label in [README.md](../README.md) to point to tag `nuvioroid-<fork-version>`.
4. Commit these changes on `downloads-suite` and merge `downloads-suite` into `nuvioroid`.
5. On `nuvioroid`, check the attribution before running Step 3:
   - When syncing upstream, update `UPSTREAM_DESKTOP_VERSION` in `composeApp/src/commonMain/kotlin/com/nuvio/app/core/build/ForkVersion.kt` and commit it. It must match the upstream desktop release without its suffix (currently `0.1.39`). Leave it unchanged for fork-only release bumps.
   - Confirm Settings and About show the decoded `<fork-version>` and `VERSION_CODE` as the build. For `VERSION_NAME=1.1.3801` and `VERSION_CODE=3801`, they must show `Version 1.1.38.1 (build 3801)` and `Based on Nuvio Desktop 0.1.38`, followed by the core version when it applies. No `ForkIdentity.BUILD` or second fork-release number exists.
   - Crash-report release metadata and version tags use the same displayed version and build. `AppVersionPolicy.packageVersionName` preserves the encoded value for existing service fields such as scrobbling; updater comparisons and package metadata also retain the package version.

### 3. Run the full desktop test suite

Run the desktop test suite on macOS (Apple silicon) against the version-bumped release candidate commit:

```bash
./gradlew :composeApp:desktopTest
```

Confirm there are no new failures. Only the three upstream failures listed in [FORK.md](../FORK.md) (`DesktopWindowInsetsTest`, `SettingsNavigationTest`, `WatchProgressIdentityTest`) are expected.

### 4. Build the candidate macOS DMG and checksums

Build the macOS (Apple silicon) DMG from the version-bumped `nuvioroid` release candidate commit:

```bash
./gradlew :composeApp:packageDmg
```

(Or `./gradlew :composeApp:packageReleaseDmg` for a release distribution.)

1. Confirm the packaged app bundle carries the updated package version in `Contents/Info.plist` (`CFBundleShortVersionString` and `CFBundleVersion` equal `<package-version>`, e.g. `1.1.3602`), not an older upstream version.
2. Copy or rename the resulting DMG to `NuvioRoid-<fork-version>-macos-arm64.dmg` and generate its SHA-256 checksum file:
   ```bash
   shasum -a 256 NuvioRoid-<fork-version>-macos-arm64.dmg > SHA256SUMS.txt
   ```

**Every release must replace the downloadable DMG.** Always build and verify a fresh `NuvioRoid-<fork-version>-macos-arm64.dmg` and matching `SHA256SUMS.txt` from the release candidate commit—never reuse an earlier DMG.

### 5. Pass the pre-install release check on the candidate DMG

Run the full release check tracked in [issue #113](https://github.com/mischief-merged/NuvioRoid/issues/113) on a separate test machine **using the actual candidate `NuvioRoid-<fork-version>-macos-arm64.dmg` built in Step 4** before installing on a daily-use machine, tagging, or publishing:

1. Back up the current app and data folder (settings files, not videos).
2. Install `NuvioRoid.app` from the candidate DMG over the currently installed build and start it on a copy of a real data folder (signed in when account sign-in is enabled).
3. Confirm the installed app's `Contents/Info.plist` version (`<package-version>`, e.g. `1.1.3602`), Settings display version (`<fork-version>`, e.g. `1.1.36.2`, not `1.1.3602.2`), and build code (`<version-code>`, e.g. `3602`) match the release candidate.
4. Verify on first start, after a normal quit and reopen, and after a forced quit that sign-in state, library, downloads list, watch progress, auto-download rules, profiles, and settings are all present and that downloaded videos still play.
5. Click through every path the release adds or changes from start to finish.
6. Repeat the changed paths under constrained networks (hotspot, slow, lossy, one host blocked, offline), then restore the network.
7. Record what was exercised and anything that could not be verified. If any required step fails or cannot run, stop—if a code or packaging fix is needed, commit it, rebuild the candidate DMG, and repeat Steps 3–5 before tagging.

### 6. Tag the release

Tag the exact `nuvioroid` commit that produced the verified candidate DMG:

```bash
git tag -a nuvioroid-<fork-version> -m "NuvioRoid <fork-version>"
git push origin downloads-suite nuvioroid nuvioroid-<fork-version>
```

### 7. Publish the GitHub release

Publish a GitHub release for tag `nuvioroid-<fork-version>` using the exact DMG and checksum file verified in Steps 4–5:

- Use the new version section from `CHANGELOG.md` as the release notes (along with the macOS install instructions and SHA-256 checksum).
- Attach both `NuvioRoid-<fork-version>-macos-arm64.dmg` and `SHA256SUMS.txt`.
- Mark the release as a **pre-release** while NuvioRoid is in alpha.

Example command:

```bash
gh release create nuvioroid-<fork-version> \
  NuvioRoid-<fork-version>-macos-arm64.dmg \
  SHA256SUMS.txt \
  --title "NuvioRoid <fork-version>" \
  --notes-file release-notes.md \
  --prerelease
```

### 8. Verify the published release and download

Before announcing the release or considering it done, verify what users actually download:

1. Download both published assets into a clean temporary directory:
   ```bash
   mkdir -p verify-release && cd verify-release
   gh release download nuvioroid-<fork-version> \
     -R mischief-merged/NuvioRoid \
     -p "NuvioRoid-<fork-version>-macos-arm64.dmg" \
     -p "SHA256SUMS.txt"
   ```
2. Verify the SHA-256 checksum of the downloaded DMG:
   ```bash
   shasum -a 256 -c SHA256SUMS.txt
   ```
   Confirm the output reports `OK`.
3. Mount the downloaded DMG and verify that the `.app` inside matches the tagged release:
   ```bash
   hdiutil attach NuvioRoid-<fork-version>-macos-arm64.dmg -nobrowse -readonly
   plutil -p /Volumes/NuvioRoid/NuvioRoid.app/Contents/Info.plist | grep -E 'CFBundle(ShortVersionString|Version)'
   ```
   Confirm `CFBundleShortVersionString` and `CFBundleVersion` match `<package-version>` (e.g. `1.1.3602`), and after installing and opening the app on the test machine, confirm Settings shows `<fork-version>` (e.g. `1.1.36.2`, not `1.1.3602.2`) and build `<version-code>` (e.g. `3602`). Detach the volume when done.
4. Open [README.md](../README.md) on GitHub and click the download link to confirm it resolves to tag `nuvioroid-<fork-version>` and lists the newly uploaded `NuvioRoid-<fork-version>-macos-arm64.dmg` and `SHA256SUMS.txt`.

If any post-publish check fails, fix and re-upload the corrected assets (or delete the broken release) before pointing users to it.
