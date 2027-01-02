#!/usr/bin/env bash
set -euo pipefail

# Nightly / on-demand Compose layout chaos soak runner for LOQ.
# Usage:
#   ./scripts/run_loq_compose_soak.sh [steps] [seed]

STEPS="${1:-1000}"
SEED="${2:-42}"
REPO_DIR="${WARLOCK3_DIR:-$HOME/ci/work/warlock3}"

cd "$REPO_DIR"
export JAVA_HOME="${JAVA_HOME:-$HOME/ci/jdks/21}"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/ci/gradle-real}"

echo "Running Compose layout chaos soak (steps=$STEPS, seed=$SEED) in $REPO_DIR"
./gradlew :compose:jvmTest \
  --tests "*ComposeLayoutChaosStressTest*" \
  -Dwarlock.stress.steps="$STEPS" \
  -Dwarlock.stress.seed="$SEED" \
  --no-daemon
