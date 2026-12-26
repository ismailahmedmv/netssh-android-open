#!/bin/bash
# Android Lint on the release build (accessibility, API-level and crash-prone checks are errors; see app/build.gradle.kts).
#   scripts/lint.sh
# Needs the Android SDK (ANDROID_HOME).
# app/lint-baseline.xml lists the known issues. To make it again, delete it, run this twice and commit the new file.
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home 2>/dev/null || true)}
if ./gradlew -q :app:lintRelease > build-lint.log 2>&1; then
  echo "== Android Lint: no new issues (report: app/build/reports/lint-results-release.html)"
else
  grep -E "^\S+\.(kt|xml):[0-9]+: Error|errors?, [0-9]+ warnings?|baseline" build-lint.log | head -40 || tail -30 build-lint.log
  echo "FAILED: Android Lint. Report: app/build/reports/lint-results-release.html, log: build-lint.log"
  exit 1
fi
