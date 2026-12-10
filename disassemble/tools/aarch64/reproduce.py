"""Usage: reproduce.py VECTORS [UNDECODABLE]

Decodes the words of reference lines again with llvm-objdump and prints every line whose
text differs, then a count. Run it on the test resources to check an LLVM version agrees
with the one that made them before adding vectors made with it."""
import os, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import disassemble, version

expected = {}
for line in open(sys.argv[1]):
    f = line.rstrip("\n").split("\t")
    if len(f) >= 3:
        expected[(int(f[0], 16), int(f[1], 16))] = f[2]
if len(sys.argv) > 2:
    for line in open(sys.argv[2]):
        if line.strip():
            expected[(0, int(line, 16))] = "<invalid>"
got = disassemble(expected)
differences = 0
for (address, word), text in sorted(expected.items(), key=lambda e: e[1]):
    if got[(address, word)] != text:
        differences += 1
        print(f"{address:x}\t{word:08x}\twant [{text}]\tgot [{got[(address, word)]}]")
print(f"{differences} of {len(expected)} differ ({version()})", file=sys.stderr)
