"""Usage: random_words.py COUNT SEED SPACE... > random.tsv

Writes reference lines for COUNT uniformly random words of each space (all, scalar,
fpsimd, sve, sme; see common.SPACES), at consecutive addresses from a random base per
4096 words, so PC-relative forms see varied targets."""
import os, random, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import random_word, write

count, rng = int(sys.argv[1]), random.Random(int(sys.argv[2]))
items = []
for space in sys.argv[3:]:
    for i in range(count):
        if i % 4096 == 0:
            base = rng.randrange(1 << 40) & ~0xFFF
        items.append((base + 4 * (i % 4096), random_word(rng, space)))
write(items, sys.stdout)
