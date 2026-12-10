#!/bin/sh
# Regenerates analyse's instruction cost tables from llvm-mca (see README.md).
# Runs one llvm-mca at a time, deliberately: parallel runs have exhausted the memory of
# the machine generating them.
set -eu
cd "$(dirname "$0")/../../.."
WORK=${WORK:-$(mktemp -d)}
VECTORS=disassemble/src/test/resources/instructive/disassemble
LISTINGS=analyse/src/test/resources/instructive/analyse
. analyse/tools/costs/cpus.sh

for cpu in $AARCH64; do
  python3 analyse/tools/costs/mca.py aarch64 "$cpu" "$WORK/aarch64-$cpu.tsv" \
    "$VECTORS/aarch64/llvm-vectors.tsv" "$LISTINGS"/*.tsv "$LISTINGS"/sve/*.tsv
done
for cpu in $X86; do
  python3 analyse/tools/costs/mca.py x86_64 "$cpu" "$WORK/x86_64-$cpu.tsv" \
    "$VECTORS/x86/llvm-vectors.tsv" "$LISTINGS"/x86/*.tsv
done

WORK=$WORK analyse/tools/costs/build.sh
