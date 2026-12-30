# Warlock 3 (`Buckwheet/warlock3`) — Agent & Git Workflow Rules

## 1. Repository & GitHub Discipline
- **Our repository is `origin` (`Buckwheet/warlock3`).** `upstream` (`sproctor/warlock3`) is read-only unless the owner explicitly asks to open something upstream.
- Always pass `--repo Buckwheet/warlock3` to `gh` commands (`issue`, `pr`, `run`, `release`) so nothing is accidentally created on `upstream`.
- Check for an existing open issue on `Buckwheet/warlock3` before creating a new one.

## 2. Branching Model (Dual-Track: Feature vs Release)
- **`main`** — active feature integration branch. New features land here via PR and do **not** go out to players until a release branch is cut.
- **`release/vX.Y.Z[-beta.N]`** — frozen release branch for the current published version. Only emergency bug fixes and regressions land here.
- **Working branches** — short-lived branches named:
  - `feat/<topic>` (branched from `origin/main`, PR into `main`)
  - `fix/<issue>-<short>` (branched from `origin/main`, PR into `main`)
  - `hotfix/<issue>-<short>` (branched from `origin/release/vX.Y.Z[-beta.N]`, PR into that `release/...` branch)
- Never push directly to `main` or `release/*`.

## 3. Emergency Patch (Hotfix) Workflow
1. Branch `hotfix/<issue>-<short>` from `origin/release/vX.Y.Z[-beta.N]`.
2. Make the minimal fix (no unrelated feature work).
3. Run LOQ CI: `bash "/d/Code Projects/loq-ci/ci.sh"` (must pass build, tests, and `ktlint`).
4. Open a PR into `release/vX.Y.Z[-beta.N]`.
5. Wait for **all GitHub CI checks to pass green**, then merge.
6. Tag the new patch version (e.g. `v3.2.0-beta.23`) on the merged `release/...` commit.
7. Immediately reconcile back to `main` by cherry-picking the fix commit(s) onto a branch from `origin/main` and merging via PR (with CI green).

## 4. Feature Workflow
1. Branch `feat/<topic>` from `origin/main`.
2. Run LOQ CI (`bash "/d/Code Projects/loq-ci/ci.sh"`).
3. Open a PR into `main` (never into `release/*`).
4. Wait for **all GitHub CI checks to pass green**, then merge.
5. Delete the merged feature branch.

## 5. Tagging & Releases
- Every shipped build gets a unique semantic-version tag (`vX.Y.Z` or `vX.Y.Z-beta.N`) on the exact `release/*` commit that passed CI.
- Never move, delete, or force-push an existing release tag.
- Releases are cut only from `release/*` branches, never directly from uncommitted/untagged `main` snapshots.

## 6. CI & Merge Gate
- Local Gradle builds are blocked by `loq-only.gradle`; build and test on the LOQ via `bash "/d/Code Projects/loq-ci/ci.sh"`.
- **All CI checks must pass clean before merge** — no merging with failing, red, or skipped required checks (`:compose:ktlint*`, `:compose:jvmTest`, `:desktopApp:test`, GitHub Actions `CI`, and `Perf & Privacy Contract`).
- Flaky tests are treated as blockers until fixed or explicitly waived by the owner.

## 7. Definition of Done
- Issue on `Buckwheet/warlock3` linked (`Fixes #<id>`).
- Minimal scoped commit(s) on the right track (`main` for features, `release/*` for hotfixes).
- LOQ CI and GitHub Actions CI are green.
- PR merged and, for hotfixes, cherry-picked onto `main` and tagged on `release/*`.
