SHELL := /bin/bash
GRADLE_FLAGS ?= --max-workers=4 --no-daemon
JAR := Tai-e/build/tai-e-all-0.5.5-SNAPSHOT.jar
MODE ?= full
CLASSES ?= build/examples
INPUT ?= BoundsDesign
REPORT ?= build/bounds.tsv

.PHONY: build examples demo analyze test regression
build:
	bash scripts/build.sh $(GRADLE_FLAGS)

examples:
	mkdir -p build/examples
	javac --release 17 -encoding UTF-8 -g -d build/examples examples/*.java

demo: build examples
	$(MAKE) analyze
	cat "$(REPORT)"

analyze:
	java -jar "$(JAR)" -cp "$(CLASSES)" --input-classes "$(INPUT)" -a "bounds=mode:$(MODE)" --output "$(REPORT)"

test: build
	$(MAKE) regression

regression: examples
	bash tests/regression.sh "$(JAR)"
