package instructive.disassemble;

import java.util.OptionalLong;

/**
 * One decoded machine instruction.
 *
 * @param address      where the instruction is
 * @param length       its size in bytes
 * @param mnemonic     the mnemonic, using the architecture's preferred aliases, or
 *                     {@code .word} or {@code .byte} if it couldn't be decoded
 * @param operands     the operands as text, possibly empty
 * @param kind         what the instruction does
 * @param branchTarget the destination of a direct branch or call
 * @param encodingLow  the instruction's first 8 bytes, little-endian (an AArch64 word in the
 *                     low 32 bits), zero past its length
 * @param encodingHigh its bytes 8 to 15 (x86's longest), little-endian
 */
public record Instruction(long address, int length, String mnemonic, String operands, InstructionKind kind,
        OptionalLong branchTarget, long encodingLow, long encodingHigh) {

    /** An instruction without its encoding (all zero). */
    public Instruction(
            long address, int length, String mnemonic, String operands, InstructionKind kind, OptionalLong branchTarget) {
        this(address, length, mnemonic, operands, kind, branchTarget, 0, 0);
    }

    /** This instruction with the encoding of the {@code length()} bytes of {@code code} at {@code offset}. */
    public Instruction withEncoding(byte[] code, int offset) {
        long low = 0;
        long high = 0;
        for (int i = 0; i < Math.min(length, 16) && offset + i < code.length; i++) {
            long b = code[offset + i] & 0xFFL;
            if (i < 8) {
                low |= b << (8 * i);
            } else {
                high |= b << (8 * (i - 8));
            }
        }
        return new Instruction(address, length, mnemonic, operands, kind, branchTarget, low, high);
    }

    /** The first four bytes of the encoding, little-endian: an AArch64 instruction's word. */
    public int word() {
        return (int) encodingLow;
    }

    /** Byte {@code i} of the encoding, 0 to 15. */
    public int encodedByte(int i) {
        return (int) ((i < 8 ? encodingLow >>> (8 * i) : encodingHigh >>> (8 * (i - 8))) & 0xFF);
    }

    public boolean isDecoded() {
        return kind != InstructionKind.UNKNOWN && !".word".equals(mnemonic) && !".byte".equals(mnemonic);
    }

    /** The instruction as assembly text, e.g. {@code ldr x0, [x1, #0x8]}. */
    public String text() {
        return operands.isEmpty() ? mnemonic : mnemonic + " " + operands;
    }

    @Override
    public String toString() {
        return String.format("0x%x: %s", address, text());
    }
}
