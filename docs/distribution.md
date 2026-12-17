# Distribution & Store Submission Guide

Sketchfield publishes zero-vendor, R8-minified, signed generic Android APKs (`org.sketchfield.prototype.editor`, Android 10+ / API 29+) via [GitHub Releases](https://github.com/jtabke/sketchfield/releases).

## Signing Identity

- **Certificate SHA-256:** `C7:80:86:70:11:6C:F3:E0:26:53:7B:16:ED:73:26:00:67:6A:F0:19:09:88:C8:5E:B6:C9:77:B4:41:03:A4:59`
- **APK naming pattern:** `sketchfield-editor-v<version>-generic-release.apk` (+ `.sha256`)
- **Zero-vendor guarantee:** Every release workflow run asserts via `unzip -l` that zero BOOX/Onyx/vendor binaries or libraries are packaged into generic releases.

## Obtainium (Instant Auto-Updates)

1. Open **Obtainium** → **Add App**.
2. Enter `https://github.com/jtabke/sketchfield`.
3. Enable **Include prereleases** while releases are tagged `-alpha` / `-beta`.
4. Tap **Add** — Obtainium matches `sketchfield-editor-v*-generic-release.apk` automatically.

## IzzyOnDroid Submission Checklist

All IzzyOnDroid prerequisites are already present in this repository:

- [x] OSI-approved license ([Apache-2.0](../LICENSE) + [NOTICE](../NOTICE))
- [x] Fastlane metadata under `fastlane/metadata/android/en-US/` (`title.txt`, `short_description.txt`, `full_description.txt`, `changelogs/*.txt`, `images/icon.png`, `images/tenInchScreenshots/1.png..5.png`)
- [x] Zero proprietary SDKs, zero tracking, zero ads, zero internet permission in generic builds
- [x] Consistent signed APK attached to every tagged GitHub Release with SHA-256 checksum
- [ ] Submit an issue to [IzzyOnDroid / repo](https://gitlab.com/IzzyOnDroid/repo) referencing `https://github.com/jtabke/sketchfield`

## F-Droid Main Repo Notes

For an eventual F-Droid source-built inclusion:

- Build task: `:prototypes:editor:assembleRelease` (zero Gradle properties required; BOOX opt-in flags stay off by default).
- Dependencies are fetched solely from Google Maven and Maven Central (`settings.gradle.kts` allowlists the BOOX repo only when `-PbooxEditorLab=true`).
- Reproducible signing: `dependenciesInfo { includeInApk = false; includeInBundle = false }` is already enabled in `prototypes/editor/build.gradle.kts`, so F-Droid can compare against the upstream GitHub Release APK (`AllowedAPKSigningKeys: c7808670116cf3e026537b16ed732600676af0190988c85eb6c977b44103a459`).
