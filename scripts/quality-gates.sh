#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# 质量门禁三件套（ADR-0264 + v7.3.3 M5-P2-06 / D7-2）：严禁静默吞错假绿，任何门禁失败必须返回非零退出码。
echo "== jacoco report =="
mvn -q jacoco:report
echo "== coverage check =="
./scripts/coverage-check.sh
echo "== spotbugs =="
mvn -q spotbugs:spotbugs spotbugs:check -Dspotbugs.effort=Min \
  -Dspotbugs.threshold=High -Dspotbugs.failOnError=true
echo "== dependency analyze =="
mvn -q dependency:analyze -DfailOnWarning=false
echo "quality-gates: done (reports under target/)"
