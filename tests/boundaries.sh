#!/usr/bin/env bash
set -euo pipefail

jar=$1
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work"/{complete,input,checks,replay,tmp}
javac --release 17 -proc:none -g -d "$work/complete" tests/boundary/Programs.java
# Omit dependencies from the analysis, without adding them to the worker classpath.
for f in "$work"/complete/*.class; do
    case "${f##*/}" in Missing.class|MissingException.class) continue ;; esac
    cp "$f" "$work/input/"
done
javac --release 17 -proc:none -cp "$jar" -d "$work/checks" tests/boundary/BoundaryChecks.java
check=(java -ea -cp "$jar:$work/checks" bounds.BoundaryChecks)
"${check[@]}" generate "$work/input"
./jbounds "$work/input" --closed-world --no-smt --no-terminal --tsv "$work/abstract.tsv"
./jbounds "$work/input" --closed-world --no-terminal --tsv "$work/refined.tsv"

cat >"$work/ReplayCase.java" <<'EOF'
class ReplayCase {
    static void slow() throws Exception { Thread.sleep(12000); }
    static void fast() { int[] a = new int[0]; a[0] = 1; }
    static byte shorten(int[] large, byte[] small) {
        if (large.length != 256 || small.length < 1) return 0;
        int[] scratch = new int[256];
        scratch[0] = 1;
        return small[small.length];
    }
}
EOF
echo 'class NoLines { static void fail() { int[] a = new int[0]; a[0] = 1; } }' >"$work/NoLines.java"
javac --release 17 -g -d "$work/replay" "$work/ReplayCase.java"
javac --release 17 -g:none -d "$work/replay" "$work/NoLines.java"
"${check[@]}" verify "$work"

# A failing CLI invocation must finish its finally block before exiting.
echo 'class Broken { int value = ; }' >"$work/Broken.java"
check_failure() {
    local rc=0
    java -Djava.io.tmpdir="$work/tmp" -cp "$jar" bounds.BoundsCli "$@" --no-terminal >"$work/cli.log" 2>&1 || rc=$?
    if [[ $rc != 1 ]] || compgen -G "$work/tmp/jbounds-*" >/dev/null; then
        cat "$work/cli.log" >&2
        exit 1
    fi
}
check_failure "$work/Broken.java"
check_failure "$work/replay" --entry NoLines.missing
check_failure "$work/replay" --entry NoLines.fail,ReplayCase.shorten --verify --fail-on-unsafe --tsv "$work/fail.tsv"
grep -q 'SKIPPED:no-line-info' "$work/fail.witnesses.tsv"
# A mandatory 256-element argument and scratch buffer must not pin the other input.
awk -F '\t' '/ReplayCase: byte shorten/ && $9 >= 1 && $9 <= 16 && /VERIFIED/ {ok=1} END {exit !ok}' "$work/fail.witnesses.tsv"
echo 'PASS: compact witnesses and CLI cleanup after compile, analysis and --fail-on-unsafe errors'
