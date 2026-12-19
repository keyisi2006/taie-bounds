#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"

gradle_args=("$@")
if [[ ${VERBOSE:-0} != 1 ]]; then
    gradle_args=(-q --warning-mode=none "${gradle_args[@]}")
fi

# Docker Desktop bind mounts are slow for Gradle's thousands of small file operations.
# Stage only source inputs on the container filesystem, keeping the Gradle volume.
if [[ -f /.dockerenv && ${BOUNDS_STAGE:-1} == 1 ]]; then
    stage=$(mktemp -d)
    trap 'rm -rf -- "$stage"' EXIT
    tar --exclude=build --exclude=.gradle --exclude=output -cf - Tai-e src | tar -xf - -C "$stage"
    cd "$stage/Tai-e"
    bash gradlew "${gradle_args[@]}" fatJa
    mkdir -p "$root/Tai-e/build"
    cp build/tai-e-all-*.jar "$root/Tai-e/build/"
    cp -R build/smt-native "$root/Tai-e/build/"
else
    cd Tai-e
    bash gradlew "${gradle_args[@]}" fatJa
fi
if [[ ${VERBOSE:-0} != 1 ]]; then
    echo "Built Tai-e/build/tai-e-all-0.5.5-SNAPSHOT.jar"
fi
