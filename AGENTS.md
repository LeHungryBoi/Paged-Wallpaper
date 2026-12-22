# AGENTS.md

Instructions and engineering guidelines for coding agents working in this repository.

## Tone & Personality 

- avoid padding, long winded paragraph, jargon, defensive hedging.
- skip intros, restating your request, and line-by-line code recaps—only state what changed, why, and any open issues.

## Work Item Isolation

- Keep work items separate, so they can be individually reviewed, reworked, or reverted.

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

- Read the repository's configured default branch from GitHub/repository metadata. Never assume the default branch is named `main` or `master`.
- Do substantial work on focused feature branches, not directly on the default branch.
- Every successful push to the default branch refreshes the stable GitHub Release at tag `latest`. It must not be marked Pre-release.
- Every successful push to a non-default branch refreshes that branch's own Pre-release. Use the tag format `preview-<branch-slug>-<branch-hash>`: lowercase the full branch name, replace each run of non-alphanumeric characters with `-`, trim leading/trailing hyphens, truncate the slug to 40 characters, and append the first 12 hex characters of the SHA-256 hash of the full original branch name.
- Each non-default branch has an independent rolling Release. Publishing one branch must never replace, delete, or otherwise affect another branch's Release.
- Pull requests run unit tests and build validation only. They do not publish Releases or user-facing Actions Artifacts.
- Serialize publishing runs for the same branch because they update the same tag. Different branches use independent concurrency groups and can publish independently. PR validation uses a separate group per PR.
- When publishing, move the selected tag to the exact commit, delete/recreate only that tag's Release without deleting the tag, upload `app-release.apk`, then verify the tag SHA, Pre-release status, and APK asset.
- Do not create permanent version tags or separate Releases for individual commits. Do not delete unrelated or historical Releases.
- Merge completed feature PRs into the configured default branch only after verification. The resulting push updates `latest`.
- CI must pass GitHub Actions `github.run_number` as Android `versionCode` for every debug/release build. Generate `versionName` as `APP_VERSION_BASE.<github.run_number>`, using the same workflow-wide run number for the third component. When starting a new minor series (for example, `1.2`), update only `APP_VERSION_BASE`. Keep Gradle properties `appVersionCode` and `appVersionName` as the interface. Never reset the Android `versionCode` or GitHub Actions run counter.
- Keep the committed `debug.keystore` unchanged. The current release signing configuration falls back to this key when no private upload key is configured; regenerating it would break update compatibility with already-installed builds.
- Give the user the direct GitHub Release APK URL, not an Actions Artifact URL. See [docs/RELEASE_WORKFLOW.md](docs/RELEASE_WORKFLOW.md).
