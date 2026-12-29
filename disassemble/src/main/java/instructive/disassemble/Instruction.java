package instructive.disassemble;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * One decoded machine instruction.
 *
 * <p>Its operands are {@link Operand}s where the decoder gives them (AArch64), so analyses
 * read registers, immediates and addresses without parsing; their text is made only when
 * {@link #operands()} or {@link #text()} asks for it. A decoder that doesn't (x86, for now)
 * gives the text instead, and then {@link #hasOperandList()} is false.
 */
public final class Instruction {

    private static final Operand[] NO_OPERANDS = {};

    private final long address;
    private final int length;
    private final String mnemonic;
    // The operands, or null if only their text is known.
    private final Operand[] operandList;
    // Their text: made from operandList when first asked for, if there is one.
    private String operands;
    private final InstructionKind kind;
    private final OptionalLong branchTarget;
    private final long encodingLow;
    private final long encodingHigh;

    /**
     * An instruction whose operands are known only as text.
     *
     * @param address      where the instruction is
     * @param length       its size in bytes
     * @param mnemonic     the mnemonic, using the architecture's preferred aliases, or
     *                     {@code .word} or {@code .byte} if it couldn't be decoded
     * @param operands     the operands as text, possibly empty (then the operand list is
     *                     known: empty)
     * @param kind         what the instruction does
     * @param branchTarget the destination of a direct branch or call
     * @param encodingLow  the instruction's first 8 bytes, little-endian (an AArch64 word in
     *                     the low 32 bits), zero past its length
     * @param encodingHigh its bytes 8 to 15 (x86's longest), little-endian
     */
    public Instruction(long address, int length, String mnemonic, String operands, InstructionKind kind,
            OptionalLong branchTarget, long encodingLow, long encodingHigh) {
        this(address, length, mnemonic, operands.isEmpty() ? NO_OPERANDS : null, operands, kind, branchTarget,
                encodingLow, encodingHigh);
    }

    /** An instruction whose operands are known only as text, without its encoding (all zero). */
    public Instruction(
            long address, int length, String mnemonic, String operands, InstructionKind kind, OptionalLong branchTarget) {
        this(address, length, mnemonic, operands, kind, branchTarget, 0, 0);
    }

    /**
     * An instruction with its operands, {@code operands} (owned by the instruction from now
     * on: not to be changed); otherwise as {@link #Instruction(long, int, String, String,
     * InstructionKind, OptionalLong, long, long)}.
     */
    public Instruction(long address, int length, String mnemonic, Operand[] operands, InstructionKind kind,
            OptionalLong branchTarget, long encodingLow, long encodingHigh) {
        this(address, length, mnemonic, Objects.requireNonNull(operands), operands.length == 0 ? "" : null, kind,
                branchTarget, encodingLow, encodingHigh);
    }

    private Instruction(long address, int length, String mnemonic, Operand[] operandList, String operands,
            InstructionKind kind, OptionalLong branchTarget, long encodingLow, long encodingHigh) {
        this.address = address;
        this.length = length;
        this.mnemonic = mnemonic;
        this.operandList = operandList;
        this.operands = operands;
        this.kind = kind;
        this.branchTarget = branchTarget;
        this.encodingLow = encodingLow;
        this.encodingHigh = encodingHigh;
    }

    public long address() {
        return address;
    }

    public int length() {
        return length;
    }

    public String mnemonic() {
        return mnemonic;
    }

    /** The operands as text, possibly empty: made from the operand list when first asked for. */
    public String operands() {
        String text = operands;
        if (text == null) {
            StringBuilder builder = new StringBuilder(32);
            for (int i = 0; i < operandList.length; i++) {
                if (i > 0) {
                    builder.append(", ");
                }
                operandList[i].appendTo(builder);
            }
            text = builder.toString();
            // A benign race: any thread makes the same text.
            operands = text;
        }
        return text;
    }

    /** Whether the operands are known as {@link Operand}s, not only as text. */
    public boolean hasOperandList() {
        return operandList != null;
    }

    /** How many operands, if {@link #hasOperandList()}. */
    public int operandCount() {
        return list().length;
    }

    /** Operand {@code i}, if {@link #hasOperandList()}. */
    public Operand operand(int i) {
        return list()[i];
    }

    /** The operands, if {@link #hasOperandList()}. */
    public List<Operand> operandList() {
        return List.of(list());
    }

    private Operand[] list() {
        if (operandList == null) {
            throw new UnsupportedOperationException("operands known only as text: " + operands);
        }
        return operandList;
    }

    public InstructionKind kind() {
        return kind;
    }

    public OptionalLong branchTarget() {
        return branchTarget;
    }

    public long encodingLow() {
        return encodingLow;
    }

    public long encodingHigh() {
        return encodingHigh;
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
        return new Instruction(address, length, mnemonic, operandList, operands, kind, branchTarget, low, high);
    }

    /** This instruction with the encoding {@code low} and {@code high}. */
    public Instruction withEncoding(long low, long high) {
        return new Instruction(address, length, mnemonic, operandList, operands, kind, branchTarget, low, high);
    }

    /**
     * This instruction at {@code address}, with {@code branchTarget}: the same operands and
     * encoding, so its text still names where it came from.
     */
    public Instruction relocated(long address, OptionalLong branchTarget) {
        return new Instruction(address, length, mnemonic, operandList, operands, kind, branchTarget, encodingLow,
                encodingHigh);
    }

    /** This instruction as {@code kind}, with {@code branchTarget}. */
    public Instruction as(InstructionKind kind, OptionalLong branchTarget) {
        return new Instruction(address, length, mnemonic, operandList, operands, kind, branchTarget, encodingLow,
                encodingHigh);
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
        String text = operands();
        return text.isEmpty() ? mnemonic : mnemonic + " " + text;
    }

    /** Equal when every field is, the operands compared as text. */
    @Override
    public boolean equals(Object other) {
        return other instanceof Instruction that && address == that.address && length == that.length
                && encodingLow == that.encodingLow && encodingHigh == that.encodingHigh && kind == that.kind
                && mnemonic.equals(that.mnemonic) && branchTarget.equals(that.branchTarget)
                && operands().equals(that.operands());
    }

    @Override
    public int hashCode() {
        return Objects.hash(address, length, mnemonic, operands(), kind, branchTarget, encodingLow, encodingHigh);
    }

    @Override
    public String toString() {
        return String.format("0x%x: %s", address, text());
    }

    // Arrays.toString of the operand list, for debugging.
    String describeOperands() {
        return operandList == null ? "\"" + operands + "\"" : Arrays.toString(operandList);
    }
}
