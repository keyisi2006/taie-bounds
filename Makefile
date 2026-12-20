SHELL := /bin/bash
GRADLE_FLAGS ?= --max-workers=4 --no-daemon
JAR := Tai-e/build/tai-e-all-0.5.5-SNAPSHOT.jar
COLOR ?= auto
POINTER_INPUT := PointerCases,A,Holder,IntQueue,SlotPicker,EndPicker
FIELD_INPUT := FieldCases,IntQueue,InitChecks,OnCall,OnRead,OnNew
INTER_INPUT := InterCases,Picker,First,Last,Base,PastEnd,PossiblyNative,NativeVersion

.PHONY: build examples demo smt-demo inter-demo field-demo pointer-demo report benchmark showcase test regression
build:
	@bash scripts/build.sh $(GRADLE_FLAGS)

examples:
	@mkdir -p build/examples
	@javac --release 17 -encoding UTF-8 -g -d build/examples examples/*.java

demo: build
	@./jbounds examples/BoundsDesign.java -o build/bounds.html --tsv build/bounds.tsv --color "$(COLOR)"

smt-demo: build
	@./jbounds examples/BoundsDesign.java --verify -o build/smt.html --tsv build/smt.tsv --color "$(COLOR)"

inter-demo: build
	@./jbounds examples/InterCases.java -o build/inter.html --tsv build/inter.tsv --color "$(COLOR)"

field-demo: build
	@./jbounds examples/FieldCases.java examples/InitChecks.java -o build/fields.html --tsv build/fields.tsv --color "$(COLOR)"

pointer-demo: build examples
	@./jbounds build/examples --classes "$(POINTER_INPUT)" --sources examples \
		--entry PointerCases.viaField -o build/pointer.html --tsv build/pointer.tsv --color "$(COLOR)"

report: build examples
	@mkdir -p build/report-suites
	@./jbounds build/examples --classes BoundsDesign,EdgeCases --sources examples --verify --no-terminal --tsv build/report-suites/numeric.tsv
	@./jbounds build/examples --classes SmtCases --sources examples --verify --no-terminal --tsv build/report-suites/smt.tsv
	@./jbounds build/examples --classes "$(INTER_INPUT)" --sources examples --verify --no-terminal --tsv build/report-suites/inter.tsv
	@./jbounds build/examples --classes "$(FIELD_INPUT)" --sources examples --verify --no-terminal --tsv build/report-suites/fields.tsv
	@./jbounds build/examples --classes "$(POINTER_INPUT)" --sources examples --verify --no-terminal --tsv build/report-suites/pointers.tsv
	@./jbounds view \
		--title "All 5 Suites (Three-Stage + JVM Replay)" \
		--suite "Numeric=build/report-suites/numeric.tsv" \
		--suite "SmtCases=build/report-suites/smt.tsv" \
		--suite "InterCases=build/report-suites/inter.tsv" \
		--suite "FieldCases=build/report-suites/fields.tsv" \
		--suite "PointerCases=build/report-suites/pointers.tsv" \
		--sources examples --html build/report.html --terminal --color "$(COLOR)"

showcase: build
	bash scripts/showcase.sh

benchmark: build examples
	bash scripts/benchmark.sh "$(JAR)" "$(INTER_INPUT)" "$(FIELD_INPUT)" "$(POINTER_INPUT)"

test: build
	$(MAKE) regression

regression: examples
	bash tests/regression.sh "$(JAR)" "$(INTER_INPUT)" "$(FIELD_INPUT)" "$(POINTER_INPUT)"
