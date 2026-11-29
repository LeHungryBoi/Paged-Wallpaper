# Branch and Rolling Release Workflow

This repository uses GitHub Releases as the normal APK download surface. Actions runs are for build status and logs; APKs are not distributed through Actions Artifacts.

## Branch lifecycle

1. Keep `gorilla` as the integration and stable-release branch.
2. Create a focused feature branch for each substantial feature, risky refactor, or multi-file fix.
3. Push useful checkpoints to the feature branch. Each successful push runs unit tests, builds a release APK, and updates that branch's existing rolling Release.
4. Feature-branch Releases are marked **Pre-release**. Their branch-specific tag is `rolling-<branch-slug>-<hash>`; every successful push replaces the `app-release.apk` asset in the same Release.
5. Pull requests run unit tests and build a debug APK for validation only. PR runs do not publish Releases or Actions Artifacts.
6. When the work is complete and verified, open a PR into `gorilla`. Merge only after the relevant checks pass.
7. The resulting push to `gorilla` updates the stable rolling Release at the `latest` tag. It is not marked as a pre-release.
8. Delete a feature branch when it is no longer needed. Its last rolling preview Release remains available unless someone explicitly removes it.

## Release slots

| Ref | Tag | GitHub Release type | Behavior |
|---|---|---|---|
| `gorilla` | `latest` | Stable latest Release | Each successful push replaces `app-release.apk` in the same Release |
| Any other branch | `rolling-<branch-slug>-<hash>` | Pre-release | Each successful push replaces `app-release.apk` in that branch's own Release |
| Pull request | None | No Release | Unit tests and debug build only |

The short hash is calculated from the original branch name so branches with similar normalized names do not normally share the same release slot.

## Download links

Stable APK:

```text
https://github.com/LeHungryBoi/Paged-Wallpaper/releases/download/latest/app-release.apk
```

Feature preview APKs use the tag printed in the Actions run summary:

```text
https://github.com/LeHungryBoi/Paged-Wallpaper/releases/download/rolling-BRANCH-SLUG-HASH/app-release.apk
```

The run summary also links to the branch's Release page. Use that link rather than guessing the normalized branch tag.

## App versioning

CI assigns an automatic version to every debug and release APK:

- Android `versionCode` is the GitHub Actions `github.run_number`. It increases across pushes, PR validation runs, and manual workflow runs. It is the internal Android update-order number and is never reset when the visible version changes.
- Android `versionName` is `APP_VERSION_BASE.<patch>`, where `patch = github.run_number - APP_VERSION_RUN_START`. The first workflow run at the configured start number gets `.0`; subsequent runs increment automatically.
- The Gradle app configuration reads these values from `-PappVersionCode` and `-PappVersionName`. Local builds fall back to `versionCode 1` and `versionName 1.1.0`.
- The Settings screen displays `BuildConfig.VERSION_NAME` and `BuildConfig.VERSION_CODE`; never hardcode the displayed version.

For this series, `APP_VERSION_BASE=1.1` and `APP_VERSION_RUN_START=272`, so run #272 produces **1.1.0**, run #277 produces **1.1.5**, and run #286 produces **1.1.14**. The workflow run counter is shared by push, pull-request validation, and manual runs, so visible patch values can skip numbers. This is expected; never reset the counter or reuse a `versionCode`.

When starting a new visible series such as `1.2.0`, change `APP_VERSION_BASE` to `1.2` and set `APP_VERSION_RUN_START` to the next unused workflow run number. Do not reset `versionCode` or the GitHub Actions run counter. Rolling Release tags still identify branch download slots; they are separate from both Android version fields.

## Signing

The project commits `debug.keystore` intentionally and uses it as the fallback key for both debug and release builds when no private upload key is configured. Keep this file unchanged. Do not generate a replacement signing key, because installed APKs would no longer accept the next build as an update.

## Agent rules

- Do not publish a new permanent Release or version tag for every commit.
- Do not upload PR builds or normal branch builds as Actions Artifacts.
- Do not publish a feature branch as stable.
- Do not merge unfinished work just to update the stable `latest` Release.
- Verify the unit-test, APK-build, and release-publishing steps before reporting the download URL.
- Preserve historical Releases unless the user explicitly requests cleanup.
