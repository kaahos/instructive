# Instruction cost tables

`analyse`'s `InstructionCosts` reads per-core tables of what instructions cost (latency,
reciprocal throughput, micro-ops, execution unit pressure), generated here from LLVM's
scheduling models with `llvm-mca` (Homebrew's `llvm`, or `MCA=/path/to/llvm-mca`).

```
analyse/tools/costs/generate.sh          # everything: llvm-mca per CPU, then the tables
WORK=dir analyse/tools/costs/build.sh    # only the tables, from llvm-mca outputs in dir
```

- **`mca.py ARCH CPU OUT INPUT...`** feeds every distinct instruction text of the inputs
  (`disassemble`'s LLVM test vectors and `analyse`'s recorded listings) to `llvm-mca
  --instruction-tables=full --json`, 1000 at a time, and writes one line per text it could
  schedule. Each text is followed by a numbered marker instruction, because `llvm-mca`
  skips lines it can't schedule without saying which.
- **`BuildTables.java`** groups the texts by `InstructionShapes`' generic shape (registers
  as classes, immediates as `I`), keeps each group's most common cost and a specific shape
  (immediates, addressing, repeated registers) only where its cost differs, and writes one
  ILX file per architecture (`aarch64.ilx`, `x86_64.ilx`; format in `analyse/ILX.md`) with
  `analyse`'s `LatencyIndexWriter`: forms named by shape, found by a decode DAG, rows of
  costs shared by forms that cost the same on every model, and every CPU's model. The same
  inputs give the same bytes. `build.sh` records `llvm-mca --version` in the files'
  provenance, and writes to `OUT` if set. The DAGs come from enumerating 2^32 keys on
  `TREE_THREADS` threads (default 4): AArch64 decodes every word (`ILX.md` §8.6, about 25
  minutes on an M2), x86 encodes every canonical key back to bytes and decodes those
  (§8.7, about 10 minutes), so a full build takes the better part of an hour.
  `AARCH64_TREE` (default `8`) and `X86_TREE` (default `4d`) pick the node layout: a field
  width for runs nodes, with `d` for dense nodes. The defaults and why are in
  `analyse/FORM-LOOKUP.md`.
- **`cpus.sh`** lists the CPUs: every LLVM CPU `Microarchitecture` can name. Most share a
  model with another, and `BuildTables` writes one model for them, named after the first.

**Run one `llvm-mca` at a time.** The scripts are sequential on purpose: several at once,
over many CPUs, have exhausted the memory of the machine generating the tables. The worst
of it came from 16-bit and segment register `push`/`pop`s, which crash `llvm-mca` 23 after
it has taken up to 2 GB (and halving a chunk to find them crashed it dozens of times), so
`mca.py` filters them out; it also drops prefixes the random vectors put where they mean
nothing (`rep` on non-string instructions, `lock` on non-lockable ones, `addr32`), stops if
`llvm-mca` doesn't know the CPU, and turns off crash symbolisation. A full run takes about
two minutes and 80 MB.

The numbers are LLVM's models, not measurements, with their gaps: LLVM's only Apple model
is the 2013 Cyclone core's, and has no cost for a vector `fsqrt`; Skylake's costs
`idiv r32` like `idiv r64`.
