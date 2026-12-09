# The CPUs generate.sh measures, sourced by it and build.sh.
# Every LLVM CPU instructive.analyse.Microarchitecture can name. Most share a scheduling
# model with another (apple-m1..m5, cortex-a76 and neoverse-n1...): BuildTables writes
# one table per model, named after the first CPU listed with it, so the main cores come
# first.
AARCH64="apple-m1 neoverse-n1 neoverse-n2 neoverse-n3 neoverse-v1 neoverse-v2 neoverse-v3 ampere1 ampere1b
  cortex-a55 cortex-a72 cortex-a510 thunderx2t99
  apple-m2 apple-m3 apple-m4 apple-m5 neoverse-v3ae neoverse-e1 ampere1a cortex-a53 cortex-a57 cortex-a73 cortex-a75
  cortex-a76 cortex-a77 cortex-a78 cortex-a78c cortex-x1 cortex-x2 cortex-x3 cortex-x4 cortex-x925 cortex-a520
  cortex-a710 cortex-a715 cortex-a720 cortex-a725 thunderx3t110 a64fx tsv110"
X86="x86-64 haswell broadwell skylake skylake-avx512 icelake-server alderlake sapphirerapids
  znver1 znver2 znver3 znver4
  sandybridge ivybridge cascadelake cooperlake cannonlake icelake-client tigerlake rocketlake raptorlake meteorlake
  arrowlake lunarlake pantherlake emeraldrapids graniterapids diamondrapids sierraforest grandridge
  clearwaterforest goldmont tremont znver5"

