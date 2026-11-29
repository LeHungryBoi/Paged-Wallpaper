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

The APK's Android `versionCode` and `versionName` come from `app/build.gradle.kts`. The CI workflow deliberately does not override them with `github.run_number`; rolling Release tags identify branch download slots and are separate from the app's user-facing version. Change the Gradle app version deliberately when making an actual app release/version change.

## Signing

The project commits `debug.keystore` intentionally and uses it as the fallback key for both debug and release builds when no private upload key is configured. Keep this file unchanged. Do not generate a replacement signing key, because installed APKs would no longer accept the next build as an update.

## Agent rules

- Do not publish a new permanent Release or version tag for every commit.
- Do not upload PR builds or normal branch builds as Actions Artifacts.
- Do not publish a feature branch as stable.
- Do not merge unfinished work just to update the stable `latest` Release.
- Verify the unit-test, APK-build, and release-publishing steps before reporting the download URL.
- Preserve historical Releases unless the user explicitly requests cleanup.
