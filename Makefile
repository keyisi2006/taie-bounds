SHELL := /bin/bash
GRADLE_FLAGS ?= --max-workers=4 --no-daemon
JAR := Tai-e/build/tai-e-all-0.5.5-SNAPSHOT.jar
MODE ?= full
INTER ?= true
FIELDS ?= true
SMT ?= true
SMT_LOOPS ?= 64
SMT_DEPTH ?= 12
SMT_STEPS ?= 20000
SMT_TIMEOUT_MS ?= 3000
SMT_VERIFY ?= false
SMT_NATIVE ?= $(dir $(JAR))smt-native
K ?= 3
CLOSED_WORLD ?= false
ENTRY ?= auto
MAX_CONTEXTS ?= 4096
CLASSES ?= build/examples
INPUT ?= BoundsDesign
POINTER_INPUT := PointerCases,A,Holder,IntQueue,SlotPicker,EndPicker
FIELD_INPUT := FieldCases,IntQueue,InitChecks,OnCall,OnRead,OnNew
INTER_INPUT := InterCases,Picker,First,Last,Base,PastEnd,PossiblyNative,NativeVersion
REPORT ?= build/bounds.tsv

.PHONY: build examples demo inter-demo field-demo pointer-demo smt-demo verify analyze benchmark test regression
build:
	bash scripts/build.sh $(GRADLE_FLAGS)

examples:
	mkdir -p build/examples
	javac --release 17 -encoding UTF-8 -g -d build/examples examples/*.java

demo: build examples
	$(MAKE) analyze
	cat "$(REPORT)"

inter-demo: REPORT := build/inter.tsv
inter-demo: build examples
	$(MAKE) analyze INPUT="$(INTER_INPUT)" REPORT="$(REPORT)"
	cat "$(REPORT)"

field-demo: REPORT := build/fields.tsv
field-demo: build examples
	$(MAKE) analyze INPUT="$(FIELD_INPUT)" REPORT="$(REPORT)"
	cat "$(REPORT:.tsv=).contexts.tsv"

pointer-demo: REPORT := build/pointer.tsv
pointer-demo: build examples
	$(MAKE) analyze INPUT="$(POINTER_INPUT)" ENTRY=PointerCases.viaField REPORT="$(REPORT)"
	cat "$(REPORT:.tsv=).contexts.tsv"

smt-demo: REPORT := build/smt.tsv
smt-demo: build examples
	$(MAKE) analyze INPUT=BoundsDesign SMT=true SMT_VERIFY=true REPORT="$(REPORT)"
	cat "$(REPORT)"
	cat "$(REPORT:.tsv=).witnesses.tsv"

verify:
	java -cp "$(JAR)" bounds.WitnessReplay "$(CLASSES)" "$(REPORT:.tsv=).witnesses.tsv"

analyze:
	java -Djava.library.path="$(SMT_NATIVE)" -jar "$(JAR)" -cp "$(CLASSES)" --input-classes "$(INPUT)" \
		-a "bounds=mode:$(MODE);inter:$(INTER);fields:$(FIELDS);k:$(K);closed-world:$(CLOSED_WORLD);entry:$(ENTRY);max-contexts:$(MAX_CONTEXTS);smt:$(SMT);smt-loops:$(SMT_LOOPS);smt-depth:$(SMT_DEPTH);smt-steps:$(SMT_STEPS);smt-timeout-ms:$(SMT_TIMEOUT_MS);smt-verify:$(SMT_VERIFY)" \
		--output "$(REPORT)"

benchmark: build examples
	bash scripts/benchmark.sh "$(JAR)" "$(INTER_INPUT)" "$(FIELD_INPUT)" "$(POINTER_INPUT)"

test: build
	$(MAKE) regression

regression: examples
	bash tests/regression.sh "$(JAR)" "$(INTER_INPUT)" "$(FIELD_INPUT)" "$(POINTER_INPUT)"
