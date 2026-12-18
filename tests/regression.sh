#!/usr/bin/env bash
set -euo pipefail

jar=$1
mkdir -p build/reports build/checks
javac --release 17 -encoding UTF-8 -proc:none -cp "build/examples:$jar" -d build/checks tests/*.java
for mode in interval octagon scales no-stride full; do
    java -jar "$jar" -cp build/examples --input-classes BoundsDesign,EdgeCases \
        -a "bounds=mode:$mode" --output "build/reports/$mode.tsv" > "build/reports/$mode.log"
    grep '^bounds ' "build/reports/$mode.log"
done
java -ea -cp "build/examples:build/checks:$jar" Regression build/reports
