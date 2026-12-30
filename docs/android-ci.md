# android-ci — Jenkins shared library

Shared pipeline steps for endios Android CI, hosted in this repo and registered in
Jenkins under the logical name **`android-ci`**. Analogous to the iOS `ios-ci` library
(OP-17160). First consumer: `endiosOneApp-Android` PR-verify (OP-17204).

Jenkins reads `vars/`, `src/`, and `resources/` from the repo root; the rest of
Android-Config (gradle scripts, `version.gradle`, `tooling/`) is ignored by the library.

## Contents

```
vars/
  androidPRVerify.groovy   # PR-verify pipeline (secret scan, ktlint, detekt, lint, unit tests, optional UI flows)
  githubStatusWrap.groovy  # per-check reporter via publishChecks (best-effort)
resources/
  eo-secret-scan.sh        # secret scan: pinned gitleaks install + scan of what the PR adds
  eo-gitleaks.toml         # central gitleaks config and allowlist (repos cannot override it)
  eo-ui-flows-collect.sh   # copies a test module's flows + screenshots into hub/<folder>/flows/
test/secret-scan/run.sh    # local harness for the scan (not loaded by Jenkins)
```

## Secret scan

The `Secret scan` stage runs first, before any Gradle work. It installs gitleaks 8.30.1 from the
release tarball (SHA-256 pinned, macOS arm64/x64) and scans each PR commit plus the PR's net
change vs `origin/${CHANGE_TARGET}`, so credentials already on the target are not reported. Each
finding prints as `path:line rule`; values are always redacted.

- **Non-blocking for now:** a finding turns the stage red but leaves the build result. The stage
  posts its own commit status `ci/jenkins: secret-scan` (credential
  `GITHUB_TOKEN_ENDIOSONEGITHUB`): `failure` for findings, `error` when the scan cannot run (for
  example a missing base branch, which never passes). If the status cannot be posted, the log
  shows a warning and nothing else changes.
- **Exceptions** go only through `resources/eo-gitleaks.toml`. A repo's `.gitleaksignore` and
  inline `gitleaks:allow` comments are ignored. Firebase `google-services.json` API keys are
  allowlisted by path.
- **Run it locally** on a branch: `gitleaks git --redact --config <Android-Config>/resources/eo-gitleaks.toml --log-opts="origin/develop..HEAD" .`
  Never drop `--redact` or add `-v`, which prints the matched line.
- **Timeouts:** the gitleaks download gives up after 120 s (the scan reports `error`) and each
  status post after 20 s (a warning), so a stalled GitHub never aborts the build.
- **Known gaps:**
  - A token added by an evil merge and removed in a later commit is not seen (`--remerge-diff` needs git ≥2.36).
  - gitleaks' default global path allowlist skips files such as `*.svg`, `*.png` and `node_modules/`.
  - UTF-16 text files and other binaries are not scanned (git treats them as binary).
- **Harness:** `test/secret-scan/run.sh` (needs gitleaks 8.30.1 on `PATH` and network for the
  install cases) builds throwaway repos with fake tokens generated at runtime and runs the same
  script the stage runs.

## Consuming it

Repo `Jenkinsfile.prverify`:

```groovy
@Library('android-ci') _
androidPRVerify()
```

Per-repo overrides (widgets/Foundation with different flavors):

```groovy
androidPRVerify(lintTask: 'lint', unitTestTask: 'testDebugUnitTest')
```

## UI flows

A widget opts in with one map: Gradle test module → folder in the Widgetizer testing hub.

```groovy
androidPRVerify(lintTask: 'lintDebug', unitTestTask: 'testDebugUnitTest',
                uiFlows: ['oneWidgetWeather': 'weather'])
```

- The `UI flows` stage runs `:<module>:ciDeviceDebugAndroidTest` on the module's Gradle-managed
  device `ciDevice` (defined in the widget's own `build.gradle`), publishes the JUnit results and
  archives `hub/<folder>/flows/**`: the flow JSON, the screenshots and `index.json`.
- **When:** only in the `develop` job: after each merge, and once a week on Saturday morning
  (cron `H H(8-11) * * 6`, after the Maestro nightly has ended). Never on PRs, so PRs into
  develop, release and master take as long as before. The weekly run catches Foundation and library bumps that reach widgets through
  `version.gradle` without a widget change. It is weekly, not nightly, because the UI flows
  emulators share the `android` agents with the Maestro nightly: running both at once dropped
  Maestro's emulator connection (`io.grpc.StatusRuntimeException: UNAVAILABLE`).
- **Non-blocking for now:** a failing flow turns the stage red and the build result stays.
- **Hung emulator:** a module's run that is still going after 20 minutes (a normal run takes 3 to 15)
  is stopped and run once more, so one hang no longer loses the screenshots. A run that ends with
  failing tests is not repeated. Gradle runs with `--no-daemon`, so a stopped run takes its emulator with it.
- **Logs:** the Gradle output (`--info`, with the emulator's kernel log) of each stopped or failed run
  is archived as `ui-flows-logs/<folder>-<attempt>.log`; the console shows its last 80 lines.
- **Widgetizer** reads
  `job/endios-android-pr-verify/job/<repo>/job/develop/lastCompletedBuild/artifact/hub/<folder>/flows/`.
  Only the last 3 builds keep their artifacts.
- **Branch builds** (no PR) skip the secret scan, ktlint and detekt, which check only what a PR adds.

**Needs the `develop` job.** The org folder discovers PRs only, so there is no `develop` job to
build or to schedule. On `endios-android-pr-verify` → *Configure* → *Behaviors*, add:

- *Discover branches* → *Only branches that are not also filed as PRs*.
- *Filter by name (with wildcards)* → Include `develop`.

A merge to `develop` then builds that job once, and the weekly cron starts after its first build.

## Jenkins setup (one-time, infra)

1. **Register the library** — *Manage Jenkins → System → Global Pipeline Libraries*:
   name `android-ci`, default version `develop` (Android-Config's trunk), SCM = this repo.
   Tick *Allow default version to be overridden* so a repo can test a fix branch via
   `@Library('android-ci@some-branch')` before it merges.
2. **Shared webhook secret** — *Manage Jenkins → System → GitHub → Advanced → Shared secret*
   (a *Secret text* credential). Jenkins validates the webhook HMAC with it; the bouncer does not.

## Per-repo cutover checklist

For each repo (endiosOneApp done; widgets + Foundation to follow):

1. **Add `Jenkinsfile.prverify`** — thin wrapper: `@Library('android-ci') _` + `androidPRVerify(...)`
   (override `lintTask`/`unitTestTask` if the repo has different flavors).
2. **Delete `.circleci/config.yml`** — immediate cutover; a repo runs on exactly one CI.
3. **Create a Multibranch Pipeline job** pointed at `Jenkinsfile.prverify`. Branch-source
   **Behaviors — exactly one:**
   - ✅ *Discover pull requests from origin* → **"Merging the pull request with the current target branch revision"**
   - ❌ **No** *Discover branches*, except `develop` for the UI flows (see "UI flows"). Any other
     branch builds on every push and duplicates the PR builds.
   - ❌ **No** *Discover pull requests from forks* (we take no external forks; its "head" strategy adds a `pr-head` status)
   - This yields a single status context: **`continuous-integration/jenkins/pr-merge`**.
4. **Webhook** — repo → Settings → Webhooks: URL `https://bouncer.jenkins.endios.one/github-webhook/`,
   content type `application/json`, secret = the shared secret above, events **Pushes + Pull requests** only.
5. **Branch protection** (target branch, usually `develop`): remove the `ci/circleci: *` required
   checks, add **`continuous-integration/jenkins/pr-merge`** as required. Keep *Require branches up to date*.

## Gotchas learned in the pilot (OP-17204)

- **Only the PR-verify job may discover PRs.** One webhook fans out to *every* Jenkins job whose
  branch source watches the repo. The `endiosOneApp-Android-Maestro` job discovered PRs and ran a
  full UI-test build on a PR-verify PR. Any other job on the repo (release, uitests, maestro) must
  **not** discover PRs. Nightly/manual jobs: keep branch discovery but add **"Suppress automatic
  SCM triggering"** so pushes don't auto-build (cron + manual still work).
- **Use the merge strategy, and diff against `origin/<target>`** — not the merge commit's parents.
  When a PR branch is already up to date with the target, Jenkins produces **no merge commit**, so a
  parent-based changeset resolves to empty and ktlint/detekt silently **skip** (a bad PR passes).
  `androidPRVerify` diffs `origin/${CHANGE_TARGET}...HEAD` (the branch source already fetches the
  target); if that ref is missing it fails closed by linting all Kotlin files.
- **Don't fetch inside an `sh` step.** `GIT_ASKPASS` credentials are scoped to `checkout scm`; a raw
  `git fetch` has none and dies with `could not read Username` on private repos. The target ref is
  already fetched — just diff against it.
- **`githubNotify` is not installed here; `publishChecks` is.** Status reporting uses `publishChecks`
  and is best-effort (a publish failure logs a warning, never fails the build).
- **Inline per-stage errors need a GitHub App.** With the current **PAT** branch-source credential,
  `publishChecks` logs `No suitable checks publisher found` — only the overall `pr-merge` status
  shows on the PR (details are in the Jenkins console). To render `ci/jenkins: *` checks and
  line-level annotations on the PR, the branch source must authenticate as a **GitHub App**.

## ⚠️ When Android-Config goes private

This library is loaded from Android-Config over SCM. Once the repo is private, Jenkins can no
longer fetch it anonymously — the Global Pipeline Library config **must** be given SCM checkout
credentials (a machine user / deploy key / PAT with read access). Without them, every consuming
job fails at library resolution before any stage runs. Update the library's *Source Code
Management → Credentials* at the same time the repo visibility changes.
