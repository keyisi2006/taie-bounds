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
