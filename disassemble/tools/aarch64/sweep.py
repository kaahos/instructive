"""Usage: sweep.py SPACE N|all [STRIDE] > sweep.tsv

Decodes every word of an encoding space (fpsimd, sve, sme; see common.SPACES), or every
STRIDE-th (odd, so register fields still vary), in parallel chunks, and writes reference lines for up to N words of each
instruction shape plus up to 3000 words LLVM rejects, then prints the shape count and
the share of the space LLVM decodes. With "all" instead of N, every line is written as
it is decoded (in no particular order), to stream into RefCheck.java's standard input
("-"): an exhaustive check of the decoder without storing the reference."""
import multiprocessing, os, random, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import SPACES, disassemble
from shapes import shape

CHUNK = 1 << 20

def runs(mask):
    """The free (zero) bits of mask as (lowest bit, width) runs, low to high."""
    out, b = [], 0
    while b < 32:
        if mask >> b & 1:
            b += 1
            continue
        start = b
        while b < 32 and not mask >> b & 1:
            b += 1
        out.append((start, b - start))
    return out

def words(mask, value, start, count, stride):
    """The words matching value under mask, by index: index i spreads over the free bits."""
    free = runs(mask)
    for i in range(start, start + count * stride, stride):
        word, shift = value, 0
        for low, width in free:
            word |= (i >> shift & ((1 << width) - 1)) << low
            shift += width
        yield word

def run(job):
    mask, value, start, count, stride, n, seed = job
    rng = random.Random(seed)
    items = [(4 * k, w) for k, w in enumerate(words(mask, value, start, count, stride))]
    texts = disassemble(items)
    if n is None:
        return "".join(f"{a:x}\t{w:08x}\t{texts[(a, w)]}\n" for a, w in items), None, sum(texts[i] != "<invalid>" for i in items)
    shapes, invalid, valid = {}, [], 0
    for address, word in items:
        text = texts[(address, word)]
        if text == "<invalid>":
            if len(invalid) < 3000 or rng.random() < 0.01:
                invalid.append(word)
            continue
        valid += 1
        key = shape(text)
        entry = shapes.setdefault(key, [0, []])
        entry[0] += 1
        if len(entry[1]) < n:
            entry[1].append((address, word, text))
        elif rng.random() < n / entry[0]:
            entry[1][rng.randrange(n)] = (address, word, text)
    return shapes, invalid[-3000:], valid

if __name__ == "__main__":
    space, n = sys.argv[1], None if sys.argv[2] == "all" else int(sys.argv[2])
    stride = int(sys.argv[3]) if len(sys.argv) > 3 else 1
    jobs = []
    for mask, value in SPACES[space]:
        total = 1 << (32 - bin(mask).count("1"))
        per = total // stride
        for start in range(0, per, CHUNK):
            jobs.append((mask, value, start * stride, min(CHUNK, per - start), stride, n, len(jobs)))
    shapes, invalid, valid, done = {}, [], 0, 0
    with multiprocessing.Pool() as pool:
        for chunk_shapes, chunk_invalid, chunk_valid in pool.imap_unordered(run, jobs):
            if n is None:
                sys.stdout.write(chunk_shapes)
                valid += chunk_valid
                done += 1
                print(f"\r{done}/{len(jobs)} chunks", end="", file=sys.stderr)
                continue
            for key, (count, examples) in chunk_shapes.items():
                entry = shapes.setdefault(key, [0, []])
                entry[0] += count
                entry[1] = (entry[1] + examples)[:n]
            invalid += chunk_invalid
            valid += chunk_valid
            done += 1
            print(f"\r{done}/{len(jobs)} chunks, {len(shapes)} shapes", end="", file=sys.stderr)
    words_swept = sum(job[3] for job in jobs)
    if n is None:
        print(f"\n{valid} of {words_swept} words valid ({100 * valid / words_swept:.1f}%)", file=sys.stderr)
        sys.exit(0)
    rng = random.Random(1)
    rng.shuffle(invalid)
    lines = [f"{a:x}\t{w:08x}\t{t}" for _, examples in shapes.values() for a, w, t in examples]
    lines += [f"0\t{w:08x}\t<invalid>" for w in sorted(set(invalid[:3000]))]
    print("\n".join(lines))
    print(f"\n{len(shapes)} shapes; {valid} of {words_swept} words valid ({100 * valid / words_swept:.1f}%)", file=sys.stderr)
