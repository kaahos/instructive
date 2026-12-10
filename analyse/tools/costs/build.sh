#!/bin/sh
# Builds the tables from llvm-mca outputs already in $WORK (generate.sh's second half).
set -eu
cd "$(dirname "$0")/../../.."
. analyse/tools/costs/cpus.sh
OUT=${OUT:-analyse/src/main/resources/instructive/analyse/costs}
./gradlew -q :analyse:compileJava
rm -rf "$OUT"
inputs=""
for cpu in $AARCH64; do inputs="$inputs $WORK/aarch64-$cpu.tsv"; done
for cpu in $X86; do inputs="$inputs $WORK/x86_64-$cpu.tsv"; done
MCA=${MCA:-/opt/homebrew/opt/llvm/bin/llvm-mca}
LLVM_VERSION=$("$MCA" --version | sed -n 's/.*LLVM version \([^ ]*\).*/\1/p' | head -1)
export LLVM_VERSION
# shellcheck disable=SC2086
java -Xmx2g -cp analyse/build/classes/java/main:disassemble/build/classes/java/main:disassemble/build/resources/main analyse/tools/costs/BuildTables.java "$OUT" $inputs
