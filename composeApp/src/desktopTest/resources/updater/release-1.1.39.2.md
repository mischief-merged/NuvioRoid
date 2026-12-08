NuvioRoid is a fork of Nuvio Desktop with offline downloads, auto-download, download checks, trip planning and travel mode. This release is based on upstream Nuvio Desktop 0.1.39. See [FORK.md](https://github.com/mischief-merged/NuvioRoid/blob/nuvioroid/FORK.md) and the [changelog](https://github.com/mischief-merged/NuvioRoid/blob/nuvioroid/CHANGELOG.md).

**Alpha.** Expect rough edges and breaking changes.

## Install (macOS, Apple silicon)

1. Download `NuvioRoid-1.1.39.2-macos-arm64.dmg`, open it and drag NuvioRoid to Applications, replacing the older copy. Your downloads, library and settings are kept.
2. The build is not signed with an Apple developer certificate, so macOS blocks the first launch. Open it once, then go to System Settings > Privacy & Security and choose "Open Anyway".

NuvioRoid installs beside the official Nuvio app, with its own name, icon and data folder, and it does not update itself.

## What's new


### Added

- Surprise me keeps a few recommended titles downloaded; skipping one removes it and it does not come back ([#168](https://github.com/mischief-merged/NuvioRoid/pull/168)).
- Download profiles (Laptop, TV, Best available and your own) with a settings page for defaults; the old quality and bitrate choices move under Advanced ([#167](https://github.com/mischief-merged/NuvioRoid/pull/167)).
- After a season download of a show that is still airing, the app offers to keep downloading new episodes ([#164](https://github.com/mischief-merged/NuvioRoid/pull/164)).
- Auto-download rules can mix random watched episodes, the latest released ones and the next unwatched ones ([#163](https://github.com/mischief-merged/NuvioRoid/pull/163)).

### Fixed

- A download that turns out far larger than its listed size is stopped and the next source is tried ([#166](https://github.com/mischief-merged/NuvioRoid/pull/166)).
- Desktop controls answer the accessibility press action again ([#165](https://github.com/mischief-merged/NuvioRoid/pull/165)).

## Checksum

```
2abb032644c19c0c8034eb4ce74b0f48de05f86158631f299ae29d3bdb1df8ee  NuvioRoid-1.1.39.2-macos-arm64.dmg
```
