#!/usr/bin/env bash
# Real-build e2e for the sbt-dsl-json plugin: publish the library and the plugin
# locally, then run the sample project through generation, compilation and a
# runtime check that the generated converters are the ones in use.
#
#   SBT=/path/to/sbt ./run-e2e.sh
set -euo pipefail
SBT="${SBT:-sbt}"
cd "$(dirname "$0")/.."

echo "== publishing dsl-json-scala locally =="
(cd scala && "$SBT" -batch publishLocal)

echo "== publishing sbt-dsl-json locally =="
(cd sbt-dsl-json && "$SBT" -batch publishLocal)

echo "== sample: dslJsonGenerate + compile + runtime check =="
cd sbt-dsl-json/e2e-sample
"$SBT" -batch dslJsonGenerate compile "runMain com.example.E2eMain"
