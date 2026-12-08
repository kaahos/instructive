#!/bin/sh
# Builds the tables from llvm-mca outputs already in $WORK (generate.sh's second half).
set -eu
cd "$(dirname "$0")/../../.."
. analyse/tools/costs/cpus.sh
OUT=analyse/src/main/resources/instructive/analyse/costs
./gradlew -q :analyse:compileJava
rm -rf "$OUT"
inputs=""
for cpu in $AARCH64; do inputs="$inputs $WORK/aarch64-$cpu.tsv"; done
for cpu in $X86; do inputs="$inputs $WORK/x86_64-$cpu.tsv"; done
# shellcheck disable=SC2086
java -cp analyse/build/classes/java/main analyse/tools/costs/BuildTables.java "$OUT" $inputs
