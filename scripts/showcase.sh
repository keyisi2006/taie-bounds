#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out=build/showcase
mkdir -p "$out"
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT

# Never let the test driver or a stale class become an application root.
javac --release 17 -g -encoding UTF-8 -d "$stage/library" showcase/src/*.java
cp -r "$stage/library" "$stage/session"
javac --release 17 -g -encoding UTF-8 -cp "$stage/session" -d "$stage/session" showcase/app/*.java
javac --release 17 -g -encoding UTF-8 -cp "$stage/session" -d "$stage/tests" showcase/tests/*.java
java -ea -cp "$stage/session:$stage/tests" WorkloadTests

analyze() {
    local config=$1 classes=$2
    shift 2
    printf 'Running %s ...\n' "$config"
    ./jbounds "$stage/$classes" --sources showcase/src -v --no-terminal \
        --tsv "$out/$config.tsv" "$@" > "$out/$config.log" 2>&1 || {
        tail -30 "$out/$config.log" >&2
        exit 1
    }
}

# Independently vary the domain, interprocedural analysis and field semantics.
analyze interval library --mode interval --no-smt
analyze octagon library --mode octagon --no-smt
analyze no-stride library --mode no-stride --no-smt
analyze intra library --no-inter --no-smt
analyze no-fields library --no-fields --no-smt
analyze k0 library -k 0 --no-smt
analyze k1 library -k 1 --no-smt
analyze full library -k 3 --no-smt
analyze smt library -k 3 --smt-steps 3000 --smt-loops 48 --verify \
    --title "Audio, journal and indexed tiles" -o "$out/report.html"

# Different source set and a single root. Keep its counts separate.
analyze session session --sources showcase/app -e LoopStation.export --no-smt \
    --title "LoopStation.export" -o "$out/session.html"
java -ea -cp "$stage/tests" ShowcaseCheck "$out"
printf 'Reports: %s/report.html and %s/session.html\n' "$out" "$out"
