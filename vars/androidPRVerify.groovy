#!/usr/bin/env groovy

/** How long one UI flows run of a module may take before it counts as hung. */
@groovy.transform.Field
final int UI_FLOWS_ATTEMPT_MINUTES = 20

/** Runs per module: the first, plus one more after a hang. */
@groovy.transform.Field
final int UI_FLOWS_ATTEMPTS = 2

/**
 * Shared PR-verify pipeline for endios Android repos.
 *
 * Replaces the CircleCI `*_pr_verify` workflow: ktlint + detekt on the Kotlin
 * changeset (vs the PR base branch), Android lint, and unit tests. Each check
 * reports an independent `ci/jenkins: <check>` GitHub commit status.
 *
 * Before any Gradle work, a gitleaks secret scan (`resources/eo-secret-scan.sh`,
 * config `resources/eo-gitleaks.toml`) checks only what the PR adds vs
 * `origin/${CHANGE_TARGET}`. It is non-blocking for now: a finding turns the stage
 * red and posts `ci/jenkins: secret-scan` as failure, but leaves the build result.
 *
 * Usage — repo `Jenkinsfile.prverify`:
 *
 *   @Library('android-ci') _
 *   androidPRVerify()
 *
 * Overridable config (defaults match endiosOneApp-Android):
 *
 *   androidPRVerify(
 *     baseBranch   : 'develop',
 *     ktlintVersion: '0.40.0',
 *     detektVersion: '1.22.0',
 *     detektConfig : 'tooling/.detekt/detekt-config.yml',
 *     detektPlugin : 'tooling/.detekt/detekt-formatting-1.22.0.jar',
 *     lintTask     : 'lintDevelopDebug',
 *     unitTestTask : 'testDevelopDebugUnitTest',
 *     agentLabel   : 'android',
 *     checksLabel  : 'chores',
 *     uiFlows      : [:],
 *   )
 *
 * UI flows (optional). `uiFlows` maps each Gradle test module to its folder in the
 * Widgetizer testing hub, e.g. `uiFlows: ['oneWidgetWeather': 'weather']`. When set:
 *
 *   - A `UI flows` stage runs `:<module>:ciDeviceDebugAndroidTest` on the module's
 *     Gradle-managed device `ciDevice`, publishes the JUnit results and archives the
 *     flow JSON and screenshots as `hub/<folder>/flows/**` (resources/eo-ui-flows-collect.sh).
 *     Widgetizer reads them from the `develop` branch job's last completed build.
 *   - It runs only on `develop` builds, never on PRs: after each merge, and once a week
 *     (Saturday morning, cron), so a Foundation or Android-Config change that reaches widgets
 *     through version.gradle shows up within a week. Weekly, not nightly: the UI flows
 *     emulators share the `android` agents with the Maestro nightly, and running both at
 *     once dropped Maestro's emulator connection (gRPC UNAVAILABLE).
 *     PRs into develop, release and master keep their current duration.
 *   - Non-blocking for now: a failing flow turns the stage red, the build result stays.
 *
 * Branch builds (no PR, e.g. the weekly `develop` build) skip the secret scan, ktlint
 * and detekt: those check only what a PR adds. Lint and unit tests still run.
 * The org folder must discover the `develop` branch for this (docs/android-ci.md).
 *
 * Note: suppressing the native `continuous-integration/jenkins/pr-head` status
 * is a job-level trait (skip-notifications-trait plugin), configured on the
 * Multibranch job — not here. HMAC webhook-secret validation is Jenkins-side too;
 * the bouncer (bouncer.jenkins.endios.one) does not validate payloads.
 */
def call(Map config = [:]) {
    Map cfg = [
        baseBranch   : 'develop',
        ktlintVersion: '0.40.0',
        detektVersion: '1.22.0',
        detektConfig : 'tooling/.detekt/detekt-config.yml',
        detektPlugin : 'tooling/.detekt/detekt-formatting-1.22.0.jar',
        lintTask     : 'lintDevelopDebug',
        unitTestTask : 'testDevelopDebugUnitTest',
        agentLabel   : 'android',
        checksLabel  : 'chores',
        uiFlows      : [:],
    ] + config

    // UI flows run only in the base branch's own job (after a merge and weekly), never on PRs.
    boolean runsUiFlows = cfg.uiFlows && !env.CHANGE_ID && env.BRANCH_NAME == cfg.baseBranch
    // Each test module gets up to UI_FLOWS_ATTEMPTS runs of UI_FLOWS_ATTEMPT_MINUTES on the device.
    int timeoutMinutes = 45 + (runsUiFlows ? UI_FLOWS_ATTEMPTS * UI_FLOWS_ATTEMPT_MINUTES * cfg.uiFlows.size() : 0)
    // Saturday 8-11, after the Maestro nightly (from 2 am, up to 2 h) has ended: their emulators never overlap.
    String weekly = runsUiFlows ? 'H H(8-11) * * 6' : ''
    // Only the UI flows need an emulator, so only those builds take one of the few `android`
    // executors. Every other build (all PRs) runs its checks on `chores`, which keeps the android
    // executors free for Maestro shards and UI tests (ENB-1970). `chores` is the same Mac as
    // Android Worker 2, with the same SDK and JDK.
    String nodeLabel = runsUiFlows ? cfg.agentLabel : cfg.checksLabel

    pipeline {
        agent { label nodeLabel }

        options {
            skipDefaultCheckout()
            disableConcurrentBuilds()
            timeout(time: timeoutMinutes, unit: 'MINUTES')
            // Keep the artifacts of the last 3 builds only: the screenshots are a few MB per build.
            buildDiscarder(logRotator(numToKeepStr: '30', daysToKeepStr: '30', artifactNumToKeepStr: '3'))
        }

        triggers {
            cron(weekly)
        }

        environment {
            ANDROID_HOME     = '/Users/endiosworker/Library/Android/sdk'
            ANDROID_SDK_ROOT = '/Users/endiosworker/Library/Android/sdk'
            JAVA_HOME        = '/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home'
            PATH             = "${JAVA_HOME}/bin:/opt/homebrew/bin:${env.PATH}"
        }

        stages {
            stage('Checkout & Changeset') {
                steps {
                    // skipDefaultCheckout() is on, so check out explicitly (once).
                    checkout scm

                    withCredentials([
                        string(credentialsId: 'MAVEN_USER', variable: 'MAVEN_USER'),
                        string(credentialsId: 'MAVEN_PASS', variable: 'MAVEN_PASS'),
                    ]) {
                        sh '''
                          cat > local.properties << EOF
ENDIOS_DE_HTACCESS_USER=${MAVEN_USER}
ENDIOS_DE_HTACCESS_PASSWORD=${MAVEN_PASS}
EOF
                        '''
                    }

                    script {
                        if (!env.CHANGE_ID) {
                            echo "Branch build of ${env.BRANCH_NAME}: no PR, so the secret scan, ktlint and detekt are skipped."
                            env.KOTLIN_CHANGESET = ''
                            return
                        }

                        // Resolve the Kotlin changeset WITHOUT a network fetch — a raw `git fetch`
                        // in an sh step has no credentials (GIT_ASKPASS is scoped to `checkout scm`).
                        //
                        // The GitHub Branch Source already fetches the PR's target branch into
                        // refs/remotes/origin/<target> (it needs it to build the merge), so we diff
                        // the working tree against it with a three-dot (merge-base) range. This is
                        // robust whether or not Jenkins produced a real merge commit — a branch that
                        // is already up to date with the target yields no merge commit, which the old
                        // merge-parent approach mis-read as "no changes" and skipped linting entirely.
                        // Mirrors CircleCI's resolve_changeset (diff-filter=dr drops deletes/renames).
                        String target = env.CHANGE_TARGET?.trim() ?: cfg.baseBranch
                        String targetRef = "origin/${target}"
                        boolean hasRef = sh(returnStatus: true, script: "git rev-parse --verify --quiet ${targetRef} > /dev/null") == 0
                        if (hasRef) {
                            echo "Resolving changeset vs ${targetRef} (merge-base)"
                            env.KOTLIN_CHANGESET = sh(
                                returnStdout: true,
                                script: "git diff --name-only --diff-filter=dr ${targetRef}...HEAD | grep '\\.kt[s\"]\\?\$' || true"
                            ).trim()
                        } else {
                            // Fail closed, not open: if we can't determine the target ref, lint every
                            // Kotlin file rather than silently skipping and passing a broken PR.
                            echo "WARNING: ${targetRef} not available (CHANGE_TARGET='${env.CHANGE_TARGET}'). " +
                                 "Running ktlint/detekt over ALL Kotlin files as a safe fallback."
                            env.KOTLIN_CHANGESET = sh(
                                returnStdout: true,
                                script: "git ls-files '*.kt' '*.kts' || true"
                            ).trim()
                        }
                        echo "Kotlin changeset:\n${env.KOTLIN_CHANGESET ?: '(none)'}"
                    }
                }
            }

            stage('Secret scan') {
                when { expression { env.CHANGE_ID != null } }
                steps {
                    // Non-blocking: the stage goes red, the build result stays as it is.
                    catchError(buildResult: 'SUCCESS', stageResult: 'FAILURE', catchInterruptions: false) {
                        script {
                            secretScanStatus('pending', 'Scanning this PR for credentials')
                            int rc = 2
                            try {
                                writeFile file: '.eo-gitleaks.toml', text: libraryResource('eo-gitleaks.toml')
                                writeFile file: '.eo-secret-scan.sh', text: libraryResource('eo-secret-scan.sh')
                                // No credentials in scope; exit 0 clean, 1 credentials found, 2 could not run.
                                rc = sh(returnStatus: true, script: '''
                                  bash .eo-secret-scan.sh install . &&
                                    GITLEAKS=./gitleaks bash .eo-secret-scan.sh scan "${CHANGE_TARGET:-}" .eo-gitleaks.toml
                                ''')
                            } finally {
                                if (rc == 0) {
                                    secretScanStatus('success', 'No credentials added by this PR')
                                } else if (rc == 1) {
                                    secretScanStatus('failure', 'This PR adds credentials, see the Jenkins log')
                                } else {
                                    secretScanStatus('error', 'Secret scan could not run, see the Jenkins log')
                                }
                            }
                            if (rc != 0) {
                                error("Secret scan failed (exit ${rc}), see the log above")
                            }
                        }
                    }
                }
            }

            stage('ktlint') {
                when { expression { env.CHANGE_ID != null } }
                steps {
                    githubStatusWrap('ci/jenkins: ktlint') {
                        script {
                            if (!env.KOTLIN_CHANGESET?.trim()) {
                                echo 'No Kotlin changes — skipping ktlint.'
                            } else {
                                sh """
                                  curl -sSLO https://github.com/pinterest/ktlint/releases/download/${cfg.ktlintVersion}/ktlint
                                  chmod a+x ktlint
                                  echo "${env.KOTLIN_CHANGESET}" | xargs ./ktlint --android --relative --disabled_rules=import-ordering --color
                                """
                            }
                        }
                    }
                }
            }

            stage('detekt') {
                when { expression { env.CHANGE_ID != null } }
                steps {
                    githubStatusWrap('ci/jenkins: detekt') {
                        script {
                            if (!env.KOTLIN_CHANGESET?.trim()) {
                                echo 'No Kotlin changes — skipping detekt.'
                            } else {
                                // Build the comma-separated --input in Groovy: shelling `tr '\n' ','`
                                // left a trailing comma, so detekt parsed an empty path and crashed.
                                String input = env.KOTLIN_CHANGESET.readLines().findAll { it?.trim() }.join(',')
                                // --plugins is optional: some repos (e.g. oneDataProvider) run detekt
                                // without the formatting plugin. Omit the flag when detektPlugin is blank.
                                String pluginArg = cfg.detektPlugin ? "--plugins ${cfg.detektPlugin}" : ''
                                sh """
                                  curl -sSLO https://github.com/detekt/detekt/releases/download/v${cfg.detektVersion}/detekt-cli-${cfg.detektVersion}.zip
                                  unzip -o detekt-cli-${cfg.detektVersion}.zip
                                  ./detekt-cli-${cfg.detektVersion}/bin/detekt-cli --config ${cfg.detektConfig} ${pluginArg} --input "${input}"
                                """
                            }
                        }
                    }
                }
            }

            stage('lint') {
                steps {
                    githubStatusWrap('ci/jenkins: lint') {
                        sh "./gradlew ${cfg.lintTask}"
                    }
                }
            }

            stage('tests') {
                steps {
                    githubStatusWrap('ci/jenkins: tests') {
                        sh "./gradlew ${cfg.unitTestTask}"
                    }
                }
            }

            stage('UI flows') {
                when { expression { runsUiFlows } }
                steps {
                    // Non-blocking for now: the stage and the check go red, the build result stays.
                    // catchError wraps the check, so the check still sees the failure.
                    catchError(buildResult: 'SUCCESS', stageResult: 'FAILURE', catchInterruptions: false) {
                        githubStatusWrap('ci/jenkins: ui-flows') {
                            script {
                                runUiFlows(cfg.uiFlows as Map)
                            }
                        }
                    }
                }
            }
        }

        post {
            always {
                // Also drops the secret scan's info/attributes line if an aborted scan left it.
                sh '''
                    rm -rf hub .eo-ui-flows-collect.sh local.properties ktlint detekt-cli-*.zip detekt-cli-*/ gitleaks gitleaks_*.tar.gz .eo-gitleaks.toml .eo-secret-scan.sh .eo-secret-scan.sha
                    f=$(git rev-parse --git-path info/attributes 2>/dev/null) && [ -f "$f" ] && sed -i '' '/^[*] !diff$/d' "$f" || true
                '''
            }
        }
    }
}

/**
 * Runs each UI test module on its Gradle-managed device `ciDevice` and archives the
 * flows for the Widgetizer testing hub as `hub/<folder>/flows/**`. A failing module
 * does not stop the next one; the step fails at the end if any module failed.
 *
 * A run that is still going after UI_FLOWS_ATTEMPT_MINUTES is taken as a hung emulator
 * (a normal run takes 3 to 15 minutes): it is stopped and run once more. A run that ends
 * with failing tests is not repeated. The Gradle output of each stopped or failed run is
 * archived as `ui-flows-logs/<folder>-<attempt>.log`.
 */
void runUiFlows(Map modules) {
    writeFile file: '.eo-ui-flows-collect.sh', text: libraryResource('eo-ui-flows-collect.sh')
    sh 'rm -rf hub ui-flows-logs'
    List<String> failed = []
    // Iterate a sorted key list, not the map: CPS breaks Map.sort(Closure) and map iteration.
    List<String> names = sortedKeys(modules)
    for (String module : names) {
        String folder = modules[module].toString()
        String output = "${module}/build/outputs/managed_device_android_test_additional_output/debug/ciDevice"
        stage(folder) {
            int rc = 1
            for (int attempt = 1; attempt <= UI_FLOWS_ATTEMPTS; attempt++) {
                String log = "ui-flows-logs/${folder}-${attempt}.log"
                // A stopped run leaves partial outputs; the next run starts from none.
                sh "rm -rf '${output}' && mkdir -p ui-flows-logs"
                boolean hung = false
                try {
                    timeout(time: UI_FLOWS_ATTEMPT_MINUTES, unit: 'MINUTES') {
                        // --no-daemon: Gradle and the emulator it starts belong to this step, so a
                        // stopped run takes its emulator with it instead of leaving it in a daemon.
                        rc = sh(returnStatus: true, script: """
                          ./gradlew --no-daemon --info --stacktrace ':${module}:ciDeviceDebugAndroidTest' \\
                            -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect \\
                            -Pandroid.experimental.testOptions.managedDevices.emulator.showKernelLogging=true \\
                            > '${log}' 2>&1
                        """)
                    }
                } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
                    // Only this run's time limit is caught. A user abort or the build timeout still stops the build.
                    if (!exceededTimeout(e)) {
                        throw e
                    }
                    hung = true
                    rc = 1
                }
                // The full output is in the log; the console gets its end.
                sh(returnStatus: true, script: "tail -n 80 '${log}'")
                if (rc == 0) {
                    sh "rm -f '${log}'"
                }
                if (!hung) {
                    break
                }
                echo(attempt < UI_FLOWS_ATTEMPTS
                    ? "UI flows: ${module} still running after ${UI_FLOWS_ATTEMPT_MINUTES} minutes, running it once more"
                    : "UI flows: ${module} still running after ${UI_FLOWS_ATTEMPT_MINUTES} minutes again, continuing with the next module")
            }
            junit testResults: "${module}/build/outputs/androidTest-results/managedDevice/debug/ciDevice/*.xml",
                allowEmptyResults: true, skipMarkingBuildUnstable: true
            int collected = sh(returnStatus: true, script: "bash .eo-ui-flows-collect.sh '${output}' hub '${folder}'")
            if (rc != 0 || collected != 0) {
                failed << folder
            }
        }
    }
    archiveArtifacts artifacts: 'hub/**, ui-flows-logs/**', allowEmptyArchive: true
    if (failed) {
        error("UI flows failed for: ${failed.join(', ')}")
    }
}

/** True when `e` comes from a `timeout` step that ran out, not from a user abort. */
@NonCPS
static boolean exceededTimeout(org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
    return e.causes.any { it instanceof org.jenkinsci.plugins.workflow.steps.TimeoutStepExecution.ExceededTimeout }
}

@NonCPS
static List<String> sortedKeys(Map map) {
    return map.keySet().collect { it.toString() }.sort()
}

/**
 * Posts the `ci/jenkins: secret-scan` commit status on the PR head through
 * `eo-secret-scan.sh post-status`. Best-effort: any failure only logs a warning.
 */
void secretScanStatus(String state, String description) {
    String context = 'ci/jenkins: secret-scan'
    try {
        String slug = githubSlug(env.CHANGE_URL)
        if (!slug) {
            echo "WARNING: ${context} status '${state}' not posted: no GitHub PR URL (CHANGE_URL='${env.CHANGE_URL}')"
            return
        }
        writeFile file: '.eo-secret-scan.sh', text: libraryResource('eo-secret-scan.sh')
        withEnv(["EO_STATUS_REPO=${slug}", "EO_STATUS_STATE=${state}", "EO_STATUS_DESCRIPTION=${description}",
                 "EO_STATUS_TARGET_URL=${env.BUILD_URL}console"]) {
            withCredentials([string(credentialsId: 'GITHUB_TOKEN_ENDIOSONEGITHUB', variable: 'GH_TOKEN')]) {
                // Token on the script's stdin, never in argv.
                sh '''
                  set +x
                  printf '%s\\n' "$GH_TOKEN" | bash .eo-secret-scan.sh post-status "$EO_STATUS_STATE" "$EO_STATUS_DESCRIPTION"
                '''
            }
        }
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
        throw e
    } catch (Throwable t) {
        echo "WARNING: ${context} status '${state}' not posted: ${t.message}"
    }
}

@NonCPS
static String githubSlug(String changeUrl) {
    def m = (changeUrl ?: '') =~ /github\.com\/([^\/]+\/[^\/]+)\/pull\//
    return m.find() ? m.group(1) : null
}
