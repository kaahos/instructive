# Instruction Latency Index (ILX) — Specification

Status: draft v1.0, amended. `instructive.analyse.ilx` reads and writes files with a decode DAG (`TREE`, §4), and `analyse/tools/costs/BuildTables.java` builds `aarch64.ilx` and `x86_64.ilx` from LLVM's scheduling models, each DAG derived by enumerating every key through a disassembler: A64 words in byte-wide runs nodes (§4.2, §8.6), x86 canonical keys (§3.2) in nibble-wide dense nodes (§8.7). Why these layouts, against shape lookup and the others, is in `analyse/FORM-LOOKUP.md` (summarised in §11).
Scope: x86-64 (64-bit mode) and AArch64 (A64)

**Amendments to the first draft**, marked "(amended)" where they occur:

- Forms are named by instruction shape. A shape-keyed index (`SHAP`, §4.6) replaced the DAG for a while and is withdrawn.
- A DAG may be derived by enumerating all 2^32 keys through a disassembler and its shapes rather than from pattern sets (§8.3): A64 words (§8.6), which need no predicates, and x86 canonical keys, encoded back to bytes (§8.7).
- The x86 key (§3.2) keeps whether a memory operand has a displacement (bit 20, in place of the address-size prefix, which is ignored) and EVEX.z (in the lock bit). x86 has predicates 3-6 (§4.4).
- A DAG node may be a runs node: sorted run starts and a child per run, binary searched (§4.2).
- Throughput, micro-ops, memory flags and execution unit pressure are v1 planes (§5.3), each with a declared encoding and fixed-point scale (`PLAN` is 16 bytes, §6.5), pressure lists in a new `PRES` section (§6.10).
- Cell kind 5, `MODELLED`: a value from a compiler's scheduling model (§5.2).
- `MODL` entries are 24 bytes, adding dispatch width and execution units (`UNIT`, §6.8); CPU names map to models in `CPUN` (§6.9); `CPUM` is optional.
- The Java binding uses `ByteBuffer`, since the project compiles for Java 17, and `java.lang.foreign` is only final from Java 22 (an incubator module in 17) (§10).

## 1. Purpose

ILX is an immutable, memory-mappable file that maps a machine instruction and a microarchitecture model to the instruction's latency. A lookup splits into two independent steps:

1. **Decode**: instruction encoding → **form ID**. This step is model-independent and uses a bit-field decision DAG, or (amended) the instruction's shape, looked up by name (§4.6).
2. **Timing**: (form ID, model ID, plane) → **latency cell**, found through a deduplicated row table.

One file covers one architecture.

### 1.1 Goals

- Lookup is allocation-free and lock-free, with cost O(d) + O(1), where d is the DAG depth (typically 4–7).
- Lookup cost does not depend on the number of forms (F) or the number of models (M).
- The file is mmap-ready: little-endian throughout, aligned, and every reference is an offset (no pointers).
- Builds are deterministic: the same inputs produce the same file, byte for byte.
- Adding a model changes only the timing tables, never the decode DAG.

### 1.2 Non-goals (v1)

- Instruction length decoding and disassembly. The caller supplies an instruction boundary.
- ~~Throughput and port usage.~~ (amended: v1 planes, §5.3.)
- 16- and 32-bit x86 modes, XOP, 3DNow!, and APX (REX2 / MAP4).
- Modelling dependency chains or other context beyond the predicates in §4.4.

## 2. Terminology

| Term | Meaning |
|---|---|
| Key | Fixed-width 32-bit value derived from the instruction (§3). |
| Pattern | `(mask, value, form)`: a key `k` matches when `(k & mask) == value`. |
| Form | Equivalence class of encodings whose timing is identical on every model in the source data. Dense ID in `0..F-1`. |
| Model | A microarchitecture *core type* (for example `SKL`, `ADL-P`, `ADL-E`, `Zen4`, `Neoverse-V2`). Dense ID in `0..M-1`. |
| Plane | One latency definition (for example register→register). Dense ID in `0..K-1`. |
| Row | Vector of `K × M` cells. Forms with identical vectors share one row. |
| Cell | u16 holding a latency value plus a qualifier (§5.2), or a value in a plane's own encoding (§5.3, amended). |
| Shape | (amended) An instruction's disassembly with operands abstracted: *generic* (register classes, immediates as `I`, x86 memory as `[M]`: `sdiv W, W, W`, `add R32, dword ptr [M]`) or *specific* (immediates, addressing structure and repeated registers kept: `eor W'1, W'1, W'1`, `[B + 8*X + D]`), as `analyse`'s `InstructionShapes` prints it. |

Reserved form IDs:

- `0` = `UNKNOWN`: unallocated encodings, out-of-scope encodings, or no data. Its row is all `UNKNOWN` cells.
- `0xFFFF` = invalid; never stored in the file.

## 3. Key derivation

### 3.1 AArch64

The key is the 32-bit instruction word, read little-endian from the code bytes. No canonicalisation is needed.

### 3.2 x86-64 canonical key

The canonicaliser reads from the start of the instruction and produces a 32-bit key plus an `OperandInfo` record (§3.2.3). It runs in O(L), where L ≤ 15 bytes.

#### 3.2.1 Key layout

| Bits | Field | Values |
|---|---|---|
| 0–7 | `opcode` | final opcode byte |
| 8–10 | `map` | 0 = legacy 1-byte, 1 = 0F, 2 = 0F38, 3 = 0F3A, 5 = MAP5, 6 = MAP6; 4 and 7 reserved |
| 11–12 | `class` | 0 = legacy, 1 = VEX, 2 = EVEX, 3 = reserved |
| 13 | `has66` | 66 prefix present, or VEX/EVEX pp = 01 |
| 14–15 | `rep` | 0 = none, 1 = F3, 2 = F2 (for legacy, the last F2/F3 prefix wins); VEX/EVEX pp = 10 → 1, pp = 11 → 2 |
| 16 | `W` | REX.W, VEX.W or EVEX.W |
| 17–18 | `L` | VEX.L, or EVEX L′L; 0 for legacy |
| 19 | `lock` | F0 prefix present; (amended) for EVEX, which can't be locked, EVEX.z |
| 20 | `disp` | (amended) the memory operand has a displacement (`mod` 1 or 2, RIP-relative or absolute); was `has67`, the address-size prefix, which is now ignored like a segment override |
| 21 | `regForm` | ModRM.mod == 3 |
| 22–24 | `reg` | ModRM.reg (low 3 bits only) |
| 25–27 | `rm` | ModRM.rm (low 3 bits only) |
| 28–29 | `addr` | 0 = register form or no ModRM, 1 = base (+disp), 2 = base + index (SIB with index), 3 = RIP-relative or absolute disp32 |
| 30 | `evexB` | EVEX.b (broadcast / embedded rounding / SAE) |
| 31 | `masked` | EVEX.aaa ≠ 0 |

When the opcode has no ModRM byte, bits 21–29 are 0.

REX.R/X/B, EVEX.R′/V′, vvvv, segment and address-size prefixes are excluded from the key. The ones that are register numbers are passed on in `OperandInfo` instead.

#### 3.2.2 Canonicalisation algorithm

```
1. Legacy prefixes: consume any of F0 F2 F3 2E 36 3E 26 64 65 66 67
   (at most 14 bytes in total).
   Record lock, has66, and rep = the last F2/F3 seen.
   Segment and (amended) address-size prefixes are ignored.
2. If the next byte is in 40..4F, it is REX. Record W, R, X, B.
   A REX byte followed by another legacy prefix or (amended) another
   REX is discarded (hardware behaviour), and step 1 continues.
3. Escape bytes:
   - C5 (VEX2): class = VEX, map = 1, W = 0; read R̄, vvvv̄, L, pp.
   - C4 (VEX3): class = VEX; map = m-mmmmm (only 1..3 are valid,
     otherwise UNKNOWN); read R̄X̄B̄, W, vvvv̄, L, pp.
   - 62 (EVEX): class = EVEX; read P0 (R̄ X̄ B̄ R̄′, mmm),
     P1 (W, vvvv̄, pp) and P2 (z, L′L, b, V̄′, aaa).
     Valid maps are 1, 2, 3, 5 and 6; any other map → UNKNOWN.
     (amended) A lock prefix before 62 → UNKNOWN (#UD); z goes in the lock bit.
   - If any 66/F2/F3/REX prefix came before C4, C5 or 62 → UNKNOWN (#UD).
   - Translate pp into has66/rep as in §3.2.1.
4. Legacy opcode: 0F 38 → map 2; 0F 3A → map 3; 0F 0F → UNKNOWN;
   0F xx → map 1; otherwise map 0.
5. If MRMP[class][map][opcode] is set (§6.6), read ModRM and derive
   regForm, reg, rm and addr:
   - mod == 3                       → addr = 0
   - rm == 4 (SIB present):
       base == 5 and mod == 0       → addr = 3
       index == 4 and X == 0        → addr = 1
       otherwise                    → addr = 2
   - rm == 5 and mod == 0           → addr = 3
   - otherwise                      → addr = 1
   (amended) disp = mod is 1 or 2, or addr == 3.
6. Assemble the key. If the bytes run out before step 6 completes → UNKNOWN.
```

#### 3.2.3 OperandInfo

`OperandInfo` holds the full register numbers. Only predicates (§4.4) read it.

- `regFull = reg | R<<3 | R′<<4`
- `rmFull = rm | B<<3 | (EVEX && regForm ? X<<4 : 0)`
- `vvvvFull = ~vvvv & 0xF | (~V′ & 1)<<4` (0 if the instruction has no vvvv field)

Every R, X, B, R′, V′ and vvvv value here is the un-inverted value.

## 4. Decode DAG

### 4.1 Semantics

The DAG is a total function from a 32-bit key to a leaf. Each internal node extracts one contiguous bit field from the key and uses its value to select a child:

```
idx = (key >>> shift) & ((1 << width) - 1)      // 1 ≤ width ≤ 8
```

The DAG is hash-consed: structurally identical subtrees appear in the file once.

### 4.2 Node encoding

Each node is 4-byte aligned. It starts with a header word and is followed by `2^width` child words.

```
u32 header:  bits 0–4   shift   (0..31)
             bits 5–8   width   (1..8)
             bits 9–31  reserved, must be 0
u32 child[2^width]
```

(amended) A node may instead be a **runs node**, which stores only the field values where the child changes, sorted, and one child word per run:

```
u32 header:  bits 0–4   shift   (0..31)
             bits 5–8   width   (1..8)
             bit  9     1: runs node
             bits 10–17 n - 1, n = number of runs (1..2^width)
             bits 18–31 reserved, must be 0
u8  start[n]            first value of each run: start[0] = 0, strictly ascending, < 2^width
u8  pad[]               zero, to a multiple of 4 bytes
u32 child[n]            the child for values start[i] .. start[i+1] - 1 (the last run to 2^width - 1)
```

A lookup binary-searches `start` for the last run starting at or before the field's value. A total function over a field has as many children as values, but few distinct ones in runs: byte-wide nodes of the A64 DAG have 256 values, 6.1 distinct children and 29 runs on average (§11). Dense and runs nodes may be mixed in one DAG.

### 4.3 Child word encoding

```
bit 31 = 0  → internal: bits 0–30 = byte offset of the child node from the start of the file
bit 31 = 1  → leaf:     bits 0–15  = form ID
                        bits 16–19 = predicate ID (0 = none)
                        bits 20–30 reserved, must be 0
```

### 4.4 Predicates

Predicates handle timing that depends on comparing two operand fields, which a single field extraction cannot express. Zero idioms, move aliases and zeroing idioms are the main cases.

If a leaf carries predicate `p ≠ 0` and `p` evaluates true, the result is `form = ALTF[form]`. Predicates are not chained, (amended) except x86's 6.

| ID | Arch | Definition |
|---|---|---|
| 1 | x86 | `regForm && regFull == rmFull` |
| 2 | x86 | `regForm && VEX/EVEX && vvvvFull == rmFull` (amended: VEX/EVEX) |
| 3 | x86 | (amended) `VEX/EVEX && regFull == vvvvFull` |
| 4 | x86 | (amended) `regForm && VEX/EVEX && regFull == rmFull == vvvvFull` |
| 5 | x86 | (amended) 1, 2 or 3: any two registers equal (forms LLVM costs apart only when none repeats; their alternate is the generic form) |
| 6 | x86 | (amended) as 5; then, if 4 holds and `ALTF[form] ≠ 0xFFFF`, `form = ALTF[form]` again (all-distinct specific → generic → all-equal specific, as `vxorpd ymm0, ymm0, ymm0` needs) |
| 1 | A64 | `insn[9:5] == insn[20:16]` (Rn == Rm) |
| 2 | A64 | `insn[9:5] == 31` (Rn is ZR) |
| 3 | A64 | `insn[20:16] == 31` (Rm is ZR) |
| 7–15 | x86 | reserved |
| 4–15 | A64 | reserved |

The builder decides which leaves get which predicate. A predicate is attached only when at least one model's row differs between the form and its alternate.

### 4.5 Invariants (validated when the file is opened, §9.2)

- Every internal offset falls inside the TREE section and is 4-byte aligned.
- (amended) A runs node has at most `2^width` runs, its starts begin at 0 and strictly ascend, and it fits in the section.
- The graph is acyclic, and its depth is at most `MAX_DEPTH` (header field; must be ≤ 32).
- Every leaf form ID is less than F, and every predicate ID is defined for the file's architecture.
- `ALTF[f]` is either less than F or `0xFFFF`. Any leaf with a predicate has `ALTF[form] ≠ 0xFFFF`.

### 4.6 Shape index (amended; withdrawn)

Withdrawn: readers reject files without `TREE`. Shape lookup was 70-130 times slower than a DAG (`analyse/FORM-LOOKUP.md`). What follows describes the files that had it.

A file could find forms by shape instead of by a decode DAG: it then had a `SHAP` section and no `TREE`, and its header's `maxDepth` and `rootNodeOffset` were 0. The caller disassembled the instruction and derived its shapes.

```
SHAP:  u32 G           number of generic forms
       u32 reserved (0)
       name[F - 1]     forms 1 .. F-1: u16 length, then UTF-8 bytes
```

Forms 1..G are generic shapes and forms G+1..F-1 specific ones, each range sorted by unsigned byte comparison with no duplicates, so either can be binary searched. A specific shape may have the same text as a generic one; they are different forms. Form 0 is `UNKNOWN` and has no name here.

A specific form exists where its timing differs, on at least one model, from its generic shape's. On the models where it doesn't, its row repeats the generic form's cells, so a lookup of the specific shape is enough; a lookup falls back to the generic shape only when the specific one isn't in the file (§7).

## 5. Timing data

### 5.1 Layout

```
ROWI: u16 rowId[F]                      // form → row
ROWS: u16 cell[R][K][M]                 // row-major, then plane, then model
cellOffset(row, plane, model) = ROWS.offset + 2 * ((row * K + plane) * M + model)
```

R must not exceed 65 535.

### 5.2 Cell encoding (u16)

```
bits 0–7   value      latency in cycles (0..255)
bits 8–11  kind
bit  12    saturated  true value > 255; value = 255
bits 13–15 reserved, must be 0
```

| kind | Meaning |
|---|---|
| 0 `EXACT` | measured or documented exact value |
| 1 `UPPER_BOUND` | true latency ≤ value (for example uops.info "≤ n") |
| 2 `RANGE_MAX` | source gave a range; value = maximum |
| 3 `DATA_DEPENDENT` | varies with operand values (for example DIV); value = worst case from the source |
| 4 `ESTIMATED` | derived rather than measured (for example from a sibling model) |
| 5 `MODELLED` | (amended) from a compiler's scheduling model, such as LLVM's: what the compiler assumes, neither measured nor documented by the vendor |
| 14 `UNSUPPORTED` | the instruction does not exist on this model; value = 0 |
| 15 `UNKNOWN` | no data; value = 0 |

Latency 0 is valid with `EXACT`, for example eliminated moves and zero idioms.

### 5.3 Planes

Plane descriptors live in the PLAN section (§6.5). Readers must look up planes by name, not by ID.

(amended) Each plane declares how its cells are encoded:

| Code | Encoding | Cell |
|---|---|---|
| 0 | `LATENCY` | §5.2 |
| 1 | `FIXED` | an unsigned value in units of 1/`denominator`; `0xFFFF` = no data |
| 2 | `INDEX` | an index into a table the plane's definition names; `0xFFFF` = no data |
| 3 | `BITS` | flags the plane's definition names; `0xFFFF` = no data |

A row's cells for a model with no data for the form are `UNKNOWN` in `LATENCY` planes and `0xFFFF` in the others. Row 0 is all such cells.

Plane names:

| Name | Encoding | Definition |
|---|---|---|
| `REG_MAX` | `LATENCY` | Maximum latency from any register source operand (flags included) to any register or flags destination. Memory address operands are excluded. |
| `MEM_TO_REG` | `LATENCY` | Latency from a memory source operand to the destination, including load-to-use. `UNKNOWN` for forms with no memory source. |
| `LATENCY` | `LATENCY` | (amended) The source's single latency: cycles from issue until every result is ready, a load folded into the instruction included. What LLVM's models give, which distinguish neither operands nor memory. |
| `RTHROUGHPUT` | `FIXED`, denominator 120 | (amended) Reciprocal throughput: cycles between independent instructions of the form, at best. 120ths store halves, thirds, quarters, fifths, sixths and eighths exactly; other values are rounded to the nearest (within 1/240 of a cycle). |
| `UOPS` | `FIXED`, denominator 1 | (amended) Micro-ops. |
| `FLAGS` | `BITS` | (amended) Bit 0: may load; bit 1: may store. |
| `PRESSURE` | `INDEX` | (amended) A pressure list in `PRES` (§6.10): the cycles the form occupies each of the model's execution units. |

The files `BuildTables` writes have the planes `LATENCY`, `RTHROUGHPUT`, `UOPS`, `FLAGS` and `PRESSURE`, in that order. `REG_MAX` and `MEM_TO_REG` are for sources that distinguish operands, such as uops.info. Other candidates are per-operand-pair latency.

## 6. File format

All integers are little-endian. The header is at offset 0. Every section starts on a 64-byte boundary.

### 6.1 Header (64 bytes)

| Off | Type | Field |
|---|---|---|
| 0 | u8[4] | magic `"ILXF"` |
| 4 | u16 | versionMajor (= 1) |
| 6 | u16 | versionMinor (= 0) |
| 8 | u8 | arch: 1 = x86-64, 2 = AArch64 |
| 9 | u8 | maxDepth (0 without `TREE`) |
| 10 | u16 | sectionCount |
| 12 | u32 | formCount F |
| 16 | u16 | modelCount M |
| 18 | u16 | planeCount K |
| 20 | u32 | rowCount R |
| 24 | u32 | rootNodeOffset (absolute; 0 without `TREE`) |
| 28 | u32 | reserved (0) |
| 32 | u64 | fileLength |
| 40 | u32 | CRC32C of bytes `[64, fileLength)` |
| 44 | u8[20] | reserved (0) |

A reader must reject a file whose major version it does not know, and must ignore section tags it does not know. Minor versions add sections or reserved values only.

### 6.2 Section directory

The directory follows the header and holds `sectionCount` entries of 16 bytes each:

```
u32 tag (ASCII, for example 'TREE'), u32 flags (0), u32 offset, u32 length
```

| Tag | Req | Contents |
|---|---|---|
| `TREE` | yes | DAG nodes (§4) |
| `SHAP` | withdrawn | (amended) shape index (§4.6) |
| `ROWI` | yes | `u16[F]` |
| `ROWS` | yes | `u16[R·K·M]` |
| `ALTF` | yes | `u16[F]`, alternate form per form, or `0xFFFF` |
| `MODL` | yes | model table (§6.3) |
| `UNIT` | yes | (amended) execution unit names (§6.8) |
| `FORM` | yes | form table (§6.4) |
| `PLAN` | yes | plane table (§6.5) |
| `STRS` | yes | string pool: UTF-8 strings, each prefixed with a u16 length; offset 0 is the empty string |
| `MRMP` | x86 | ModRM-presence bitmap (§6.6) |
| `CPUN` | yes | (amended) CPU name → model (§6.9) |
| `CPUM` | no (amended) | CPU identification → model (§6.7) |
| `PRES` | with a `PRESSURE` plane | (amended) pressure lists (§6.10) |
| `PROV` | no | provenance: UTF-8 JSON (source names, versions, hashes; build time breaks determinism, so leave it out) |

Sections are written in the order they are listed in the directory; `BuildTables` writes `STRS`, `PLAN`, `MODL`, `UNIT`, `CPUN`, `FORM`, `TREE`, `MRMP` (x86), `ALTF`, `ROWI`, `ROWS`, `PRES`, `PROV`. (amended) Its `FORM` entries name each form by its shape, with `srcRef` 0.

### 6.3 MODL: `M × 24` bytes (amended)

```
u32 nameStr        (offset into STRS; short name, for example "ADL-E", or an LLVM CPU: "neoverse-n1")
u32 descStr        (for example "Alder Lake Gracemont E-core")
u16 vendor         (0 = none (a generic model such as LLVM's x86-64), 1 = Intel, 2 = AMD, 3 = Arm,
                    4 = Apple, 5 = Ampere, 6 = Cavium/Marvell, 7 = Fujitsu, 8 = HiSilicon)
u16 flags
u16 dispatchWidth  micro-ops dispatched per cycle
u16 unitCount      execution units: UNIT[firstUnit .. firstUnit + unitCount - 1]
u32 firstUnit
u32 reserved
```

### 6.4 FORM: `F × 8` bytes

```
u32 nameStr   (stable mnemonic-style name, for example "ADD_X_SHIFTED_LSL0", "VPADDD_YMM_YMM_M256")
u32 srcRef    (STRS offset: the source identifier, for example a uops.info string or an Arm encoding ID; 0 if none)
```

### 6.5 PLAN: `K × 16` bytes (amended)

```
u32 nameStr
u16 encoding     (§5.3)
u16 flags
u32 denominator  (FIXED planes; 1 otherwise)
u32 reserved
```

### 6.6 MRMP (x86): 768 bytes

`bit[class][map][opcode]` with dimensions 3 × 8 × 256, laid out as 96 × 32-byte bitmaps. A set bit means the opcode is followed by a ModRM byte. Special cases (for example VEX 0F 77) are encoded in the data. (amended) `BuildTables` derives it from the disassembler: an opcode has a ModRM byte if, for some prefixes (legacy 66/F2/F3/REX.W, or every VEX/EVEX W, L and pp) and reg field, its memory forms (`[rip + disp32]`, and `[rbx + 8*rcx + disp8]` for what needs a SIB, such as AMX) and register form differ in whether they decode or in length; without one, the byte after the opcode is an immediate or the next instruction, whose value changes neither. 1,110 opcodes have one.

### 6.7 CPUM: ordered entries, 16 bytes each; the first match wins

```
x86:  u8 vendor, u8 family, u8 modelLo, u8 modelHi,
      u8 steppingLo, u8 steppingHi, u8 hybridCoreType (0 = any, 0x20 Atom, 0x40 Core),
      u8 reserved, u16 modelId, u8[6] reserved
A64:  u8 implementer, u8 variantLo, u8 variantHi, u8 reserved,
      u16 partNum, u8 revLo, u8 revHi, u16 modelId, u8[6] reserved
```

Not written by `BuildTables`: `analyse`'s `Microarchitecture` maps the recorded CPU to an LLVM CPU name in Java, because it also uses things a table can't hold (macOS's brand string, `Apple M<n>`, and code translated by Rosetta 2 or qemu), and the agent doesn't record a hybrid core type.

### 6.8 UNIT (amended): `u32 nameStr[U]`

Every model's execution unit names, each model's contiguous (§6.3). Pressure lists index a model's units from 0.

### 6.9 CPUN (amended): entries of 8 bytes

```
u32 nameStr (a CPU name, for example an LLVM -mcpu: "apple-m2"), u16 modelId, u16 reserved
```

Several CPUs may share a model (LLVM gives every Apple core the Cyclone model). Names are unique.

### 6.10 PRES (amended)

```
u32 N            number of pressure lists; list 0 is empty
u32 denominator  cycles are in units of 1/denominator (120)
u32 start[N + 1] list i is entries start[i] .. start[i+1]-1
entry[start[N]]: u16 unit (index into the model's units), u16 cycles
```

Lists are shared between rows and models: a `PRESSURE` cell's model says whose units the list's indices name.

## 7. Lookup (normative)

```
form(key, operands):
    node = rootNodeOffset
    loop:
        h     = u32(node)
        shift = h & 31; width = (h >>> 5) & 15
        v     = (key >>> shift) & ((1 << width) - 1)
        if h & (1 << 9) == 0:                            // dense
            child = u32(node + 4 + 4 * v)
        else:                                            // runs (amended)
            n     = ((h >>> 10) & 0xFF) + 1
            i     = largest i < n with u8(node + 4 + i) <= v   // binary search
            child = u32(node + 4 + align4(n) + 4 * i)
        if child & 0x8000_0000: break
        node = child
    f = child & 0xFFFF
    p = (child >>> 16) & 0xF
    if p != 0 and predicate[p](key, operands):
        f = ALTF[f]
        if p == 6 and predicate[4](key, operands) and ALTF[f] != 0xFFFF: f = ALTF[f]   // x86 (amended)
    return f

cell(form, model, plane):
    row = ROWI[form]
    return ROWS[(row * K + plane) * M + model]
```

`analyse`'s `InstructionCosts.of(text)` looks the specific shape's cell up first and the generic shape's if that is unknown for the model, which gives the same result.

Complexity:

- `form`: O(d) time with d ≤ maxDepth ≤ 32 (typically 4–7). Each step is one shift, one mask and one dependent load; (amended) at a runs node, a binary search of at most `width` steps first.
- `cell`: O(1), two loads.
- x86 canonicalisation: O(L), L ≤ 15.
- (amended) shape lookup: O(log F) string comparisons, after deriving the shapes from the disassembly.
- Space: O(Σ 2^width over distinct nodes + 2F + 2RKM).

## 8. Builder

### 8.1 Inputs

| Arch | Encodings | Latency |
|---|---|---|
| x86 | uops.info `instructions.xml` (gives iform, operands and encoding attributes), cross-checked against Intel XED | uops.info measurements per µarch |
| A64 | Arm machine-readable A64 ISA XML (encoding diagrams, field constraints) | Arm Software Optimization Guides, LLVM scheduling models, independent measurements |

The builder turns each source into a pattern set `(mask, value, form)` over the key space (§3), together with per-(form, model, plane) cells. Each input's provenance is recorded in `PROV`.

(amended) The files built now come from LLVM's scheduling models alone: `analyse/tools/costs/mca.py` runs `llvm-mca --instruction-tables=full` per LLVM CPU over every distinct instruction text of `disassemble`'s test vectors and `analyse`'s recorded listings, and `BuildTables.java` builds forms and rows from those by shape (§8.5). The A64 encodings come from `disassemble`'s `Aarch64Disassembler` rather than Arm's XML: the DAG is derived by enumeration (§8.6), so it agrees with the shape lookup on every word, needs no external data and no pattern sets. uops.info and XED tables remain the x86 sources for a future `TREE`; their licences haven't been checked.

### 8.5 Shape-keyed build (amended)

1. Per CPU, group the costed texts by generic shape; a group's cost is its most common one (ties: the higher latency, then reciprocal throughput). A specific shape gets a cost where its own most common one differs.
2. CPUs whose costs come out identical share a model, named after the first CPU.
3. Forms are every generic and specific shape of any model, sorted as §4.6 says. A specific form's cells on a model without a cost of its own are its generic shape's there.
4. Rows are deduplicated as §8.4 says; so are pressure lists.

### 8.6 A64 DAG by enumeration (amended)

The forms and rows are §8.5's. The DAG maps every word to the form its shape lookup (§7) gives:

1. Decode each of the 2^32 words with `Aarch64Disassembler`. A word it can't decode is `UNKNOWN`; otherwise its form is its specific shape's if that is a form, else its generic shape's, else `UNKNOWN`. The address doesn't matter: branch targets become `L` in both shapes (checked on 3 million random words at two addresses).
2. Words that don't decode are don't-cares: `InstructionCosts` checks an instruction decoded before it looks it up, so their form is unspecified. Without them, invalid logical immediates, W forms with `imm6` bit 5 set and the like would each split the DAG from `UNKNOWN`.
3. Build a reduced decision diagram over 4-bit fields, from bits 28–31 down to bits 0–3. Words are visited in order; every 16 consecutive results at one level (the 16 values of that level's field) become one child word: the shared child when all 16 agree, don't-cares aside, which drops the test, otherwise an interned node `(shift, children)` whose don't-cares take the commonest other child. Hash-consing makes identical subtrees one node. Without don't-cares the diagram is canonical for the function; with them it is deterministic but greedy.
4. The enumeration runs in 2^8 chunks of 2^24 words on a few threads (`TREE_THREADS`, default 4), each with its own interner. The chunk roots are re-interned into one in word order, and the top two levels are built from them.
5. Nodes are written in DFS pre-order from the root, as §8.3 says, all of one width (4 or 8 bits), all dense or all runs nodes. `aarch64.ilx` has byte-wide runs nodes: 4 levels, so `maxDepth` is 4.

Measured, on 8 encoding classes (top bytes `0b 1a 2a 53 8b 9b aa f9`, 2^27 words): 2,295 nodes with 4-bit fields; 2,259 with don't-cares; 1,633 with don't-cares and forms that cost the same on every model merged (which would make form names representatives); fields aligned with A64's registers (5, 5, 6, 5, 3, 4, 4 bits) as many nodes and 2.2 times the bytes. The nodes are where LLVM's printing, and so the shape, depends on field values: shifted or not (`lsl #0` isn't printed), aliases when a register is 31 (`cmp`, `tst`, `mov`, `neg`) or by immediates (`ubfx`/`ubfiz`/`lsl`, `fmadd`/`fmsub` share costs but not names).

Repeated and zero registers (`eor W'1, W'1, W'1`, `XZR` operands) are fields with values like any other, so the enumeration resolves them without predicates (§4.4), at the cost of more nodes where the registers are compared. `ALTF` is all `0xFFFF`.

### 8.7 x86 DAG by enumeration (amended)

The forms and rows are §8.5's. x86 instructions can't be enumerated, so the DAG is over the 2^32 canonical keys (§3.2), each encoded back to bytes (`X86Key.encode`) and decoded:

1. `MRMP` is derived first (§6.6).
2. For each key, canonical bytes are encoded with several register assignments, decoded with `X86Disassembler` and kept if they give that key back:
   - reg and rm with and without their high bit;
   - vvvv in {0, 3, 5, 13, reg, rm, ...};
   - memory operands `[base]`, `[base + disp8]`, `[rbx + 8*rcx (+ disp8)]`, `[rip + disp32]`;
   - immediates filled with 0x10, else 0, 1 or 0xff where 0x10 gives no form, since a comparison's predicate is part of its mnemonic.
   
   A cheap probe of two to four assignments skips the 99.9% of keys that aren't instructions, which are don't-cares.
3. A key's form is the commonest among its assignments where no predicate holds. Where an assignment with equal registers has another form, the leaf gets the predicate (§4.4, 1-6) whose result matches most assignments, using fixed alternates:
   - a generic form's alternate is its specific form with repeated registers and nothing else specific, the most repeats first;
   - a specific form named as its generic has that generic as its alternate.
   
   6,568 leaves have predicates; 4,392 keys have assignments no predicate separates exactly.
4. The DAG is built as §8.6's, with 4-bit fields and dense nodes in `x86_64.ilx` (depth 8): 5.5 million keys in about 10 minutes on 4 threads.

It agrees with shape lookup on all but 2 of the 11,860 instructions of `analyse`'s x86 C2 listings. Where it doesn't on other inputs (LLVM's vectors, random bytes), it is because of what the key leaves out: immediates (compare predicates folded into mnemonics, forms LLVM costed for one immediate), the SIB scale, prefixes that change nothing and segment overrides, which shape lookup has no form for. `analyse/FORM-LOOKUP.md` counts them.

### 8.2 Form assignment

1. Begin with one form per source instruction variant.
2. Split a form further when timing on any model depends on a key-visible field. Example: A64 ADD shifted register with imm6 = 0 vs imm6 ≠ 0.
3. Do **not** merge forms that have identical timing. Deduplication happens at the row level (§8.4), so form names stay meaningful.
4. Create alternate forms for predicates (§4.4) where the data justifies them, for example `XOR_R64_R64_ZEROIDIOM`.
5. Assign form IDs by sorting forms by name; ID 0 is `UNKNOWN`.

### 8.3 DAG construction

```
build(patterns P, testedMask T):
    if P is empty: return leaf(UNKNOWN)
    C = AND of p.mask over P, minus T                 // bits fixed in every pattern, not yet tested
    if C == 0:
        if every pattern's mask ⊆ T: return leaf(resolve(P))
        C = (union of p.mask over P) minus T          // still need to reject non-matching keys
    choose field (shift, width): the contiguous run in C with width ≤ 8, scored by
        (1) the largest reduction in max |P_child|, then
        (2) the fewest distinct children after hash-consing, then
        (3) the highest shift (deterministic tie-break)
    for v in 0 .. 2^width - 1:
        P_v = patterns p in P that are compatible with field = v
        child[v] = build(P_v, T ∪ field)
    return intern(node(shift, width, child))
```

- **Compatible**: the pattern's mask and value agree with `v` on the bits of the field covered by the mask. A pattern whose mask does not cover part of the field matches every value of those bits.
- **resolve(P)**: if several patterns remain and all their mask bits have been tested, choose the most specific one (largest popcount of mask). If two are tied and have different forms, the build fails: the source has an ambiguity that a human must resolve. For A64, Arm's alias preference rules apply first.
- **intern**: hash-cons on the node's serialized bytes, with child offsets replaced by interned IDs, so identical subtrees are shared.
- **Output order**: nodes are emitted in DFS pre-order from the root, children in index order. This makes the byte layout deterministic and keeps hot top-level nodes adjacent.

### 8.4 Row deduplication

Serialize each form's `K × M` cells and intern the result. Row IDs are assigned in order of first appearance across form IDs 0..F-1. Row 0 is the `UNKNOWN` row.

## 9. Validation

### 9.1 Build-time (the build fails on any error)

- **Pattern round-trip**: for every pattern, look up a sample of keys inside it (all-zero and all-one don't-care bits, plus 64 random fills). Each must return the pattern's form, unless a more specific pattern overrides it.
- **A64 exhaustive or sampled check**: decode ≥ 10⁸ random 32-bit words with ILX and with a reference decoder (LLVM MC). Mnemonic classes must agree; ILX `UNKNOWN` must correspond to reference undefined or out of scope.
- **x86 corpus check**: run the canonicaliser and DAG over instruction streams from real binaries (JDK `libjvm.so`, compiled JIT dumps) and compare against XED iforms.
- **Cell round-trip**: every source datum read back through `cell()` must equal its encoded value.
- **Determinism**: two builds from the same inputs must produce byte-identical files.

(amended) For the A64 DAG (§8.6): it agrees with the shape lookup on every word that decodes by construction, since it is built from that lookup's result on every word. `DecodeTreeTest` checks the construction exhaustively on 8- and 16-bit keys, with don't-cares and fields of other widths, and `LatencyIndexTest` the reader's walk, through `TREE` and `FORM`, against the builder's on every key of a 16-bit tree, and that cyclic, out-of-range and wrongly predicated trees are rejected.

(amended) For the x86 DAG (§8.7): `X86KeyTest` checks canonicalisation and that `X86Key.encode` gives every key back; `LatencyIndexTest` walks an x86 tree with predicates against the builder's. `LatencyIndexTest` also checks determinism (forms given in two orders give the same bytes), round trips, rounding, damaged files and unknown sections.

(amended) When shape-keyed files (§4.6, withdrawn) replaced per-model text tables: When the files replaced per-model text tables, every one of the 1.47 million texts llvm-mca costed, on each of 75 CPUs, costed the same through `InstructionCosts` as before, fractions within 0.0034 of a cycle (llvm-mca's printing), except 58 latencies above 255 cycles, now saturated.

### 9.2 Open-time

The reader checks magic, version and CRC, and that every section lies within bounds. It then checks the §4.5 invariants. Checking the DAG takes O(nodes) and runs once.(amended) Files without `TREE` and `FORM`, or x86 files without `MRMP`, are rejected.

## 10. Java API (reference binding)

(amended) The binding as implemented, `instructive.analyse.ilx.LatencyIndex`, compiles for Java 17, where `java.lang.foreign` (`MemorySegment`, `Arena`, `ValueLayout`) is still an incubator module (final from Java 22). It reads a file's bytes (a classpath resource can't be mapped) and wraps them in a read-only little-endian `ByteBuffer`:

```java
public final class LatencyIndex {
    public static LatencyIndex read(byte[] bytes);           // validates per §9.2
    public String architecture();                            // "x86_64" or "aarch64"
    public int formCount(), modelCount(), planeCount(), rowCount();
    public int planeId(String name);                         // -1 if absent
    public Encoding encoding(int plane);
    public int denominator(int plane);
    public String modelName(int model), modelDescription(int model);
    public int vendor(int model), dispatchWidth(int model);
    public List<String> units(int model);
    public Map<String, Integer> cpus();                      // CPUN

    public int form(Instruction instruction);                // from disassemble's decoding; UNKNOWN if undecoded
    public int formA64(int word);                            // AArch64
    public int formX86(long low, long high, int length);     // x86-64: the instruction's bytes, little-endian
    public String formName(int form);
    public int formNamed(String name);                       // 0 if absent; tests and tools

    public int row(int form);
    public int cell(int form, int model, int plane);         // raw u16 cell
    public int rowCell(int row, int model, int plane);
    public static int value(int cell);
    public static Kind kind(int cell);
    public static boolean saturated(int cell);

    public int pressureLength(int list);                     // PRES
    public int pressureUnit(int list, int i);
    public double pressureCycles(int list, int i);
}
```

`LatencyIndexWriter` writes such files, given a `DecodeTree` (`tree`), for x86 the `MRMP` bitmap (`modRmPresence`) and the alternates (`alternates`). `form(Instruction)` takes the word or bytes from `Instruction.word()`/`encodingLow()`/`encodingHigh()`, which `disassemble`'s decoders fill in. `InstructionCosts` reads `aarch64.ilx` and `x86_64.ilx` from the classpath once and makes each row's `Cost` the first time a model needs it.

The draft's binding, for files with a DAG:

```java
public final class LatencyIndex implements AutoCloseable {
    public static LatencyIndex open(Path file);              // FileChannel.map(READ_ONLY) in a shared Arena; validates per §9.2
    public Arch arch();
    public int modelCount();
    public OptionalInt modelId(String name);
    public OptionalInt modelFor(CpuIdentity cpu);           // CPUM lookup
    public int planeId(String name);                         // -1 if absent

    public int formA64(int insn);                            // AArch64
    public int formX86(MemorySegment code, long offset);     // x86-64; reads ≤ 15 bytes, bounds-checked
    public String formName(int form);

    public short cell(int form, int model, int plane);       // raw u16 cell
    public static int value(short cell);
    public static Kind kind(short cell);
    public static boolean saturated(short cell);
}
```

- Every instance method is thread-safe and allocation-free, except the methods returning `String` or `Optional*`.
- `formX86` keeps `OperandInfo` in locals, with no allocation.
- Segment reads use `ValueLayout.JAVA_INT` / `JAVA_SHORT` (aligned, little-endian, via `withOrder`).

## 11. Expected sizes

(amended) The files `BuildTables` writes from LLVM 23.1.7 (KB here are 1,024 bytes):

| | x86-64 (`x86_64.ilx`) | AArch64 (`aarch64.ilx`) |
|---|---|---|
| models (CPUs) | 14 (34) | 20 (41) |
| `TREE` | 4-bit dense nodes, 10,291, depth 8 | 8-bit runs nodes, 6,614, depth 4 |
| **File** | **1,728 KB (295 KB deflated)** | **1,330 KB (185 KB)** |
| lookup | 44-68 ns (key included) | 52 ns |

`analyse/FORM-LOOKUP.md` compares these with the other node layouts and with shape lookup, and explains the choice. What follows are the measurements that led there.

(amended) The withdrawn shape-keyed files (§4.6):

| | x86-64 | AArch64 |
|---|---|---|
| models (CPUs) | 14 (34) | 20 (41) |
| forms F | 17,035 | 5,597 |
| rows R | 1,877 | 827 |
| SHAP | 549 KB (68 KB deflated) | 119 KB (21 KB) |
| ROWS (K = 5) | 257 KB (34 KB) | 162 KB (20 KB) |
| ROWI + ALTF | 67 KB (9 KB) | 22 KB (3 KB) |
| PRES | 34 KB (10 KB) | 16 KB (4 KB) |
| **File** | **911 KB (124 KB deflated)** | **326 KB (52 KB)** |

That is 177 KB deflated in all, where the per-model gzipped text tables they replaced took 1,144 KB.

(amended) The AArch64 file with a DAG (§8.6, 4-bit fields, no don't-cares), same models and rows: 15,983 nodes of depth 8, `TREE` 1,061 KB, `FORM` and its names in `STRS` replacing `SHAP`, the file 1,431 KB (210 KB deflated, against 52 KB keyed by shape). With don't-cares, from one enumeration building every variant (`AARCH64_TREE=8,8d,4,4d,shape`), all agreeing with the shape lookup on 5 million random words:

| AArch64 forms found by | nodes | depth | `TREE` | file | deflated | lookup |
|---|---|---|---|---|---|---|
| `SHAP` | — | — | — | 326 KB | 52 KB | 3,970 ns |
| `TREE`, 4-bit dense nodes | 14,635 | 8 | 972 KB | 1,341 KB | 203 KB | 22 ns |
| `TREE`, 4-bit runs nodes | 14,635 | 8 | 611 KB | 981 KB | 194 KB | 60 ns |
| `TREE`, 8-bit dense nodes | 6,614 | 4 | 6,640 KB | 7,009 KB | 213 KB | 14 ns |
| **`TREE`, 8-bit runs nodes (`aarch64.ilx`)** | 6,614 | 4 | 961 KB | 1,330 KB | 181 KB | 52 ns |

Lookups are `formA64` on a million decodable random words (M2, one thread). Byte-wide nodes have 256 values but 6.1 distinct children and 28.7 runs on average, so runs nodes take the section from 6.6 MB to under 1 MB, and deflate a little better than dense ones. They are the balance of jar size, memory (1.3 MB read once) and speed. A runs lookup binary-searches until at most 8 runs are left, then counts those in one 8-byte load (16-bit SWAR lanes): about 3.5 times a dense node's single load, because each search step waits for the previous one's load. A branch-free search made no difference (mispredictions aren't the cost); counting a whole node's starts SWAR-wise took 133 ns, as hot nodes have many runs. Merging forms that cost the same everywhere would shrink every DAG by about 30% (§8.6).

The draft's estimates, for `TREE` files:

Assumptions: M ≈ 25, K = 2. F is about 15 k for x86 and about 5 k for A64.

| Section | x86 | AArch64 |
|---|---|---|
| TREE | ~80–120 KB | ~40–60 KB |
| ROWI + ALTF | ~60 KB | ~20 KB |
| ROWS (R ≈ 3 k / 1 k) | ~300 KB | ~100 KB |
| FORM + STRS | ~400 KB | ~120 KB |
| **Total** | **~0.8–0.9 MB** | **~0.3 MB** |

The hot path (TREE, ROWI, ROWS) is about 0.5 MB for x86 and about 0.17 MB for AArch64. Doubling K or M changes only ROWS.

## 12. Open questions

1. **Plane definitions**: is `REG_MAX` the right primary plane for the profiler, or is a per-operand-pair plane needed in v1?
2. **x86 load latency by displacement**: should `addr` distinguish disp < 2048 (Intel's 4-cycle pointer-chasing case)? This would need one more key bit; bit 31 could be repurposed if masking proves timing-irrelevant.
3. **A64 data coverage**: which cores have enough data to include, and should forms with no data at all be kept (rows all `UNKNOWN`) or collapsed into form 0?
4. **APX (REX2 / MAP4)**: needed before Intel ships APX-capable parts; key layout v2 would widen to 40 bits or use map 4.
5. **SVE**: where latency depends on vector length, should it be modelled per model (a fixed VL per core) or as a plane?
6. (amended) **What the x86 key loses.** The LLVM-derived tables have specific x86 shapes that keep immediates (216 entries: `vmpsadbw` by immediate, zeroing idioms such as `vpsubb XMM'1, XMM'1, XMM'1`) and addressing structure (176 entries), and the key has no immediates and keeps only whether `ModRM.mod == 3`, not the displacement's size: a three-component `lea` costs more than a two-component one on Intel cores. (resolved in part) The key now keeps whether there is a displacement (§3.2) and the x86 DAG is built (§8.7). What it still loses (immediates, SIB scale; `analyse/FORM-LOOKUP.md` counts each) would need a per-form immediate table or more key bits, and matters on 2 of 11,860 C2 instructions.
7. (amended; decided: `TREE` for both, `analyse/FORM-LOOKUP.md`) **Where TREE pays.** Shape lookup needs the instruction disassembled and its shapes derived from text; a DAG reads the bytes, 75 times faster with runs nodes (§11), though disassembling still costs about 1.4 µs per word. It doesn't pay in size: `FORM` still names every form, and the A64 DAG derived from the disassembler is 4 times the shape-keyed file deflated (§11), because a form per shape makes the DAG test every field value LLVM prints differently. A smaller DAG needs coarser forms (one per row, or per encoding class with predicates for the costs that differ), which gives up the shape names, or nodes of varying width and shift chosen per subtree (§8.3's scoring), which the enumeration doesn't do.
