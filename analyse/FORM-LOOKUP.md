# Finding an instruction's form: why decode trees, and why these layouts

`InstructionCosts` costs an instruction by its *form*. A form is an instruction shape LLVM measured, such as `add X, X, X`, or a specific one like the zeroing idiom `xor R32'1, R32'1` (see `InstructionShapes`). Each form indexes a row of per-model cells in the ILX file (`ILX.md`). Finding the form is the part that runs once per instruction, every time the analysis or `ProfileListing` asks what something costs. This note records how that lookup was chosen, so the comparison needn't be repeated. All measurements are from December 2026: an Apple M2, JDK 25, one thread.

## The choice

| Architecture | Forms found by | `.ilx` file | In the jar (deflated) | Lookup |
|---|---|---|---|---|
| AArch64 | decode DAG of the instruction word, **8-bit runs nodes** | 1,330 KB | 185 KB | 52 ns |
| x86-64 | decode DAG of the canonical key (`ILX.md` §3.2), **4-bit dense nodes** | 1,728 KB | 295 KB | 44–68 ns |

`LatencyIndex.form(Instruction)` dispatches on the file's architecture: `formA64(word)`, or `formX86(bytes)`, which computes the key first. `BuildTables` writes these layouts by default (`AARCH64_TREE=8`, `X86_TREE=4d`).

## What was compared

### Shape lookup

Shape lookup was the first implementation. The shapes were derived from the disassembler's text with regular expressions: a specific shape (immediates, repeated registers, x86 addressing structure) and a generic one. The specific shape was binary-searched in a `SHAP` section, falling back to the generic one.

- **Size:** the files were the smallest: 52 KB deflated for AArch64 and 127 KB for x86.
- **Speed:** each lookup took about 4 µs, mostly building the shape strings. That is 70–130 times slower than a tree.
- **Removed:** it is still how forms are *named* and how `BuildTables` groups LLVM's measurements. It is no longer how they are *found*.

### Decode DAG

A decode DAG is a reduced decision diagram over a 32-bit key. Each node tests a field of the key, and leaves hold a form, optionally with a register-equality predicate (§4.4). It is built by enumerating all 2^32 keys through the disassembler and the shape lookup, so by construction it gives the shape lookup's answer.

- **Don't-cares:** keys that aren't instructions are don't-cares, which the reduction fills in with whatever keeps the DAG smallest.
- **AArch64:** the key is the instruction word.
- **x86-64:** the key is the canonical key of §3.2: opcode, map, encoding class, prefixes, W, L, ModRM fields and the addressing kind. Register numbers are kept beside the key, for the predicates.

Two node layouts were tried, each with 4-bit and 8-bit fields (§4.2):

- **Dense:** 2^width child words indexed by the field. One load per level.
- **Runs:** the sorted values where the child changes (one byte each), then one child per run. It is binary-searched down to at most 8 runs, then the starts are counted with SWAR in one 8-byte load. Real nodes are very redundant: an 8-bit AArch64 node has 256 slots but on average 28.7 runs and 6.1 distinct children, so runs nodes are much smaller.

## Results

Lookup times are `formA64`/`formX86` per decoded instruction, best of 5 rounds, with decoding excluded. For x86 they include computing the canonical key from the bytes. Sizes are the whole `.ilx` file; 1 KB = 1,024 bytes.

### AArch64

| Forms found by | Nodes | Depth | File | Deflated | Lookup |
|---|---|---|---|---|---|
| shape (`SHAP`) | — | — | 326 KB | 52 KB | 3,970 ns |
| 4-bit dense | 14,635 | 8 | 1,341 KB | 203 KB | 22 ns |
| 4-bit runs | 14,635 | 8 | 981 KB | 194 KB | 60 ns |
| 8-bit dense | 6,614 | 4 | 7,009 KB | 213 KB | 14 ns |
| **8-bit runs** | 6,614 | 4 | **1,330 KB** | **181 KB** | **52 ns** |

**Agreement:** every tree agreed with the shape lookup on 5 million random words, 1.64 million of which decode, with no differences in form names or in any model's cells.

**Build:** about 25 minutes on 4 threads.

**Why 8-bit runs:**
- **Jar:** smallest of the trees deflated.
- **Memory:** 1.3 MB, against 7 MB for 8-bit dense.
- **Speed:** within 4 times the fastest layout, and 75 times faster than shape lookup.
- **Cost of the search:** the runs search costs dependent loads, not mispredicted branches. A branch-free search made no difference, and counting all of a node's starts with SWAR was slower (133 ns), because the hot nodes have many runs.

### x86-64

The canonical key's fields don't line up with the encoding the way an AArch64 word's do. The opcode byte alone has hundreds of distinct children, so runs nodes save much less than they do on AArch64.

| Forms found by | Nodes | Depth | File | Deflated | Lookup (C2 code / random bytes) |
|---|---|---|---|---|---|
| shape (`SHAP`) | — | — | 911 KB | 124 KB | ~3,900 / ~4,200 ns |
| 4-bit runs | 10,291 | 8 | 1,509 KB | 285 KB | 142 / 150 ns |
| **4-bit dense** | 10,291 | 8 | **1,728 KB** | **290 KB** | **68 / 44 ns** |
| 8-bit runs | 3,189 | 4 | 2,120 KB | 296 KB | 150 / 113 ns |
| 8-bit dense | 3,189 | 4 | 4,246 KB | 365 KB | 59 / 30 ns |

**Build:** about 10 minutes on 4 threads, with 5.5 million of the 2^32 keys being instructions.

**Why 4-bit dense:**
- **Size:** within 2% of the smallest layout (4-bit runs) deflated, and 13% larger in memory.
- **Speed:** more than twice as fast as either runs layout.
- **Against 8-bit dense:** that layout is a little faster, but 2.5 times the memory and 25% larger in the jar.
- **Against 8-bit runs:** it is neither smaller nor faster than 4-bit dense.

**Agreement with the shape lookup:**
- **Real C2 code** (the 81 x86 listings in `src/test/resources`, 11,860 instructions): every layout agrees on all but 2. Both are `xor R64, 0x1`, whose own cost comes from LLVM measuring that one immediate.
- **Other samples:** LLVM's test vectors (one per instruction shape, deliberately varied encodings) and random bytes show differences. Every one is information the 32-bit key leaves out, not chance; the build is deterministic.

| Difference | LLVM vectors (32,868) | Random bytes (1.73M decoded) |
|---|---|---|
| The shape lookup has no form, the tree has: prefixes that change nothing (`rep`/`lock` on instructions they don't apply to, `addr32`) and segment overrides, ignored by the key | 2,383 | 17,951 |
| Compare predicate folded into the mnemonic (`cmpeqps` is `cmpps` with 0): different name, same cost | 528 | 514 |
| Specific forms tied to one immediate (`add R8, 0x2f`): artefacts of LLVM's sampling | 41 | 264 |
| SIB scale (`[B + 2*X + D]`), or operand size under `addr32` | 47 | 5 |
| The tree has no form: prefixes the spec rejects (REX or `66` before VEX, `lock` before EVEX), and AMX-AVX512 | 70 | 76 |
| Register patterns a single predicate can't express (`vpsubd ymm10, ymm3, ymm3`) | 6 | 0 |

The 4-bit and 8-bit layouts differ on 16 vectors. Those instructions have keys the enumeration rejected, which each layout fills from a different neighbour.

**What it took to get here.** Each change below fixed a class of differences the first build had:
- **Displacement bit:** key bit 20 says whether a memory operand has a displacement, so `lea r, [b]` and `[b + d]` cost apart. It used to record the address-size prefix, which is now ignored.
- **EVEX.z:** zero-masking is kept in the key's lock bit, since EVEX can't be locked. This was 2,465 of the vector differences.
- **Repeated REX:** an earlier REX before another REX is discarded, as the hardware does.
- **x86 predicates 3–6:**
  - reg == vvvv;
  - all three registers equal;
  - any two equal, for forms LLVM costs separately only when no register repeats;
  - any two equal, and then all equal on the alternate, so `vpxor xmm0, xmm0, xmm0` reaches its all-equal zeroing idiom.
- **Immediate fillers:** the build tries the immediates 0x10, 0, 1 and 0xff, so compare predicates find a costed mnemonic.
- **ModRM bitmap:** derived by decoding each opcode with a memory and a register ModRM. A SIB variant catches AMX.

## What was removed

These were only there to compare approaches:
- the shape lookup (`SHAP` section, `ShapeFormIndex`, `InstructionCosts.of(String)`);
- the `FormIndex` abstraction and its `FormIndexComparison`;
- `tools/costs/CompareForms.java`;
- `DecodeTree.buildAll`, which built several layouts from one enumeration;
- `AARCH64_TREE`'s list of variants.

`LatencyIndex.formNamed(name)` finds a form by name, for tests and tools.

To compare layouts again, build with another `AARCH64_TREE`/`X86_TREE`: a width for runs nodes, or a width followed by `d` for dense. Then time `LatencyIndex.form` over decoded instructions. To compare against shape lookup, recover it from the git history before this change.
