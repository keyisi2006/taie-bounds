SHELL := /bin/bash
GRADLE_FLAGS ?= --max-workers=4 --no-daemon
JAR := Tai-e/build/tai-e-all-0.5.5-SNAPSHOT.jar
MODE ?= full
INTER ?= true
K ?= 3
CLOSED_WORLD ?= false
ENTRY ?= auto
MAX_CONTEXTS ?= 4096
CLASSES ?= build/examples
INPUT ?= BoundsDesign
INTER_INPUT := InterCases,Picker,First,Last,Base,PastEnd,PossiblyNative,NativeVersion
REPORT ?= build/bounds.tsv

.PHONY: build examples demo inter-demo analyze test regression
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

analyze:
	java -jar "$(JAR)" -cp "$(CLASSES)" --input-classes "$(INPUT)" -a "bounds=mode:$(MODE);inter:$(INTER);k:$(K);closed-world:$(CLOSED_WORLD);entry:$(ENTRY);max-contexts:$(MAX_CONTEXTS)" --output "$(REPORT)"

test: build
	$(MAKE) regression

regression: examples
	bash tests/regression.sh "$(JAR)" "$(INTER_INPUT)"
