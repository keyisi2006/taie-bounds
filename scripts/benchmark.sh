#!/usr/bin/env bash
set -euo pipefail

jar=$1
smt_native="$(dirname "$jar")/smt-native"
mkdir -p build/bench
javac --release 17 -encoding UTF-8 -proc:none -cp "$jar" -d build/bench scripts/Benchmark.java
run_suite() {
    java -Xms512m -Xmx512m -XX:ActiveProcessorCount=4 -cp "build/bench:$jar" bounds.Benchmark \
        "$1" build/examples "$2" "${WARMUP:-15}" "${SAMPLES:-31}" abstract > "build/bench/$1.log"
    grep '^BENCH ' "build/bench/$1.log"
}
run_smt_suite() {
    java -Xms512m -Xmx512m -XX:ActiveProcessorCount=4 -Djava.library.path="$smt_native" \
        -cp "build/bench:$jar" bounds.Benchmark \
        "$1" build/examples "$2" "${SMT_WARMUP:-2}" "${SMT_SAMPLES:-5}" smt > "build/bench/$1-smt.log"
    grep '^BENCH ' "build/bench/$1-smt.log"
}
run_suite numeric BoundsDesign,EdgeCases
run_suite smt SmtCases
run_suite inter "$2"
run_suite entry EntryCases
run_suite fields "$3"
run_suite pointers "$4"

run_smt_suite numeric BoundsDesign,EdgeCases
run_smt_suite smt SmtCases
run_smt_suite inter "$2"
run_smt_suite entry EntryCases
run_smt_suite fields "$3"
run_smt_suite pointers "$4"
