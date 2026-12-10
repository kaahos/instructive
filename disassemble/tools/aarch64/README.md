# AArch64 decoder tools

These scripts generate reference data for `Aarch64Disassembler` from LLVM and measure the
decoder against it, by encoding space: scalar, FP and Advanced SIMD (`fpsimd`, scalar
floating point included), SVE and SME. They need Python 3, `llvm-objdump` and, for the
check, JDK 17+ with `disassemble`'s jar (`./gradlew :disassemble:jar`).

On macOS, Xcode's `llvm-objdump` (`xcrun llvm-objdump`, the default there) decodes every
extension, SVE, SVE2 and SME included, with no options; elsewhere `llvm-objdump` on
`PATH` is used, and `$OBJDUMP` overrides both. No assembler is involved: `common.py`
writes the words into a minimal ELF object, at their addresses, one section per 16 MiB.
(An assembler marks `.word` and `.incbin` as data with a `$d` mapping symbol, and
`llvm-objdump` then prints `.word` instead of decoding them.) Text is normalised as in the
test vectors: comments (`// =0x...`) and symbolic annotations (`<.text+0x...>`) dropped,
whitespace collapsed, `<unknown>` written as `<invalid>`.

Reference lines are `hexaddress<TAB>hexword<TAB>text`, the format of
`src/test/resources/instructive/disassemble/aarch64/llvm-vectors.tsv`.

## Checking an LLVM version

```
python3 reproduce.py ../../src/test/resources/instructive/disassemble/aarch64/{llvm-vectors.tsv,undecodable.txt}
```

decodes the test vectors again and prints any line whose text differs. Apple LLVM 17
reproduces all of them; run this before adding vectors made by another version.

## Reference data

- **Random:** `python3 random_words.py COUNT SEED SPACE... > random.tsv`, COUNT uniformly
  random words of each space (`all`, `scalar`, `fpsimd`, `sve`, `sme`), at consecutive
  addresses from a random base per 4096 words. 800k words take about 4 s.
- **Sweep:** `python3 sweep.py SPACE N [STRIDE] > sweep.tsv` decodes every word of `fpsimd`,
  `sve` or `sme` (or every STRIDE-th; make it odd, so register fields still vary) in
  parallel and keeps up to N words of each instruction shape and 3000 words LLVM rejects.
  All of SVE (2^28 words, 4600 shapes) takes 12 minutes on an M2.
- **HotSpot code:** run `../x86/HotSpotCode.java` under the agent on an AArch64 JVM (its
  usage line is in the file), with flag sets that change the code C2 emits:
  `-XX:UseSVE=0/1/2` and `-XX:MaxVectorSize=16/32/64` on a CPU with SVE,
  `-XX:-UseLSE`, `-XX:TieredStopAtLevel=1`, other GCs, JDK 17/21/25. Then
  `python3 hotspot_ref.py code-*.txt > hotspot.tsv` decodes each method's words at their
  addresses. `VectorCode.java` is a workload of loops C2 vectorises (every element type,
  reductions, conversions, selects, the vectorised intrinsics) and Vector API kernels with
  masked tails and gathers (JDK 17's API, `--add-modules jdk.incubator.vector`), in the
  same format.
- **SVE code without SVE hardware:** Apple M-series CPUs have no SVE, so C2 emits only
  Advanced SIMD there. `collect-sve.sh OUT [SECONDS]` runs both workloads in
  `scripts/test-linux.sh`'s arm64 images under `qemu-aarch64 -cpu max,sveN=on`, where
  HotSpot detects SVE2 (`UseSVE=2`, `MaxVectorSize` the emulated length): JDK 17, 21 and
  25 in parallel, each with 128-, 256- and 512-bit vectors and `-XX:UseSVE=1`. The JVM
  starts in a second under emulation, but C2 needs a couple of minutes to compile the hot
  loops; the whole run takes about 15 minutes on an M2. Real hardware (Graviton 3 with
  256-bit SVE, Graviton 4 and Neoverse N2 with 128-bit SVE2, some GitHub
  `ubuntu-24.04-arm` runners) can run the workloads directly. 13 configurations gave
  66k SVE words of 75 mnemonics in 198 shapes; `data/c2-sve.tsv` keeps up to 8 of each
  shape (`vectors.py 8` over the SVE lines), the target for decoding SVE. qemu's `max` CPU
  also has CSSC, so C2 emits scalar `smax`/`umin` there.

## Rules on SVE code

`RuleKernels.java` runs the kernels of the vector-related rules' tests (`add`, `daxpy`,
reductions, `hash`, `switchOverRandom`...) under the agent and writes a recording and an
analyse test listing per kernel. Run it twice under emulation, with `-XX:UseSVE=2` and
`-XX:UseSVE=0` (same CPU, so only SVE differs; its usage line has the rest), then
`python3 compare_findings.py A/kernels.rec B/kernels.rec RuleKernels` prints each
method's triggered rules side by side, marking differences. The listings in
`analyse/src/test/resources/instructive/analyse/sve/` came from this.

## Measuring the decoder

```
java -cp ../../build/libs/disassemble-0.1.0-SNAPSHOT.jar RefCheck.java random.tsv [EXAMPLES [TOP [AGREED]]]
```

prints, per space, valid words decoded to LLVM's text (`matched`), decoded differently
(`mismatched`) and not decoded (`undecoded`), and words LLVM rejects (`invalid`) that the
decoder decoded (`claimed`). Then it lists mismatches and undecoded words by mnemonic,
with examples. AGREED receives the lines both agree on. `matched`, `mismatched` and
`claimed` are what the decoder must get right; `undecoded` is what is left to do.

Known differences: system registers LLVM names (`mrs x9, TRCRSCTLR21`) are printed in
generic form (`S2_1_C1_C5_1`), and some scalar encodings LLVM accepts are left undecoded:
MTE (`stg`, `addg`...), pointer authentication loads (`ldraa`), RCpc unscaled loads
(`ldapur*`), and exclusives, acquire/release accesses and `smulh`/`umulh` whose unused
register fields aren't all ones; in FP/SIMD, SM3/SM4, FP8 (`fdot`, `luti2`, `famax`,
`fmlall*`, `fscale`, `f1cvtl`, three-operand `fcvtn`), RCpc FP loads and stores
(`ldapur`/`stlur` of `b`..`q`, `ldap1`/`stl1`), MOPS (`cpy*`, `set*`), and
`fcmp`/`fcmpe #0.0` with a non-zero `Rm` (which should be zero; LLVM ignores it). C2 emits none of these. SVE is decoded for
the families C2 emits (all of `data/c2-sve.tsv`), the rest of SVE and SME aren't.

## Test vectors

```
python3 vectors.py 8 aarch64 hotspot.tsv random.tsv sweep-*.tsv
```

writes `aarch64-vectors.tsv`, up to N (8) lines of each instruction shape (`shapes.py`:
mnemonic and operand kinds, with register numbers, immediates, addresses, prefetch
operations and predicate patterns abstracted) from the first file and one of each new
shape from the others, and `aarch64-undecodable.txt`, up to 1000 rejected words per space
(`UNDECODABLE_PER_SPACE`). They become `llvm-vectors.tsv` and `undecodable.txt`, which
`LlvmVectorsTest` requires the decoder to match exactly, so only regenerate them with the
spaces the decoder handles: filter the inputs through `RefCheck`'s AGREED output, or
include a space only once it is decoded.
