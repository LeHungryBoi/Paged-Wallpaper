# AGENTS.md

Instructions and engineering guidelines for coding agents working in this repository.

## Tone & Personality 

- avoid padding, long winded paragraph, jargon, defensive hedging.
- skip intros, restating your request, and line-by-line code recaps—only state what changed, why, and any open issues.

## Code Style & Modularity

- **Prefer modular code**: Organize code into cohesive, single-responsibility modules with clear boundaries and minimal coupling.
- **Keep functions small and focused**: Each function should do one thing well, making it easy to read, test, and maintain. Extract helper functions or separate modules when logic grows complex or handles multiple concerns.
- **Keep UI and backend separate**: Maintain strict separation between UI and backend/domain logic so either layer can evolve independently.

## File Length Limits

- **Target concise files**: Aim to keep single files under **500 lines**, and treat **1,000 lines** as a soft ceiling (maximum length).
- **Split large files**: If a file approaches 1,000 lines, split it into smaller, focused modules unless there is a clear reason to keep it together (such as generated code or large test fixtures).

## Architecture Maintenance

- **Keep `ARCHITECTURE.md` up to date**: At the end of every round of changes, review and update `ARCHITECTURE.md` to reflect any new modules, changed responsibilities, updated data flows, or architectural decisions before concluding the task.
- **Describe current state, not a changelog**: `ARCHITECTURE.md` must always reflect the *current* architecture of the system—never turn it into a changelog, commit history, or chronological list of past edits. Update existing sections in place rather than appending dated entries, "Recent Changes" logs, or "Changed X to Y" notes.
- **Maintain `/docs/` for backend APIs**: Keep backend API contracts, state models, and interfaces documented in `/docs/` so the UI can be modified without reading backend code.

## Automated Workflow

- **Auto push build**: run ```gradle installDebug``` to push build to phone after compilation.

## Git branches and rolling releases

- Work on a focused feature branch for each substantial feature, risky refactor, or multi-file fix. Do not develop directly on `gorilla`.
- Push meaningful checkpoints to the feature branch. Each successful branch push runs tests, builds a release APK, and updates that branch's own rolling GitHub Release. Its Release is marked **Pre-release**, and the `app-release.apk` asset is replaced in place.
- Branch release tags use `rolling-<branch-slug>-<hash>`. Each branch therefore has a separate download slot. Do not create a new permanent tag or Release for every commit.
- The repository's default branch is `gorilla`. Successful pushes to it update the stable, non-prerelease rolling Release at tag `latest`.
- Pull requests run unit tests and a debug APK build for validation only. PR runs do not publish Release assets or Actions Artifacts.
- Open a PR into `gorilla` when the branch is complete and verified. Merge only after checks pass; the resulting push to `gorilla` updates the stable `latest` Release.
- Give the user the GitHub Release download URL, not an Actions Artifact URL. Actions runs are for build logs and verification, not normal APK distribution.
- CI must pass GitHub Actions `github.run_number` as Android `versionCode` for every debug/release build. Generate `versionName` as `APP_VERSION_BASE.<github.run_number - APP_VERSION_RUN_START>`; the first run at the configured start is `.0`. Keep the Gradle properties `appVersionCode` and `appVersionName` as the interface. To start a new visible version series, update the base and set the run start to the next unused workflow run number. Never reset the Android `versionCode` or GitHub Actions run counter. Rolling Release tags are independent download-slot identifiers.
- Keep the committed `debug.keystore` unchanged. The current release signing configuration falls back to this key when no private upload key is configured; regenerating it would break update compatibility with already-installed builds.
- Preserve existing historical Releases unless explicitly asked to remove them.
- See [docs/RELEASE_WORKFLOW.md](docs/RELEASE_WORKFLOW.md) for the release slot behavior and download URLs.

