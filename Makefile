SHELL := /bin/bash
GRADLE_FLAGS ?= --max-workers=4 --no-daemon
JAR := Tai-e/build/tai-e-all-0.5.5-SNAPSHOT.jar
MODE ?= full
INTER ?= true
FIELDS ?= true
K ?= 3
CLOSED_WORLD ?= false
ENTRY ?= auto
MAX_CONTEXTS ?= 4096
CLASSES ?= build/examples
INPUT ?= BoundsDesign
FIELD_INPUT := FieldCases,IntQueue,InitChecks,OnCall,OnRead,OnNew
INTER_INPUT := InterCases,Picker,First,Last,Base,PastEnd,PossiblyNative,NativeVersion
REPORT ?= build/bounds.tsv

.PHONY: build examples demo inter-demo field-demo analyze test regression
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

analyze:
	java -jar "$(JAR)" -cp "$(CLASSES)" --input-classes "$(INPUT)" -a "bounds=mode:$(MODE);inter:$(INTER);fields:$(FIELDS);k:$(K);closed-world:$(CLOSED_WORLD);entry:$(ENTRY);max-contexts:$(MAX_CONTEXTS)" --output "$(REPORT)"

test: build
	$(MAKE) regression

regression: examples
	bash tests/regression.sh "$(JAR)" "$(INTER_INPUT)" "$(FIELD_INPUT)"
