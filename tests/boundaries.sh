#!/usr/bin/env bash
set -euo pipefail

jar=$1
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work"/{complete,input,checks}
javac --release 17 -proc:none -g -d "$work/complete" tests/boundary/Programs.java
# Omit dependencies from the analysis, without adding them to the worker classpath.
for f in "$work"/complete/*.class; do
    case "${f##*/}" in Missing.class|MissingException.class) continue ;; esac
    cp "$f" "$work/input/"
done
javac --release 17 -proc:none -cp "$jar" -d "$work/checks" tests/boundary/BoundaryChecks.java
check=(java -ea -cp "$jar:$work/checks" bounds.BoundaryChecks)
./jbounds "$work/input" --closed-world --no-smt --no-terminal --tsv "$work/abstract.tsv"
./jbounds "$work/input" --closed-world --no-terminal --tsv "$work/refined.tsv"
"${check[@]}" verify "$work"
