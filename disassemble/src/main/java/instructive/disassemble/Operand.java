package instructive.disassemble;

/**
 * One operand of a decoded instruction, as the decoder knows it: registers, immediates and
 * addresses as values, so analyses read them without parsing text. Each is one piece of the
 * instruction's text at the top level, between the commas that separate operands: {@code
 * ldr x0, [x1, #0x8]!} has a {@link Register} and a {@link Memory}, {@code add x0, x1, x2,
 * lsl #2} three registers and a {@link Shift}, and a post-indexed {@code [x1], #0x8} is a
 * memory operand followed by an immediate. Text is made only when asked for ({@link
 * #appendTo}): the operands joined by {@code ", "} are the instruction's operand text.
 *
 * <p>Instances are immutable. Registers, and small immediates, are shared, so decoding
 * allocates little per instruction.
 */
public sealed interface Operand
        permits Operand.Register, Operand.Immediate, Operand.Memory, Operand.Shift, Operand.Label, Operand.Word,
                Operand.RegisterList, Operand.Pointer, Operand.Masked {

    /** Appends this operand's text to {@code text}. */
    void appendTo(StringBuilder text);

    /** This operand's text. */
    default String text() {
        StringBuilder text = new StringBuilder();
        appendTo(text);
        return text.toString();
    }

    /**
     * A register, as written: {@code name} ({@code x5}, {@code wzr}, {@code sp}, {@code v3},
     * {@code z3}, {@code p0}) and what follows it ({@code .16b}, {@code .s[1]}, {@code /m}).
     * Architectures intern them, so they compare by identity.
     *
     * @param name      the register's name as written, without any suffix
     * @param suffix    an arrangement, element type, lane or predication, or empty
     * @param canonical the register it names whatever its width or view, as
     *                  {@link RegisterModel} calls it ({@code x5} for {@code w5}, {@code v3}
     *                  for {@code q3} or {@code z3}), or null for a zero register
     * @param bank      what kind of register, as the architecture classifies them (AArch64:
     *                  the first letter of the name, {@code 'x'} for {@code sp})
     * @param number    its number within the bank (31 for AArch64's {@code sp} and zero
     *                  registers)
     * @param lane      the lane selected ({@code v1.s[2]}: 2), or -1
     */
    final class Register implements Operand {
        private final String name;
        private final String suffix;
        private final String canonical;
        private final char bank;
        private final int number;
        private final int lane;
        private final String text;

        public Register(String name, String suffix, String canonical, char bank, int number, int lane) {
            this.name = name;
            this.suffix = suffix;
            this.canonical = canonical;
            this.bank = bank;
            this.number = number;
            this.lane = lane;
            this.text = suffix.isEmpty() ? name : name + suffix;
        }

        public String name() {
            return name;
        }

        public String suffix() {
            return suffix;
        }

        public String canonical() {
            return canonical;
        }

        public char bank() {
            return bank;
        }

        public int number() {
            return number;
        }

        public int lane() {
            return lane;
        }

        @Override
        public void appendTo(StringBuilder out) {
            out.append(text);
        }

        @Override
        public String text() {
            return text;
        }

        @Override
        public String toString() {
            return text;
        }
    }

    /** How an immediate is written. */
    @FunctionalInterface
    interface Format {
        void append(long value, StringBuilder text);
    }

    /**
     * An immediate: {@code #0x10}, {@code #-0x8}, {@code #3}, {@code #1.00000000}.
     *
     * @param value  its value (for a format that encodes something else, such as AArch64's
     *               8-bit floating point immediates, the encoding)
     * @param format how it is written
     */
    record Immediate(long value, Format format) implements Operand {
        /** {@code #0x...}, the value's bits as unsigned hex. */
        public static final Format HEX = (value, text) -> text.append("#0x").append(Long.toHexString(value));
        /** {@code #0x...} or {@code #-0x...}. */
        public static final Format SIGNED_HEX = (value, text) -> {
            if (value < 0) {
                text.append("#-0x").append(Long.toHexString(-value));
            } else {
                text.append("#0x").append(Long.toHexString(value));
            }
        };
        /** {@code #3}, {@code #-1}. */
        public static final Format DECIMAL = (value, text) -> text.append('#').append(value);
        /** {@code 0x...}, the value's bits as unsigned hex, without a {@code #} (x86). */
        public static final Format BARE_HEX = (value, text) -> text.append("0x").append(Long.toHexString(value));
        /** {@code 0x...} or {@code -0x...}, without a {@code #} (x86). */
        public static final Format BARE_SIGNED_HEX = (value, text) -> {
            if (value < 0) {
                text.append("-0x").append(Long.toHexString(-value));
            } else {
                text.append("0x").append(Long.toHexString(value));
            }
        };

        private static final int CACHED = 256;
        private static final Immediate[] HEXES = cache(HEX);
        private static final Immediate[] DECIMALS = cache(DECIMAL);
        private static final Immediate[] BARE_HEXES = cache(BARE_HEX);

        private static Immediate[] cache(Format format) {
            Immediate[] cache = new Immediate[CACHED];
            for (int i = 0; i < CACHED; i++) {
                cache[i] = new Immediate(i, format);
            }
            return cache;
        }

        /** {@link #HEX}, shared for small values. */
        public static Immediate hex(long value) {
            return value >= 0 && value < CACHED ? HEXES[(int) value] : new Immediate(value, HEX);
        }

        /** {@link #SIGNED_HEX}, shared for small values. */
        public static Immediate signedHex(long value) {
            return value >= 0 && value < CACHED ? HEXES[(int) value] : new Immediate(value, SIGNED_HEX);
        }

        /** {@link #DECIMAL}, shared for small values. */
        public static Immediate decimal(long value) {
            return value >= 0 && value < CACHED ? DECIMALS[(int) value] : new Immediate(value, DECIMAL);
        }

        /** {@link #BARE_HEX}, shared for small values. */
        public static Immediate bareHex(long value) {
            return value >= 0 && value < CACHED ? BARE_HEXES[(int) value] : new Immediate(value, BARE_HEX);
        }

        /** {@link #BARE_SIGNED_HEX}, shared for small values. */
        public static Immediate bareSignedHex(long value) {
            return value >= 0 && value < CACHED ? BARE_HEXES[(int) value] : new Immediate(value, BARE_SIGNED_HEX);
        }

        /**
         * Whether it is an integer written in hex or decimal ({@code #0x10}, {@code #-0x8},
         * {@code #16}, x86's {@code 0x10}).
         */
        public boolean isInteger() {
            return format == HEX || format == SIGNED_HEX || format == DECIMAL || format == BARE_HEX
                    || format == BARE_SIGNED_HEX;
        }

        /**
         * Whether it is an integer written without a sign ({@code #0x10}, {@code #16}): any
         * value in hex, which is written as its unsigned bits, or a value of at least 0.
         */
        public boolean isUnsignedInteger() {
            return format == HEX || format == BARE_HEX
                    || (format == SIGNED_HEX || format == DECIMAL || format == BARE_SIGNED_HEX) && value >= 0;
        }

        /** Whether it is written in hex, signed or not ({@code #0x10}, {@code #-0x8}). */
        public boolean isHex() {
            return format == HEX || format == SIGNED_HEX || format == BARE_HEX || format == BARE_SIGNED_HEX;
        }

        @Override
        public void appendTo(StringBuilder text) {
            format.append(value, text);
        }

        @Override
        public String toString() {
            return text();
        }
    }

    /**
     * A memory operand, {@code [base]}, {@code [base, offset]}, {@code [base, offset, extend]},
     * with {@code !} after it when pre-indexed. A post-indexed address is {@code [base]}
     * followed by the operand it is advanced by.
     *
     * @param base        the base register
     * @param offset      an immediate or index register, or null
     * @param extend      the index's shift or extension ({@code lsl #3}, {@code sxtw}) or
     *                    another qualifier ({@code mul vl}), or null
     * @param preIndexed  whether the base is updated before the access ({@code !})
     */
    record Memory(Register base, Operand offset, Operand extend, boolean preIndexed) implements Operand {
        @Override
        public void appendTo(StringBuilder text) {
            text.append('[');
            base.appendTo(text);
            if (offset != null) {
                text.append(", ");
                offset.appendTo(text);
            }
            if (extend != null) {
                text.append(", ");
                extend.appendTo(text);
            }
            text.append(']');
            if (preIndexed) {
                text.append('!');
            }
        }

        @Override
        public String toString() {
            return text();
        }
    }

    /**
     * A shift, extension or multiplier: {@code lsl #12}, {@code sxtw #2}, {@code uxtw},
     * {@code mul #0x3}.
     *
     * @param operation the operation's name
     * @param amount    the amount, or null if none is written
     */
    record Shift(String operation, Immediate amount) implements Operand {
        @Override
        public void appendTo(StringBuilder text) {
            text.append(operation);
            if (amount != null) {
                text.append(' ');
                amount.appendTo(text);
            }
        }

        /** The amount, or 0 if none is written. */
        public long amountValue() {
            return amount == null ? 0 : amount.value();
        }

        @Override
        public String toString() {
            return text();
        }
    }

    /** A code address, a branch's target or a literal's: {@code 0x1234}. */
    record Label(long address) implements Operand {
        @Override
        public void appendTo(StringBuilder text) {
            text.append("0x").append(Long.toUnsignedString(address, 16));
        }

        @Override
        public String toString() {
            return text();
        }
    }

    /**
     * Anything else, written as it is: a condition ({@code eq}), a barrier option ({@code ish}),
     * a prefetch operation, a system register, a vector pattern, or the bits of a word that
     * couldn't be decoded.
     */
    record Word(String text) implements Operand {
        @Override
        public void appendTo(StringBuilder out) {
            out.append(text);
        }

        @Override
        public String toString() {
            return text;
        }
    }

    /**
     * A list of registers, {@code { v0.16b, v1.16b }}, with the lane it selects in each
     * ({@code { v0.s, v1.s }[1]}) if any.
     *
     * @param registers the registers, in order; not to be changed
     * @param lane      the lane, or -1
     */
    record RegisterList(Register[] registers, int lane) implements Operand {
        @Override
        public void appendTo(StringBuilder text) {
            text.append("{ ");
            for (int i = 0; i < registers.length; i++) {
                if (i > 0) {
                    text.append(", ");
                }
                registers[i].appendTo(text);
            }
            text.append(" }");
            if (lane >= 0) {
                text.append('[').append(lane).append(']');
            }
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof RegisterList list && lane == list.lane
                    && java.util.Arrays.equals(registers, list.registers);
        }

        @Override
        public int hashCode() {
            return 31 * java.util.Arrays.hashCode(registers) + lane;
        }

        @Override
        public String toString() {
            return text();
        }
    }

    /**
     * An x86 memory operand: {@code qword ptr fs:[rbx + 8*rcx - 0x10]}, {@code [rip + 0x20]},
     * {@code dword ptr [0x1000]}, with a broadcast after it ({@code {1to16}}).
     *
     * @param size         the bytes accessed as the size keyword gives them ({@code byte}
     *                     1 ... {@code zmmword} 64, {@code tbyte} 10, {@code fword} 6), or 0
     *                     for none ({@code lea}, or an access of no fixed size)
     * @param segment      a segment override ({@code fs}), or null
     * @param base         the base register ({@code rip} included), or null
     * @param index        the index register ({@code riz} for an empty SIB index, a vector
     *                     register for VSIB), or null
     * @param scale        the index's scale, 1, 2, 4 or 8
     * @param displacement the displacement
     * @param broadcast    the broadcast written after it, or empty
     */
    record Pointer(int size, String segment, Register base, Register index, int scale, long displacement,
            String broadcast) implements Operand {

        /** The size keyword's name, with its {@code ptr}: {@code "qword ptr "}, or empty. */
        public static String sizeName(int size) {
            return switch (size) {
                case 1 -> "byte ptr ";
                case 2 -> "word ptr ";
                case 4 -> "dword ptr ";
                case 8 -> "qword ptr ";
                case 16 -> "xmmword ptr ";
                case 32 -> "ymmword ptr ";
                case 64 -> "zmmword ptr ";
                case 10 -> "tbyte ptr ";
                case 6 -> "fword ptr ";
                default -> "";
            };
        }

        @Override
        public void appendTo(StringBuilder text) {
            text.append(sizeName(size));
            if (segment != null) {
                text.append(segment).append(':');
            }
            appendAddress(text, false);
            text.append(broadcast);
        }

        /**
         * Appends the bracketed address, {@code [rbx + 8*rcx - 0x10]}, with each register
         * written as {@code _} if {@code placeholders}.
         */
        public void appendAddress(StringBuilder text, boolean placeholders) {
            text.append('[');
            boolean any = false;
            if (base != null) {
                text.append(placeholders ? "_" : base.name());
                any = true;
            }
            if (index != null) {
                if (any) {
                    text.append(" + ");
                }
                if (scale != 1 || base == null) {
                    text.append(scale).append('*');
                }
                text.append(placeholders ? "_" : index.name());
                any = true;
            }
            if (any) {
                if (displacement != 0) {
                    text.append(displacement < 0 ? " - 0x" : " + 0x").append(Long.toHexString(Math.abs(displacement)));
                }
            } else {
                Immediate.BARE_SIGNED_HEX.append(displacement, text);
            }
            text.append(']');
        }

        /** The bracketed address alone: {@code [rbx + 8*rcx - 0x10]}. */
        public String address() {
            StringBuilder text = new StringBuilder();
            appendAddress(text, false);
            return text.toString();
        }

        @Override
        public String toString() {
            return text();
        }
    }

    /**
     * An AVX-512 operand under a mask, {@code zmm0 {k1} {z}}, or a mask on its own,
     * {@code {k1}}.
     *
     * @param operand the operand masked, or null for a mask alone
     * @param mask    the mask register
     * @param zeroing whether masked-off elements are zeroed ({@code {z}}) rather than kept
     */
    record Masked(Operand operand, Register mask, boolean zeroing) implements Operand {
        @Override
        public void appendTo(StringBuilder text) {
            if (operand != null) {
                operand.appendTo(text);
                text.append(' ');
            }
            text.append('{');
            mask.appendTo(text);
            text.append('}');
            if (zeroing) {
                text.append(" {z}");
            }
        }

        @Override
        public String toString() {
            return text();
        }
    }
}
