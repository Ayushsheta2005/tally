# Local development. Needs Java 21, PostgreSQL 17 binaries on PATH, and k6 for load tests.
GRADLE ?= ./gradlew
export JAVA_HOME ?= /opt/homebrew/opt/openjdk@21

.PHONY: up down build test test-all run sim load verify clean

up:            ## start the local Postgres on :55440
	./scripts/dev-up.sh
down:
	./scripts/dev-down.sh
build:
	$(GRADLE) build -x test
test:          ## fast suite
	$(GRADLE) test
test-all:      ## everything, including slow property and concurrency tests
	$(GRADLE) test -PincludeSlow -Ptries=500
sim:           ## the fake card processor on :4242
	$(GRADLE) :processor-sim:run --args="4242 1"
run:           ## the API on :8080 (short delays so the demo moves)
	TALLY_AVAILABILITY_DELAY=5s TALLY_PAYOUT_DELAY=5s $(GRADLE) :app:bootRun
verify:        ## re-derive every ledger invariant from the database
	java -jar app/build/libs/tally.jar verify-ledger
load:          ## k6 scenarios (server and sim must be running)
	./loadtest/run.sh
clean:
	$(GRADLE) clean
