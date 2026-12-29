// Jenkinsfile — multibranch pipeline for arcana-android
// Adapted from legacy android-app-pipeline (single-branch, pollSCM main),
// re-wired for multibranch + PR builds.
//
// Key differences from the legacy XML-embedded script:
//   * `checkout scm` (no hardcoded branch=main)        — supports every branch + every PR
//   * `pollSCM` trigger removed                        — Jenkins multibranch + GitHub webhook drive triggers
//   * `dir("${env.PROJECTS_DIR}/arcana-android")` blocks REMOVED — multibranch uses workspace root
//   * Release AAB/APK + Arch Qube Metrics gated `when { branch 'main' }` — PRs skip release signing/push
//   * SonarQube gets pullrequest.* params on PRs       — PR-decoration in Sonar UI

// Required stages fail the build. Only two steps may fail without that, and
// JenkinsfileTest.kt keeps it so: a safe-qube score below its threshold (a critical finding does
// fail the build), and the metrics upload.

pipeline {
    // agent none at the top on purpose: the executor is taken by the "Android CI" wrapper
    // stage below, i.e. only AFTER the lock 'ci-heavy-build' is acquired. With `agent any`
    // here, a build waiting for the lock sat on one of the two Built-In executors doing
    // nothing (2026-09-15: main #146 idled behind PR-82 while 8 other repos queued).
    agent none

    options {
        // One heavy build at a time on the shared CI host, together with the Rust, Spring Boot
        // and desktop builds. With a lock of its own (ci-android-build) a release bundle ran
        // next to a Rust test build on 2026-12-28 and left the host 2.4 GB of free memory.
        // disableConcurrentBuilds() below is per-branch only.
        // One lock for the whole build and not one per Gradle stage: each stage would wait
        // again, holding an executor and using up the timeout.
        // priority: the queue can hold more than 20 builds of the other repos (default 0). An
        // android build goes next, so it waits for the build that runs now, not for the queue.
        // lock MUST stay BEFORE timeout: declarative nests options in order, so the timeout
        // starts only after the lock is acquired. Waiting holds no executor either: the node
        // is allocated inside the lock (see agent).
        lock(resource: 'ci-heavy-build', priority: 1)
        // Only a backstop for what the limit of the stage "Build" does not cover: the wait for an
        // executor (this build holds the lock meanwhile), the checkout and `post`.
        timeout(time: 12, unit: 'HOURS')
        // PR builds: a newer push aborts the older build (frees executors + locks; Renovate PRs stacked 5 builds 2026-12-09).
        // main / release branches: abortPrevious=false -> queue, never cut a release/sign/push midway.
        disableConcurrentBuilds(abortPrevious: env.CHANGE_ID != null)
        buildDiscarder(logRotator(numToKeepStr: '10'))
        timestamps()
        // Render ANSI colour codes (gradle/fastlane) in the Jenkins console.
        // Needs the AnsiColor plugin. NOTE: raw consoleText still contains the
        // escape codes — log consumers (daily-ci-agent) strip them when parsing.
        ansiColor('xterm')
    }

    parameters {
        // Off by default: Play upload is on-demand, not every main build, because
        // Play rejects a duplicate versionCode — bump app/build.gradle.kts versionCode
        // before running a deploy. Tick this in "Build with Parameters" to upload the
        // freshly-built release AAB to the Play internal track (draft).
        booleanParam(name: 'DEPLOY_PLAY', defaultValue: false,
                     description: 'Upload the release AAB to Google Play internal track (draft). main only.')
    }

    environment {
        PROJECT_NAME = "android-app"
        APP_NAME     = "android-app"
    }

    stages {
      stage("Android CI") {
        // Single executor for the whole build, allocated inside the lock (top-level agent none).
        agent any
        stages {
        // The time limit is on this inner stage because a stage applies its options before it gets its
        // agent: next to `agent`, or in the options at the top, it also counts the wait for a free
        // executor. On 2026-12-28 a build spent two of its three hours waiting like that.
        stage("Build") {
        options { timeout(time: 4, unit: 'HOURS') }
        stages {
        stage("Checkout") {
            steps {
                checkout scm
                sh 'git log -1 --oneline'
                script {
                    echo "Branch: ${env.BRANCH_NAME ?: 'unknown'}"
                    echo "PR: ${env.CHANGE_ID ?: 'no'} (target: ${env.CHANGE_TARGET ?: 'n/a'})"
                }
            }
        }

        stage("Cleanup Old Images") {
            steps {
                sh '''
                    # keep only the previous build image (layer cache); the
                    # registry holds every build-N tag durably
                    docker images --format '{{.Repository}}:{{.Tag}}' \
                        | grep -E "^localhost:5000/arcana/android-app:build-[0-9]+$" \
                        | sed 's/.*:build-//' | sort -rn | tail -n +2 \
                        | sed "s|^|localhost:5000/arcana/android-app:build-|" \
                        | xargs -r docker rmi 2>/dev/null || true
                    # Stop leftover test containers
                    docker compose -f docker-compose.test.yml down \
                        --remove-orphans 2>/dev/null || true
                '''
            }
        }

        stage("Docker Compose Build") {
            // Build under a UNIQUE :build-N tag, then derive :1.0.0 from it via
            // `docker tag`. Exporting the static :1.0.0 directly fails with
            // `image "...android-app:1.0.0": already exists` (#78) — buildkit's
            // containerd image store refuses to re-export an existing tag, and
            // Cleanup Old Images only rotates build-N images so the prior :1.0.0
            // lingers. A unique build-N export never collides; `docker tag` is a
            // metadata reassign that overwrites freely. Mirrors arcana-cloud-rust.
            steps {
                sh "VERSION=build-${BUILD_NUMBER} docker compose -f docker-compose.ci.yml build"
                sh "docker tag localhost:5000/arcana/android-app:build-${BUILD_NUMBER} localhost:5000/arcana/android-app:1.0.0"
            }
        }

        stage("Cleanup Stale Gradle Locks") {
            // Build #21 was killed mid-gradle by a Jenkins agent flap and left
            // /root/.gradle/caches/journal-1/journal-1.lock owned by a dead PID,
            // blocking the next gradle invocation with a "Timeout waiting to lock
            // journal cache" error. All branches and PRs share this volume (its name is fixed in
            // docker-compose.ci.yml). The lock 'ci-heavy-build' is held for the whole build, so no
            // other build uses the volume now and it is safe to wipe stale locks.
            // disableConcurrentBuilds() would not be enough: it is per branch only.
            // Wipe-list rationale (kept here, not inside the sh-c, so embedded
            //   '#' / em-dash / inner quotes don't confuse the shell):
            //   *.lock                  — stale advisory locks from dead PIDs
            //   caches/journal-1        — FileAccessTimeJournal half-write
            //                              (#31 fail: "Could not create service
            //                              of type FileAccessTimeJournal")
            //   caches/transforms-*     — occasional ASM/D8 corruption
            //   caches/*/transforms-*   — same, nested under per-version dirs
            //   daemon/                 — stale daemon registry PIDs
            //   init.d/                 — an old volume can hold the Nexus init script that Gradle 8
            //                              rejects; today's is empty (gradle-nexus-init.gradle)
            // Containers of a build that was killed can still run Gradle on the volume: they go first.
            steps {
                sh '''
                    docker ps -aq --filter volume=arcana-android_gradle-cache | xargs -r docker rm -fv
                    docker run --rm \
                        -v arcana-android_gradle-cache:/cache \
                        alpine:3 \
                        sh -c "find /cache -name '*.lock' -type f -delete 2>/dev/null ; rm -rf /cache/caches/journal-1 /cache/caches/transforms-* /cache/caches/*/transforms-* /cache/daemon /cache/init.d 2>/dev/null ; true"
                    # Also reclaim docker network subnet pool — bridge driver only has
                    # ~30 /16 slots in the default pool. Each multibranch PR build
                    # claims one (NAME_default), and #34 hit "all predefined address
                    # pools have been fully subnetted" on a fresh main build because
                    # closed-PR networks were never reclaimed.
                    # Only networks of this repository (NAME = its workspaces): `network prune` also
                    # hits a network that a build of another repository has just created.
                    docker network ls -q --filter dangling=true --filter name=^android-app-pipeline-mb_ \
                        | xargs -r docker network rm >/dev/null 2>&1 || true
                '''
            }
        }

        stage("Gradle Build") {
            steps {
                sh '''
                    C="android-build-$(printf '%s' "${BRANCH_NAME}-${BUILD_NUMBER}" | tr -c 'A-Za-z0-9_.-' '-')"
                    trap 'docker rm -fv "$C" >/dev/null 2>&1 || true' EXIT
                    trap 'exit 143' TERM INT HUP
                    docker compose -f docker-compose.ci.yml run --rm --name "$C" android-build
                '''
            }
        }

        stage("Unit Tests with Coverage") {
            // Blocking: a failing unit test (non-zero from the test lane) fails the
            // stage. The coverage report is pulled out with `docker cp` (DinD: no
            // bind mount works, see docker-compose android-test note) so SonarQube
            // can import it in the next stage.
            steps {
                sh '''
                    trap 'docker rm -fv arcana-test-build-${BUILD_NUMBER} >/dev/null 2>&1 || true' EXIT
                    trap 'exit 143' TERM INT HUP
                    docker rm -fv arcana-test-build-${BUILD_NUMBER} 2>/dev/null || true
                    # Jenkins runs sh with -e: without set +e a red test run aborted on the next line, so
                    # `exit $TEST_RC` was dead code and the JUnit/JaCoCo reports were never copied out.
                    set +e
                    docker compose -f docker-compose.ci.yml run --name arcana-test-build-${BUILD_NUMBER} android-test
                    TEST_RC=$?
                    set -e
                    mkdir -p app/build/reports app/build/test-results app/build/outputs
                    docker cp arcana-test-build-${BUILD_NUMBER}:/project/app/build/reports/. app/build/reports/ 2>/dev/null || true
                    docker cp arcana-test-build-${BUILD_NUMBER}:/project/app/build/test-results/. app/build/test-results/ 2>/dev/null || true
                    docker cp arcana-test-build-${BUILD_NUMBER}:/project/app/build/outputs/. app/build/outputs/ 2>/dev/null || true
                    docker rm -fv arcana-test-build-${BUILD_NUMBER} 2>/dev/null || true
                    exit $TEST_RC
                '''
            }
            post {
                always {
                    junit testResults: 'app/build/test-results/**/*.xml'
                }
            }
        }

        stage("SonarQube Analysis") {
            // Blocking quality gate. The scanner imports the JaCoCo coverage report
            // pulled out by "Unit Tests with Coverage"; with the coverage.exclusions
            // below (DI/Compose UI/navigation/theme/workers) SonarQube computes ~83.5%
            // overall coverage, above the gate's 80% threshold. The build FAILS if the
            // gate is not OK (coverage drop or new-code rating regression).
            steps {
                withSonarQubeEnv('SonarQube') {
                    // NO sonar.pullrequest.* params: this is SonarQube Community Build,
                    // which rejects them ("Developer Edition or above is required") and
                    // fails the scan — which is why PR analysis was silently broken until
                    // the gate became blocking. Analyze with the plain project key on
                    // every branch and PR; the gate poll below keys off THIS run's
                    // analysisId, so the OK/ERROR verdict is correct per-analysis even
                    // though PR and main analyses share one project.
                    sh """sonar-scanner \
                      -Dsonar.projectKey=android-app \
                      -Dsonar.projectName="Android App" \
                      -Dsonar.sources=. \
                      -Dsonar.exclusions=**/build/**,**/.gradle/**,**/docs/**,**/test/** \
                      -Dsonar.java.binaries=. \
                      -Dsonar.scm.disabled=true \
                      -Dsonar.coverage.jacoco.xmlReportPaths=app/build/reports/coverage/test/debug/report.xml,app/build/reports/coverage/unit/debug/report.xml \
                      -Dsonar.coverage.exclusions=**/di/**,**/navigation/**,**/theme/**,**/ui/components/**,buildSrc/**,**/ui/screens/**,**/nav/**,**/NavGraph*,**/worker/**,**/MainActivity*,**/MyApplication*,**/ConnectivityManagerNetworkMonitor*,**/NavigationAnalyticsObserver*,**/AnalyticsManager*,**/SyncManager*"""
                    // waitForQualityGate() needs a server→Jenkins webhook (not
                    // configured here); instead poll the compute-engine task named in
                    // .scannerwork/report-task.txt, then read the gate status. The
                    // jenkins agent has only curl (no jq), so parse JSON with grep.
                    sh '''
                        set +x
                        set -e
                        # plugin exposes the token as SONAR_AUTH_TOKEN (2.x) or SONAR_TOKEN
                        TOKEN="${SONAR_AUTH_TOKEN:-$SONAR_TOKEN}"
                        RT=.scannerwork/report-task.txt
                        [ -f "$RT" ] || { echo "report-task.txt not found — scanner did not run"; exit 1; }
                        # The token goes to curl through stdin: arguments are visible to other processes
                        sonar() { printf 'user = "%s:"\\n' "$TOKEN" | curl -s -K - "$SONAR_HOST_URL/api/$1"; }
                        CE_TASK_ID=$(grep '^ceTaskId=' "$RT" | cut -d= -f2-)
                        echo "CE task id: $CE_TASK_ID"
                        ANALYSIS_ID=""
                        for i in $(seq 1 60); do
                            RESP=$(sonar "ce/task?id=$CE_TASK_ID")
                            ST=$(echo "$RESP" | grep -o '"status":"[A-Z_]*"' | head -1 | cut -d'"' -f4)
                            echo "  CE status: ${ST:-?} (try $i)"
                            if [ "$ST" = "SUCCESS" ]; then
                                ANALYSIS_ID=$(echo "$RESP" | grep -o '"analysisId":"[^"]*"' | head -1 | cut -d'"' -f4)
                                break
                            elif [ "$ST" = "FAILED" ] || [ "$ST" = "CANCELED" ]; then
                                echo "CE task ended $ST"; exit 1
                            fi
                            sleep 5
                        done
                        [ -n "$ANALYSIS_ID" ] || { echo "CE task did not finish in time"; exit 1; }
                        GATE=$(sonar "qualitygates/project_status?analysisId=$ANALYSIS_ID")
                        GST=$(echo "$GATE" | grep -o '"status":"[A-Z]*"' | head -1 | cut -d'"' -f4)
                        echo "Quality gate: ${GST:-UNKNOWN}"
                        if [ "$GST" != "OK" ]; then
                            echo "--- gate response ---"; echo "$GATE"
                            exit 1
                        fi
                    '''
                }
            }
        }

        stage("Fastlane Lint") {
            // Blocking. Lint only: the unit tests already ran in "Unit Tests with Coverage".
            steps {
                sh '''
                    C="android-lint-$(printf '%s' "${BRANCH_NAME}-${BUILD_NUMBER}" | tr -c 'A-Za-z0-9_.-' '-')"
                    trap 'docker rm -fv "$C" >/dev/null 2>&1 || true' EXIT
                    trap 'exit 143' TERM INT HUP
                    docker compose -f docker-compose.ci.yml run --rm --name "$C" android-fastlane
                '''
            }
        }

        stage("Build Release AAB") {
            // Release signing pulls keystore from credentials — only run on main builds.
            // Blocking: without a signed AAB this build cannot be released.
            when { branch 'main' }
            steps {
                withCredentials([
                    file(credentialsId: 'android-keystore', variable: 'KEYSTORE_FILE'),
                    string(credentialsId: 'android-key-alias', variable: 'KEY_ALIAS'),
                    string(credentialsId: 'android-key-password', variable: 'KEY_PASSWORD'),
                    string(credentialsId: 'android-store-password', variable: 'STORE_PASSWORD')
                ]) {
                    // This compose talks to the HOST docker daemon, so bind-mount source paths
                    // resolve on the host, not in this jenkins container (#42/#43/#49/#50). The
                    // image bakes /project (source + Gemfile + bundle); the signing key goes in
                    // and the signed AAB comes out with `docker cp`.
                    sh '''
                        # Jenkins traces commands and masks a secret only in its original form.
                        # The key goes in as files: not in the log, an argument or `docker inspect`.
                        set +x
                        set -e
                        COMPOSE="docker compose -f docker-compose.ci.yml"
                        KEYS=$(mktemp -d)
                        trap 'rm -rf "${KEYS:?}"; $COMPOSE rm -fsv android-aab >/dev/null 2>&1 || true' EXIT
                        # sh skips the EXIT trap when Jenkins stops the step (abort, timeout): make TERM a normal exit
                        trap 'exit 143' TERM INT HUP
                        printf '%s' "$KEY_ALIAS" > "$KEYS/KEY_ALIAS"
                        printf '%s' "$KEY_PASSWORD" > "$KEYS/KEY_PASSWORD"
                        printf '%s' "$STORE_PASSWORD" > "$KEYS/STORE_PASSWORD"
                        cp "$KEYSTORE_FILE" "$KEYS/keystore.jks"
                        # An aborted build can leave containers behind; there must be exactly one
                        $COMPOSE rm -fsv android-aab
                        $COMPOSE create android-aab
                        CTR=$($COMPOSE ps -aq android-aab)
                        [ "$(echo "$CTR" | wc -w)" -eq 1 ] || { echo "expected one container, got: $CTR"; exit 1; }
                        docker cp "$KEYS/." "$CTR:/tmp/signing"
                        rm -rf "${KEYS:?}"
                        docker start -a "$CTR"
                        mkdir -p app/build/outputs/bundle/release app/build/outputs/mapping/release
                        docker cp "$CTR:/project/app/build/outputs/bundle/release/." app/build/outputs/bundle/release/
                        ls -l app/build/outputs/bundle/release/*.aab
                        # Optional: only needed to read obfuscated crash reports
                        docker cp "$CTR:/project/app/build/outputs/mapping/release/mapping.txt" app/build/outputs/mapping/release/ || true
                    '''
                }
            }
            post {
                success {
                    archiveArtifacts artifacts: 'app/build/outputs/bundle/release/*.aab'
                    archiveArtifacts artifacts: 'app/build/outputs/mapping/release/mapping.txt', allowEmptyArchive: true
                }
            }
        }

        // NOTE: "Build Release APK" (assembleRelease) removed 2026-05-28 — Play only
        // needs the AAB, and assembleRelease was a second ~2h qemu cold build doing the
        // same compile/R8/dex as bundleRelease. Dropping it cuts the pipeline ~2h. The
        // build_release fastlane lane + android-release compose service still exist for
        // manual/local APK builds if ever needed.

        stage("Deploy to Play (internal)") {
            // On-demand (DEPLOY_PLAY param) + main only. Uploads the release AAB built
            // by "Build Release AAB" to the Play internal track as a draft — no rebuild,
            // reuses the workspace AAB. The AAB is already signed with the registered
            // Play upload key (arcana keystore via android-keystore credential); this
            // stage only needs the google-play-key service account to talk to Play.
            // docker create + docker cp (not bind mounts) to dodge the DinD host-path
            // problem (see Build Release AAB note).
            // Blocking: it only runs when somebody asked for the upload.
            when {
                allOf {
                    branch 'main'
                    expression { params.DEPLOY_PLAY }
                }
            }
            steps {
                withCredentials([file(credentialsId: 'google-play-key', variable: 'GP_KEY')]) {
                    sh '''
                        set +x
                        set -e
                        # Also after a failure: the container holds the upload key
                        trap 'docker rm -f arcana-play-deploy-${BUILD_NUMBER} >/dev/null 2>&1 || true' EXIT
                        trap 'exit 143' TERM INT HUP
                        docker rm -f arcana-play-deploy-${BUILD_NUMBER} 2>/dev/null || true
                        docker create --name arcana-play-deploy-${BUILD_NUMBER} \
                            localhost:5000/arcana/android-app:${VERSION:-1.0.0} \
                            bash -c "mkdir -p app/build/outputs/bundle/release && cp /tmp/app-release.aab app/build/outputs/bundle/release/app-release.aab && bundle exec fastlane upload_aab_internal"
                        docker cp app/build/outputs/bundle/release/app-release.aab arcana-play-deploy-${BUILD_NUMBER}:/tmp/app-release.aab
                        docker cp "$GP_KEY" arcana-play-deploy-${BUILD_NUMBER}:/project/fastlane/google-play-key.json
                        docker start -a arcana-play-deploy-${BUILD_NUMBER}
                    '''
                }
            }
        }

        stage("Safe Qube") {
            // safe-qube (jrjohn/arcana-safe-qube): secrets, dependency CVEs, container/IaC config and
            // Arcana rules. BLOCKING MODE (P3): critical = build fails; below threshold only = UNSTABLE;
            // the report is archived either way. Same DinD-safe shape as Architecture Qube below.
            steps {
                withCredentials([usernamePassword(credentialsId: 'github-credentials', usernameVariable: 'SQ_GH_USER', passwordVariable: 'GITHUB_TOKEN')]) {
                script {
                    def sqRc = sh(returnStatus: true, script: """
                        SQ="arcana-safe-qube-\$(printf '%s' "\${BRANCH_NAME}-\${BUILD_NUMBER}" | tr -c 'A-Za-z0-9_.-' '-')"
                        trap 'docker rm -fv "\$SQ" >/dev/null 2>&1 || true' EXIT
                        trap 'exit 143' TERM INT HUP
                        docker rm -fv "\$SQ" 2>/dev/null || true
                        # Pinned in tools/safe-qube.version; NO :latest fallback (an unpinned image would
                        # change the verdict without a commit here).
                        SQ_IMG="arcana.boo/arcana/safe-qube:\$(tr -d '[:space:]' < tools/safe-qube.version)"
                        docker image inspect "\$SQ_IMG" >/dev/null 2>&1 || docker pull -q "\$SQ_IMG" >/dev/null \\
                            || { echo "\$SQ_IMG not pullable — NOT a pass"; exit 1; }
                        docker create --name "\$SQ" -v /src -v /output "\$SQ_IMG" \\
                            scan /src --framework android --ci --format json,markdown,sarif,pr-comment -o /output >/dev/null
                        tar --exclude=./.git --exclude=./target --exclude=./node_modules --exclude=./build \\
                            --exclude=./.gradle --exclude=./coverage --exclude=./.scannerwork \\
                            --exclude=./arch-qube-reports --exclude=./safe-qube-reports \\
                            -C . -cf - . | docker cp - "\$SQ":/src
                        set +e
                        docker start -a "\$SQ"
                        SQ_RC=\$?
                        set -e
                        mkdir -p safe-qube-reports
                        docker cp "\$SQ":/output/. safe-qube-reports/ 2>/dev/null || true
                        # PR builds: one summary comment on the PR (edited on each build). Token via env NAME only.
                        if [ -n "\${CHANGE_ID:-}" ]; then
                            SQ_REPO=\$(printf '%s' "\${CHANGE_URL:-}" | sed -E 's#https://github.com/([^/]+/[^/]+)/pull/.*#\\1#')
                            docker run --rm -e GITHUB_TOKEN --volumes-from "\$SQ" "\$SQ_IMG" \\
                                pr-comment /output/safe-qube-pr-comment.md --repo "\$SQ_REPO" --pr "\$CHANGE_ID" || true
                        fi
                        exit \$SQ_RC
                    """)
                    archiveArtifacts artifacts: 'safe-qube-reports/**', allowEmptyArchive: true
                    // BLOCKING (P3): a critical finding, or a scan that could not run, fails the build;
                    // below threshold without a critical is a warning (UNSTABLE). Exit codes: safe-qube 0.6.0.
                    if (sqRc == 3) {
                        // stage-only warning: a build marked UNSTABLE is reported to GitHub as a FAILED check
                        catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
                            error('safe-qube: below threshold (no critical) — see safe-qube-reports')
                        }
                    } else if (sqRc != 0) {
                        error("safe-qube: critical finding or scan failure (exit ${sqRc}) — see safe-qube-reports")
                    }
                }
                }
            }
        }

        stage("Architecture Qube") {
            // Blocking: arch-qube exits non-zero if the architecture score is below
            // --threshold 90, which fails the stage. DinD-safe like the other stages:
            // bind mounts resolve on the host daemon, so source is copied IN via a tar
            // stream (excluding build/.git noise) and the report is copied OUT, both
            // through anonymous volumes (/src, /output) that exist for the container.
            steps {
                sh '''
                    # Branch in the name: BUILD_NUMBER restarts at 1 on every branch, so two branches building
                    # at once used the same name and one's `docker rm -f` deleted the other's container.
                    AQ="arcana-arch-qube-android-$(printf '%s' "${BRANCH_NAME}-${BUILD_NUMBER}" | tr -c 'A-Za-z0-9_.-' '-')"
                    trap 'docker rm -fv "$AQ" >/dev/null 2>&1 || true' EXIT
                    trap 'exit 143' TERM INT HUP
                    docker rm -fv "$AQ" 2>/dev/null || true
                    # Version pinned in tools/arch-qube.version (shared with tools/arch-check.sh).
                    # ghcr.io first (public, multi-arch), then arcana.boo. NO :latest fallback:
                    # an unpinned image changes the verdict without a commit in this repo.
                    AQ_VER="$(tr -d '[:space:]' < tools/arch-qube.version)"
                    AQ_IMG=""
                    for c in "ghcr.io/jrjohn/arch-qube:$AQ_VER" "arcana.boo/arcana/arch-qube:$AQ_VER"; do
                        if docker image inspect "$c" >/dev/null 2>&1 || docker pull -q "$c" >/dev/null 2>&1; then AQ_IMG="$c"; break; fi
                    done
                    [ -n "$AQ_IMG" ] || { echo "arch-qube $AQ_VER image not pullable from ghcr.io or arcana.boo — NOT a pass"; exit 1; }
                    docker create --name "$AQ" --network devops_default \
                        -v /src -v /output \
                        "$AQ_IMG" \
                        scan /src --framework android --no-ai --ci \
                        --format json,markdown -o /output --threshold 90 || exit 1
                    # Same exclusions as tools/arch-check.sh.
                    tar --exclude=./.git --exclude=./app/build --exclude=./build \
                        --exclude=./.gradle --exclude=./.scannerwork \
                        --exclude=./arch-qube-reports \
                        --exclude=./buildSrc/build --exclude=./buildSrc/.gradle -C . -cf - . \
                        | docker cp - "$AQ":/src || exit 1
                    # Jenkins runs sh with -e: without set +e a failing scan aborts here and the
                    # report that says WHY is never copied out.
                    set +e
                    docker start -a "$AQ"
                    AQ_RC=$?
                    set -e
                    mkdir -p arch-qube-reports
                    docker cp "$AQ":/output/. arch-qube-reports/ 2>/dev/null || true
                    docker rm -fv "$AQ" 2>/dev/null || true
                    exit $AQ_RC
                '''
            }
        }

        stage("Arch Qube Metrics") {
            when { branch 'main' }
            steps {
                catchError(buildResult: 'SUCCESS', stageResult: 'SUCCESS') {
                    sh "bash /data/projects/_scripts/arch-qube-metrics.sh \$(pwd) arcana-android || true"
                }
            }
        }
        }
        }
        }
      // post runs on the stage's executor (its sh steps need a node; top-level has none)
      post {
          success {
              echo "Android build SUCCESS: ${PROJECT_NAME} branch=${env.BRANCH_NAME ?: '?'} pr=${env.CHANGE_ID ?: 'no'}"
              sh '''
                  # self-clean: keep only THIS build's image locally; previous
                  # build-N tags stay pullable from the registry
                  docker images --format '{{.Repository}}:{{.Tag}}' \
                      | grep -E "^localhost:5000/arcana/android-app:build-[0-9]+$" \
                      | grep -v ":build-${BUILD_NUMBER}$" \
                      | xargs -r docker rmi 2>/dev/null || true
              '''
          }
          failure { echo "Android build FAILED: ${PROJECT_NAME} branch=${env.BRANCH_NAME ?: '?'} pr=${env.CHANGE_ID ?: 'no'}" }
          always {
              sh "docker compose -f docker-compose.ci.yml down --remove-orphans || true"
          }
      }
      }
    }
}
