"""Latency, reciprocal throughput, micro-ops and execution unit pressure of every
instruction text in the inputs, for one LLVM CPU, from llvm-mca's instruction tables.

    python3 mca.py ARCH CPU OUT INPUT...

ARCH is aarch64 or x86_64; INPUTs are test vector files (hexaddress, hex, text) or
analyse listings (bytes, samples, "+offset  text"), whose texts are fed to llvm-mca as
written: the decoders print what llvm-objdump prints, which LLVM's assembler reads back
(direct branch targets aside, which are replaced by a label). OUT gets one line per text
llvm-mca could schedule:

    text<TAB>uops<TAB>latency<TAB>rthroughput<TAB>flags<TAB>unit=pressure,...

flags is l (may load), s (may store), ls or -, and the pressures are llvm-mca's resource
pressure view of the instruction alone: cycles per execution unit, indexed into the
header's unit list, a group's use spread evenly over its units. The first line is
"# cpu CPU dispatch WIDTH units U1,U2,...".

llvm-mca skips lines it can't parse or schedule without saying which, so every line is
followed by a numbered marker instruction: line i's rows are those between markers i - 1
and i, and it is kept only if there is exactly one.
"""
import json
import os
import re
import subprocess
import sys

MCA = os.environ.get("MCA", "/opt/homebrew/opt/llvm/bin/llvm-mca")
# Every extension the AArch64 vectors use, so the assembler parses them; a CPU without
# one has no scheduling information for it and llvm-mca skips the line.
AARCH64_ATTRS = ",".join("+" + a for a in (
    "sve sve2 sve2-bitperm sve2-aes sve2-sha3 sve2-sm4 sme sme2 sme-f64f64 sme-i16i64 lse rcpc rcpc3 "
    "fullfp16 fp16fml dotprod i8mm bf16 crc aes sha2 sha3 sm4 flagm mte cssc mops lse128 the ls64 rdm "
    "complxnum jsconv f64mm f32mm pauth fp8 fp8dot2 fp8dot4 fp8fma lut faminmax predres sb ssbs spe "
    "tme wfxt xs hbc rme d128 lse2 rcpc-immo altnzcv fptoint frint3264 sve-b16b16 sve2p1 sme2p1"
).split())
# Marker i: instructions no compiler emits, recognisable in llvm-mca's printing.
MARKER_BASE = {"aarch64": 0, "x86_64": 0x7A7A0000}
MARKERS = {"aarch64": "movk x7, #{}, lsl #48", "x86_64": "add r13d, {}"}
MARKER_PRINTED = {"aarch64": re.compile(r"movk\tx7, #(\d+), lsl #48"), "x86_64": re.compile(r"add\tr13d, (\d+)")}
# x86 immediates are bare hex too, so there only branches have their targets replaced.
X86_BRANCH = re.compile(r"(?:j\w+|call|loop\w*|xbegin)$")
CHUNK = 1000
# 16-bit and segment register pushes and pops crash llvm-mca 23 after it has taken up to
# 2 GB, and halving a chunk to find them crashes it dozens of times. Compilers don't
# emit them.
# Prefixes the random test vectors put on instructions they mean nothing on: no compiler
# emits them, and they would double the tables.
X86_MEANINGLESS = re.compile(r"(?:addr32|data16) .*|(?:lock )?(?:rep|repne) (?!(?:movs|stos|cmps|scas|lods|ins|outs)\w* ).*"
                             r"|lock (?!(?:add|adc|and|btc|btr|bts|cmpxchg\w*|dec|inc|neg|not|or|sbb|sub|xadd|xchg|xor) ).*")
X86_CRASHES = re.compile(r"(?:\w+ )*(?:push|pop) (?:[a-ds]x|[sd]i|[sb]p|[c-gs]s|r\d+w|word ptr .*)")


def texts(paths):
    seen = []
    known = set()
    for path in paths:
        for line in open(path):
            if line.startswith("#") or not line.strip():
                continue
            fields = line.rstrip("\n").split("\t")
            if len(fields) < 3:
                continue
            text = fields[2]
            if re.match(r"\+0x[0-9a-f]+ ", text):
                text = re.sub(r" <\+0x[0-9a-f]+>$", "", text.split(None, 1)[1].strip())
            # movprfx must be followed by the instruction it prefixes, not a marker.
            if (text and not text.startswith((".word", ".byte", "<invalid>", "movprfx", "movk x7", "add r13d"))
                    and not X86_CRASHES.fullmatch(text) and not X86_MEANINGLESS.fullmatch(text)
                    and text not in known):
                known.add(text)
                seen.append(text)
    return seen


def assemblable(arch, line):
    mnemonic, _, operands = line.partition(" ")
    last = operands.rsplit(", ", 1)[-1]
    if re.fullmatch(r"0x[0-9a-f]+", last) and (arch == "aarch64" or X86_BRANCH.match(mnemonic)):
        return line[: len(line) - len(last)] + "target"
    return line


def mca(arch, cpu, extra, source):
    args = [MCA, "-mtriple=" + arch, "-mcpu=" + cpu] + extra
    if arch == "aarch64":
        args.append("-mattr=" + AARCH64_ATTRS)
    prefix = (".intel_syntax noprefix\n" if arch == "x86_64" else "") + "target:\n"
    # A crash (some odd encodings crash it) would otherwise symbolise its stack trace,
    # which takes far more time and memory than the run.
    env = dict(os.environ, LLVM_DISABLE_SYMBOLIZATION="1", LLVM_DISABLE_CRASH_REPORT="1")
    return subprocess.run(args, input=prefix + source, capture_output=True, text=True, env=env).stdout


def chunk(arch, cpu, lines):
    source = "".join(f"{assemblable(arch, line)}\n{MARKERS[arch].format(MARKER_BASE[arch] + i)}\n"
                     for i, line in enumerate(lines))
    output = mca(arch, cpu, ["--json", "--skip-unsupported-instructions=any", "--instruction-tables=full"], source)
    start = output.find("{")
    if start < 0:
        # llvm-mca crashes on some odd encodings (lock repne ...): halve until the line
        # that crashes it is left on its own, and drop it.
        if len(lines) == 1:
            return [], []
        half = len(lines) // 2
        first, units = chunk(arch, cpu, lines[:half])
        second, more = chunk(arch, cpu, lines[half:])
        return first + second, units or more
    data = json.loads(output[start:])
    region = data["CodeRegions"][0]
    info = region["InstructionInfoView"]["InstructionList"]
    pressure = {}
    for p in region["ResourcePressureView"]["ResourcePressureInfo"]:
        pressure.setdefault(p["InstructionIndex"], []).append((p["ResourceIndex"], p["ResourceUsage"]))
    out = []
    pending = []
    for row, text in enumerate(region["Instructions"]):
        m = MARKER_PRINTED[arch].fullmatch(text)
        if m is None:
            pending.append(row)
            continue
        i = int(m.group(1)) - MARKER_BASE[arch]
        if len(pending) == 1 and 0 <= i < len(lines):
            out.append((lines[i], info[pending[0]], pressure.get(pending[0], [])))
        pending = []
    return out, data["TargetInfo"]["Resources"]


def dispatch_width(arch, cpu):
    m = re.search(r"Dispatch Width:\s+(\d+)", mca(arch, cpu, ["--iterations=1"], "nop\n"))
    return int(m.group(1)) if m else 0


def unit_name(name):
    # Units of a resource with several copies are printed as Name.\x00, Name.\x01...
    return re.sub(r"\.([\x00-\x1f])", lambda m: "." + str(ord(m.group(1))), name)


def main():
    arch, cpu, out_path = sys.argv[1:4]
    probe = subprocess.run([MCA, "-mtriple=" + arch, "-mcpu=" + cpu], input="nop\n", capture_output=True, text=True)
    if "not a recognized processor" in probe.stderr or probe.returncode != 0:
        # Every chunk would fail, and be halved down to single lines.
        sys.exit(f"llvm-mca doesn't know {arch} CPU {cpu}: {probe.stderr.strip()}")
    lines = texts(sys.argv[4:])
    chunks = [lines[i:i + CHUNK] for i in range(0, len(lines), CHUNK)]
    # One llvm-mca at a time: several at once, over many CPUs, have exhausted the
    # machine's memory.
    results = [chunk(arch, cpu, c) for c in chunks]
    units = next((u for _, u in results if u), [])
    with open(out_path, "w") as out:
        out.write(f"# cpu {cpu} dispatch {dispatch_width(arch, cpu)} units {','.join(map(unit_name, units))}\n")
        count = 0
        for rows, _ in results:
            for text, info, pressure in rows:
                flags = ("l" if info["mayLoad"] else "") + ("s" if info["mayStore"] else "") or "-"
                used = ",".join(f"{index}={usage:.4g}" for index, usage in sorted(pressure) if usage)
                out.write(f"{text}\t{info['NumMicroOpcodes']}\t{info['Latency']}\t{info['RThroughput']:.4g}\t"
                          f"{flags}\t{used}\n")
                count += 1
    print(f"{cpu}: {count} of {len(lines)} texts scheduled", file=sys.stderr)


if __name__ == "__main__":
    main()
