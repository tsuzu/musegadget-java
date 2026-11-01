#!/bin/sh
# Build and (optionally) test the pure-JDK Java port of the Muse Gadgets
# minimal client. No external dependencies; JDK 21 only.
#
# Usage:
#   ./build.sh          compile main sources into out/
#   ./build.sh test     compile main + test sources and run the test runner
set -eu
cd "$(dirname "$0")"

JAVAC="${JAVAC:-javac}"
JAVA="${JAVA:-java}"

mkdir -p out
find src -name '*.java' > out/sources.txt
"$JAVAC" -d out @out/sources.txt
echo "build OK (main sources -> out/)"

if [ "${1:-}" = "test" ]; then
    find tests -name '*.java' > out/test-sources.txt
    "$JAVAC" -cp out -d out @out/test-sources.txt
    "$JAVA" -cp out musegadget.tests.TestRunner
fi
