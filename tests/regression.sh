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

# All modes above use the default interprocedural solver. Also retain the old baseline.
report() {
    local name=$1 input=$2 options=$3
    java -jar "$jar" -cp build/examples --input-classes "$input" \
        -a "bounds=$options" --output "build/reports/$name.tsv" > "build/reports/$name.log"
    grep '^bounds ' "build/reports/$name.log"
}
cases=$2
for k in 0 1 2 3; do
    report "inter-k$k" "$cases" "k:$k"
done
report inter-off "$cases" 'inter:false'
report inter-cap "$cases" 'max-contexts:1'
report inter-closed "$cases" 'closed-world:true'
report inter-open InterCases 'k:3'
report entry-auto EntryCases 'entry:auto'
report entry-all EntryCases 'entry:all'
report entry-other EntryCases 'entry:EntryCases.other'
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
} >build/ContextStress.java
javac --release 17 -g -cp build/examples -d build/examples build/ContextStress.java
report pointer-stress ContextStress,IntQueue 'k:3'
report stress-merged ContextStress,IntQueue 'k:0'
java -ea -cp "build/examples:build/checks:$jar" PointerRegression build/reports
