"""Usage: vectors.py N PREFIX REFERENCE... writes PREFIX-vectors.tsv and PREFIX-undecodable.txt.

Samples reference lines into test vectors: up to N per instruction shape (shapes.py) from
the first file, then one per shape not seen yet from each of the others, so list code
HotSpot compiled first. Words LLVM rejects become up to 3000 undecodable words, at most
UNDECODABLE_PER_SPACE (default 1000) from each encoding space."""
import os, random, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import space_of
from shapes import shape

random.seed(11)
N = int(sys.argv[1])
PER_SPACE = int(os.environ.get("UNDECODABLE_PER_SPACE", "1000"))
valid, invalid = [], {}
taken = set()
for n, path in enumerate(sys.argv[3:]):
    seen = {}
    for line in open(path):
        f = line.rstrip("\n").split("\t")
        if len(f) < 3:
            continue
        if f[2] == "<invalid>":
            invalid.setdefault(space_of(int(f[1], 16)), set()).add(f[1])
            continue
        seen.setdefault(shape(f[2]), []).append("\t".join(f[:3]))
    new = 0
    for key, lines in seen.items():
        if n == 0:
            valid.extend(random.sample(lines, min(N, len(lines))))
        elif key not in taken:
            valid.append(random.choice(lines))
            new += 1
        taken.add(key)
    print(path, len(seen), "shapes,", new, "new", file=sys.stderr)
unique = sorted(set(valid), key=lambda l: (l.split("\t")[2], l))
with open(sys.argv[2] + "-vectors.tsv", "w") as out:
    out.write("\n".join(unique) + "\n")
words = []
for space, found in sorted(invalid.items()):
    words += random.sample(sorted(found), min(PER_SPACE, len(found)))
with open(sys.argv[2] + "-undecodable.txt", "w") as out:
    out.write("\n".join(sorted(words)) + "\n")
print(len(unique), "vectors,", len(words), "undecodable", file=sys.stderr)
