"""Instruction shapes of LLVM's AArch64 text: the mnemonic and each operand's kind, with
register numbers, immediates and addresses abstracted but arrangements, element sizes,
predication, shifts and extends kept. One shape is one encoding form, near enough, so
sampling a few lines per shape keeps every form without millions of near-duplicates."""
import re

TOKENS = [
    (r"\b[xw](?:30|[12]\d|\d)\b", lambda m: m.group(0)[0]),
    (r"\b(?:sp|wsp|xzr|wzr)\b", lambda m: m.group(0)),
    (r"\bz(?:3[01]|[12]\d|\d)(\.[bhsdq])?(\[\d+\])?", lambda m: "z" + (m.group(1) or "") + ("[i]" if m.group(2) else "")),
    (r"\bpn?(?:1[0-5]|\d)\b(\.[bhsdq]|/[zm])?(\[\w+(?:, \d+)?\])?", lambda m: ("pn" if m.group(0).startswith("pn") else "p") + (m.group(1) or "") + ("[i]" if m.group(2) else "")),
    (r"\bv(?:3[01]|[12]\d|\d)(\.\d*[bhsdq])?(\[\d+\])?", lambda m: "v" + (m.group(1) or "") + ("[i]" if m.group(2) else "")),
    (r"\b[bhsdq](?:3[01]|[12]\d|\d)\b", lambda m: m.group(0)[0]),
    (r"\bza\d*[bhsdq]?(?:\.[bhsdq])?", lambda m: re.sub(r"\d+", "", m.group(0))),
    (r"\bp(?:ld|st|li)l[123](?:keep|strm)\b", lambda m: "prfop"),
    (r"\b(?:pow2|vl\d+|mul[34]|all)\b(?! ?})", lambda m: "pattern"),
    (r"#-?(?:0x[0-9a-f]+|[\d.e+-]+)", lambda m: "#i"),
    (r"\b0x[0-9a-f]+\b", lambda m: "addr"),
    (r"\b(?:S\d+_\d+_[Cc]\d+_[Cc]\d+_\d+|c\d+)\b", lambda m: "sysreg"),
]
PATTERN = re.compile("|".join(f"(?:{p})" for p, _ in TOKENS))

def shape(text):
    mnemonic, _, operands = text.partition(" ")
    def replace(m):
        for p, f in TOKENS:
            mm = re.fullmatch(p, m.group(0))
            if mm:
                return f(mm)
        return m.group(0)
    return mnemonic + " " + PATTERN.sub(replace, operands)
