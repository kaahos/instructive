"""Shared by the reference generators: decodes AArch64 words with llvm-objdump and writes
reference lines "hexaddress<TAB>hexword<TAB>text", text being <invalid> where LLVM rejects
the word.

Words are placed at their addresses in sections of a minimal ELF object written here (an
ELF without mapping symbols is all code to llvm-objdump; an assembler would mark .incbin
data with $d and print .word), with --disassemble-zeroes, without which runs of zero words
are skipped. $OBJDUMP names llvm-objdump, by default Xcode's through
xcrun on macOS, else llvm-objdump on PATH. Every extension LLVM knows is decoded: ELF
AArch64 objects disassemble with all features unless --mattr says otherwise."""
import os, re, shutil, struct, subprocess, sys, tempfile

NOP = 0xD503201F
MAX_SPAN = 1 << 24     # bytes per section
MAX_GAP = 1 << 16      # bytes of padding between two words before a new section
MAX_SECTIONS = 60000   # per object file
BATCH = 1 << 22        # words per llvm-objdump run

# Encoding spaces, from the A64 top level decode of op0 (bits 28-25) and, for loads and
# stores, V (bit 26): SME is op0 0000 with bit 31 set, SVE 0010, FP and Advanced SIMD
# data processing x111 and their loads and stores x1x0 with V set; the rest is scalar.
# "fpsimd" includes scalar floating point, which the decoder handles.
SPACES = {
    "all": [(0, 0)],
    "sme": [(0x9E000000, 0x80000000)],
    "sve": [(0x1E000000, 0x04000000)],
    "fpsimd": [(0x0E000000, 0x0E000000), (0x0E000000, 0x0C000000)],
}

def space_of(word):
    op0 = (word >> 25) & 0xF
    if op0 == 0 and word >> 31:
        return "sme"
    if op0 == 0b0010:
        return "sve"
    if op0 & 0b0111 == 0b0111 or (op0 & 0b0101 == 0b0100 and word >> 26 & 1):
        return "fpsimd"
    return "scalar"

def random_word(rng, space):
    """A uniformly random word of a space ("scalar" by rejection)."""
    if space in SPACES:
        mask, value = rng.choice(SPACES[space])
        return rng.getrandbits(32) & ~mask & 0xFFFFFFFF | value
    while True:
        word = rng.getrandbits(32)
        if space_of(word) == space:
            return word

def objdump():
    if "OBJDUMP" in os.environ:
        return os.environ["OBJDUMP"].split()
    if sys.platform == "darwin" and shutil.which("xcrun"):
        return ["xcrun", "llvm-objdump"]
    return ["llvm-objdump"]

def version():
    out = subprocess.run(objdump() + ["--version"], capture_output=True, text=True).stdout
    return out.strip().splitlines()[0] if out.strip() else "?"

def segments(items):
    """Splits (address, word) items into sections: no address twice, at most MAX_SPAN
    bytes each and no gap over MAX_GAP, so sparse addresses aren't padded with megabytes of
    NOPs. Returns lists of (address, word) sorted by address."""
    rounds = []
    for address, word in sorted(items):
        for r in rounds:
            if r[-1][0] != address:
                r.append((address, word))
                break
        else:
            rounds.append([(address, word)])
    out = []
    for r in rounds:
        current = []
        for address, word in r:
            if current and (address - current[0][0] >= MAX_SPAN or address - current[-1][0] > MAX_GAP):
                out.append(current)
                current = []
            current.append((address, word))
        if current:
            out.append(current)
    return out

def elf(sections):
    """A relocatable ELF64 AArch64 object with one SHF_ALLOC|SHF_EXECINSTR section per
    (address, bytes) pair."""
    names = b"\0.shstrtab\0"
    name_offsets = []
    for i in range(len(sections)):
        name_offsets.append(len(names))
        names += b".text.%d\0" % i
    data = b""
    offsets = []
    position = 64
    for _, payload in sections:
        offsets.append(position + len(data))
        data += payload
    strtab_offset = position + len(data)
    data += names
    while (position + len(data)) % 8:
        data += b"\0"
    shoff = position + len(data)
    shnum = len(sections) + 2
    header = b"\x7fELF" + bytes([2, 1, 1, 0]) + bytes(8)
    header += struct.pack("<HHIQQQIHHHHHH", 1, 183, 1, 0, 0, shoff, 0, 64, 0, 0, 64, shnum, shnum - 1)
    shdrs = bytes(64)
    for i, (address, payload) in enumerate(sections):
        shdrs += struct.pack("<IIQQQQIIQQ", name_offsets[i], 1, 6, address, offsets[i], len(payload), 0, 0, 4, 0)
    shdrs += struct.pack("<IIQQQQIIQQ", 1, 3, 0, 0, strtab_offset, len(names), 0, 0, 1, 0)
    return header + data + shdrs

LINE = re.compile(r"^\s*([0-9a-f]+):\s*\t(.*)$")
SECTION = re.compile(r"^Disassembly of section \.text\.(\d+):")

def normalise(text):
    text = re.sub(r"\s+<[^>]*>$", "", text)    # symbolic address annotation
    text = re.sub(r"\s*//.*$", "", text)       # comments such as "// =0x..."
    return re.sub(r"\s+", " ", text).strip()

def disassemble(items):
    """Returns {(address, word): text or "<invalid>"} for (address, word) items."""
    results = {}
    items = list(items)
    batches = []
    for start in range(0, len(items), BATCH):
        sections = segments(items[start:start + BATCH])
        # An ELF section index is 16 bits, with the top 256 reserved.
        batches += [sections[i:i + MAX_SECTIONS] for i in range(0, len(sections), MAX_SECTIONS)]
    for sections in batches:
        payloads = []
        for words in sections:
            base = words[0][0]
            slots = [NOP] * ((words[-1][0] - base) // 4 + 1)
            for address, word in words:
                slots[(address - base) // 4] = word
            payloads.append((base, struct.pack("<%dI" % len(slots), *slots)))
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "words.o")
            with open(path, "wb") as f:
                f.write(elf(payloads))
            out = subprocess.run(objdump() + ["-d", "--disassemble-zeroes", "--no-show-raw-insn", "--no-leading-headers", path],
                                 capture_output=True, text=True, check=True).stdout
        wanted = [{address: word for address, word in words} for words in sections]
        section = None
        for line in out.splitlines():
            m = SECTION.match(line)
            if m:
                section = int(m.group(1))
                continue
            m = LINE.match(line)
            if not m or section is None:
                continue
            address = int(m.group(1), 16)
            word = wanted[section].get(address)
            if word is None:
                continue
            text = normalise(m.group(2))
            results[(address, word)] = "<invalid>" if text == "<unknown>" else text
    missing = [i for i in items if i not in results]
    if missing:
        raise RuntimeError(f"llvm-objdump printed no line for {len(missing)} words, e.g. {missing[0][0]:x} {missing[0][1]:08x}")
    return results

def write(items, out):
    items = list(items)
    results = disassemble(items)
    for address, word in items:
        out.write(f"{address:x}\t{word:08x}\t{results[(address, word)]}\n")

