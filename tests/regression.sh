#!/usr/bin/env bash
set -euo pipefail

jar=$1
mkdir -p build/reports build/checks
javac --release 17 -encoding UTF-8 -proc:none -cp "build/examples:$jar" -d build/checks tests/*.java
# Preserve the independent precision assertions for the two abstract stages.
for mode in interval octagon scales no-stride full; do
    java -jar "$jar" -cp build/examples --input-classes BoundsDesign,EdgeCases \
        -a "bounds=mode:$mode;smt:false" --output "build/reports/$mode.tsv" > "build/reports/$mode.log"
    grep '^bounds ' "build/reports/$mode.log"
done
java -ea -cp "build/examples:build/checks:$jar" Regression build/reports

# All modes above use the default interprocedural solver. Also retain the old baseline.
report() {
    local name=$1 input=$2 options=$3
    java -jar "$jar" -cp build/examples --input-classes "$input" \
        -a "bounds=$options;smt:false" --output "build/reports/$name.tsv" > "build/reports/$name.log"
    grep '^bounds ' "build/reports/$name.log"
}
report division DivisionCases 'mode:full'
java -ea -cp "build/examples:build/checks:$jar" DivisionRegression build/reports

report loops-full LoopCases 'mode:full'
report loops-octagon LoopCases 'mode:octagon'
report loops-intra LoopCases 'inter:false'
java -ea -cp "build/examples:build/checks:$jar" LoopRegression build/reports

report source-map 'SourceCases,SourceCases$Nested' 'entry:all'
java -ea -cp "build/examples:build/checks:$jar" bounds.SourceRegression build/reports
report java-cases 'JavaCases,JavaCases$Color,JavaCases$1,JavaCases$Other' 'entry:all'
# An enum from the default compiler classpath is absent from the target classes.
cat >build/EnumCli.java <<'EOF'
import pascal.taie.ir.exp.ArithmeticExp.Op;
public class EnumCli {
    public static void main(String[] args) {
        int[] counts = new int[Op.values().length];
        counts[Op.ADD.ordinal()] = 1;
    }
}
EOF
./jbounds build/EnumCli.java --no-smt --no-terminal --tsv build/reports/enum-cli.tsv
java -ea -DjavaCases.size=1 -DjavaCases.big=false -cp "build/examples:build/checks:$jar" JavaRegression build/reports

cases=$2
for k in 0 1 2 3; do
    report "inter-k$k" "$cases" "k:$k"
done
report inter-octagon-k2 "$cases" 'mode:octagon;k:2'
report inter-octagon-k3 "$cases" 'mode:octagon;k:3'
report inter-off "$cases" 'inter:false'
report inter-cap "$cases" 'max-contexts:1'
report inter-closed "$cases" 'closed-world:true'
report inter-open InterCases 'k:3'
# More than 48 distinct indices in one method, with disjoint lifetimes.
{
    echo 'class LocalStress { static void sequential(int[] a) {'
    echo '    if (a.length == 0) return;'
    for ((i=1; i<=64; i++)); do
        echo "    int idx$i = a.length - 1; a[idx$i] = $i;"
    done
    echo '    a[0] = 0;'
    echo '} }'
} >build/LocalStress.java
javac --release 17 -g -d build/examples build/LocalStress.java
report pruning PruneCases,PruneReader,LocalStress 'k:3'
report entry-auto EntryCases 'entry:auto'
report entry-all EntryCases 'entry:all'
report entry-other EntryCases 'entry:EntryCases.other'
report entry-multi EntryCases 'entry:EntryCases.main,EntryCases.other,EntryCases.main'
./jbounds examples/EntryCases.java -e EntryCases.main --entry EntryCases.other --no-smt \
    --no-terminal --tsv build/reports/entry-repeat.tsv
cmp build/reports/entry-multi.tsv build/reports/entry-repeat.tsv
if ./jbounds examples/EntryCases.java --entry EntryCases.main,EntryCases.typo --no-smt \
        >build/reports/entry-error.log 2>&1; then
    echo 'Accepted a missing entry' >&2
    exit 1
fi
grep -q 'No application entry for EntryCases.typo' build/reports/entry-error.log
# Re-render an older report in which missing contexts were marked UNREACHABLE.
sed 's/NOT_COVERED/UNREACHABLE/g' build/reports/entry-other.tsv >build/reports/legacy.tsv
./jbounds view build/reports/legacy.tsv --all --terminal --color never \
    --html build/reports/legacy.html >build/reports/legacy.txt
grep -q '1 UNREACHABLE.*1 NOT_COVERED' build/reports/legacy.txt
grep -q '\[NOT_COVERED\] EntryCases.write' build/reports/legacy.txt
grep -q '"notCovered":1' build/reports/legacy.html
grep -q '"unreachable":1' build/reports/legacy.html
java -ea -cp "build/examples:build/checks:$jar" InterRegression build/reports

fields=$3
report fields "$fields" 'k:3'
report fields-off "$fields" 'fields:false'
report fields-octagon "$fields" 'mode:octagon'
report fields-intra "$fields" 'inter:false'
report fields-all "$fields" 'entry:all'
report fields-session "$fields" 'entry:FieldCases.session'
report fields-merged "$fields" 'k:0'
java -ea -cp "build/examples:build/checks:$jar" FieldRegression build/reports

pointers=$4
report pointers "$pointers" 'k:3'
report pointers-client "$pointers" 'entry:PointerCases.viaField'
report pointers-open "$pointers" 'entry:A.push'
report pointers-merged "$pointers" 'k:0'
report pointers-cap "$pointers" 'max-contexts:1'

# Every call to use() receives a different allocation, but each clone needs
# only that queue. The unused queues in noise() require no heap dimensions.
{
    echo 'class ContextStress {'
    echo '    static void use(IntQueue q) { q.data[q.tail] = 1; }'
    for ((i=1; i<=64; i++)); do
        echo "    static void client$i() { IntQueue q = new IntQueue($i); use(q); q.data[0] = 1; }"
    done
    echo '    static void noise() {'
    for ((i=1; i<=64; i++)); do
        echo "        IntQueue q$i = new IntQueue($i); int unused$i = q$i.tail;"
    done
    echo '        IntQueue live = new IntQueue(1); live.data[live.tail] = 1;'
    echo '    }'
    echo '}'
    # The extra frame merges all 64 incoming edges to use even with K=1.
    echo 'class RelayStress {'
    echo '    static void use(IntQueue q) { q.data[q.tail] = 1; }'
    echo '    static void relay(IntQueue q) { use(q); }'
    for ((i=1; i<=64; i++)); do
        echo "    static void client$i() { IntQueue q = new IntQueue($i); q.tail = $((i-1)); relay(q); }"
    done
    echo '}'
    echo 'class MixedCaller { static void run(boolean flag) {'
    echo '    IntQueue a = new IntQueue(1); IntQueue b = new IntQueue(0);'
    echo '    ContextStress.use(flag ? a : b);'
    echo '} }'
} >build/ContextStress.java
javac --release 17 -g -cp build/examples -d build/examples build/ContextStress.java
report pointer-stress ContextStress,IntQueue 'k:3'
report stress-merged ContextStress,IntQueue 'k:0'
report stress-relay RelayStress,IntQueue 'k:1'
report stress-mixed ContextStress,MixedCaller,IntQueue 'k:0'
java -ea -cp "build/examples:build/checks:$jar" PointerRegression build/reports

# The 64 receivers have unknown identities and disjoint field lifetimes.
{
    echo 'class PathStress { static void stress(PathCell[] cells) {'
    echo '    if (cells.length < 64) return;'
    for ((i=0; i<64; i++)); do
        echo "    PathCell c$i = cells[$i]; c$i.i = 0;"
        echo "    int[] a$i = new int[1]; a$i[c$i.i] = 1;"
    done
    echo '} }'
} >build/PathStress.java
javac --release 17 -g -cp build/examples -d build/examples build/PathStress.java
report paths 'PathCases,PathCell,PathStress' 'k:3'
java -ea -cp "build/examples:build/checks:$jar" PathRegression build/reports

for k in 0 1 2 3; do
    report "bindings-k$k" BindingCases,BindingBox "k:$k"
    report "demand-k$k" DemandCases,DemandBox,DemandCell "k:$k"
    report "returns-k$k" ReturnCases,ReturnBox "k:$k"
    report "exceptions-k$k" ExceptionCases,ExBox,ExHolder "k:$k"
    report "null-k$k" NullCases,NullBox "k:$k"
done
java -ea -cp "build/examples:build/checks:$jar" BindingRegression build/reports
java -ea -cp "build/examples:build/checks:$jar" DemandRegression build/reports
java -ea -cp "build/examples:build/checks:$jar" ReturnRegression build/reports
java -ea -cp "build/examples:build/checks:$jar" ExceptionRegression build/reports

# Stage 3: bounded bitvector symbolic execution, completeness and isolated JVM replay.
smt_native="$(dirname "$jar")/smt-native"
smt_report() {
    local name=$1 input=$2 options=$3
    java -Djava.library.path="$smt_native" -jar "$jar" -cp build/examples --input-classes "$input" \
        -a "bounds=$options" --output "build/reports/$name.tsv" > "build/reports/$name.log"
    grep '^bounds ' "build/reports/$name.log"
}
smt_report smt-null NullCases,NullBox 'smt:true;smt-verify:true'
java -ea -cp "build/examples:build/checks:$jar" NullRegression build/reports
smt_report smt-cases SmtCases 'smt:true;smt-verify:true'
# Verify automatic discovery of smt-native next to the JAR without -Djava.library.path.
java -jar "$jar" -cp build/examples --input-classes SmtCases \
    -a 'bounds=smt:true;smt-verify:true' --output build/reports/smt-cases-autoload.tsv > build/reports/smt-cases-autoload.log
grep '^bounds ' build/reports/smt-cases-autoload.log
smt_report smt-cases-tight SmtCases 'smt:true;smt-loops:1;smt-depth:2'
smt_report smt-cases-steps SmtCases 'smt:true;smt-steps:5'
smt_report smt-design BoundsDesign,EdgeCases 'smt:true;smt-verify:true'
smt_report smt-interval BoundsDesign 'mode:interval;smt:true;smt-loops:32;smt-timeout-ms:1500'
# A timeout in one goal must not cancel subsequent goals on the same thread.
smt_report smt-timeouts BoundsDesign 'mode:interval;smt:true;smt-loops:32;smt-timeout-ms:10'
smt_report smt-inter "$cases" 'smt:true;smt-verify:true'
smt_report smt-inter-k0 "$cases" 'k:0;smt:true'
smt_report smt-fields "$fields" 'smt:true;smt-verify:true'
smt_report smt-pointers "$pointers" 'smt:true;smt-verify:true'
smt_report smt-pointers-open "$pointers" 'entry:A.push;smt:true'
java -ea -cp "build/examples:build/checks:$jar" SmtRegression build/reports
java -cp "$jar" bounds.WitnessReplay build/examples build/reports/smt-design.witnesses.tsv
java -cp "$jar" bounds.ReportRenderer \
    --title "Regression Showcase" \
    --suite "Numeric=build/reports/smt-design.tsv" \
    --suite "SmtCases=build/reports/smt-cases.tsv" \
    --suite "InterCases=build/reports/smt-inter.tsv" \
    --suite "FieldCases=build/reports/smt-fields.tsv" \
    --suite "PointerCases=build/reports/smt-pointers.tsv" \
    --sources examples --html build/reports/report.html --terminal --color never > build/reports/report.txt
grep -q 'Integer.MAX_VALUE' build/reports/report.html
grep -q 'SKIPPED:large-array' build/reports/report.html
grep -q 'ERRORS .* UNSAFE (65)' build/reports/report.txt
grep -q 'WARNINGS .* UNKNOWN (5)' build/reports/report.txt

# End-to-end check of ./jbounds on a standalone source directory with Main.java.
rm -rf build/cli-sample
mkdir -p build/cli-sample/demo
cat > build/cli-sample/demo/Helper.java <<'EOF'
package demo;
public class Helper {
    public static int safeRead(int[] a, int i) {
        if (i >= 0 && i < a.length) return a[i];
        return 0;
    }
    public static void badWrite(int[] a) {
        a[a.length] = 9;
    }
}
EOF
cat > build/cli-sample/demo/Main.java <<'EOF'
package demo;
public class Main {
    public static void main(String[] args) {
        int[] data = new int[2];
        Helper.safeRead(data, 1);
        Helper.badWrite(data);
    }
}
EOF
rm -rf output
./jbounds build/cli-sample -m demo.Main --verify --color never -o build/reports/cli-sample.html > build/reports/cli-sample.txt
test ! -e output
! grep -q '\[WorldBuilder\]' build/reports/cli-sample.txt
grep -q '\[UNSAFE\] #1 Helper.badWrite' build/reports/cli-sample.txt
grep -q '\[VERIFIED\]' build/reports/cli-sample.txt
grep -q 'SAFE (1)' build/reports/cli-sample.txt
test -s build/reports/cli-sample.html

bash tests/boundaries.sh "$jar"
