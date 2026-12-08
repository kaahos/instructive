"""Usage: hotspot_ref.py CODE... > hotspot.tsv

Turns the methods written by ../x86/HotSpotCode.java ("address<TAB>tier<TAB>name<TAB>hex
code", run on an AArch64 JVM under the agent) into reference lines, one per word at its
address. Methods with the same code at the same address are decoded once, from all the
files given (one per flag set)."""
import os, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import write

items = set()
for path in sys.argv[1:]:
    for line in open(path):
        f = line.rstrip("\n").split("\t")
        if len(f) < 4:
            continue
        base, code = int(f[0], 16), bytes.fromhex(f[3])
        for offset in range(0, len(code) - 3, 4):
            items.add((base + offset, int.from_bytes(code[offset:offset + 4], "little")))
write(sorted(items), sys.stdout)
