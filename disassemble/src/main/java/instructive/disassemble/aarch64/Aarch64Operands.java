package instructive.disassemble.aarch64;

import instructive.disassemble.Instruction;
import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Memory;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand.RegisterList;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AArch64's registers as {@link Register} operands, each made once and shared. Banks are the
 * first letter of the name as written: {@code x} and {@code w} (general; {@code sp} is
 * {@code x}, {@code wsp} {@code w}, both number 31, as are the zero registers), {@code b},
 * {@code h}, {@code s}, {@code d}, {@code q} and {@code v} (floating point and SIMD), {@code z}
 * (SVE vectors), {@code p} (SVE predicates, {@code pn} too). Canonical names are
 * {@link Aarch64RegisterModel}'s: {@code x0}-{@code x30}, {@code sp}, {@code v0}-{@code v31}
 * (for {@code b}..{@code q}, {@code v} and {@code z}), {@code p0}-{@code p15}; null for a zero
 * register.
 */
public final class Aarch64Operands {

    private Aarch64Operands() {
    }

    private static final String[] X_CANONICAL = names("x", 31);
    private static final String[] V_CANONICAL = names("v", 32);
    private static final String[] P_CANONICAL = names("p", 16);

    private static final Register[] X = general('x', false);
    private static final Register[] W = general('w', false);
    private static final Register[] XSP = general('x', true);
    private static final Register[] WSP = general('w', true);
    private static final Register[][] SCALARS = new Register[128][];

    static {
        for (char type : "bhsdq".toCharArray()) {
            Register[] registers = new Register[32];
            for (int i = 0; i < 32; i++) {
                registers[i] = new Register(type + String.valueOf(i), "", V_CANONICAL[i], type, i, -1);
            }
            SCALARS[type] = registers;
        }
    }

    // Registers with a suffix, by bank and suffix (made on first use: suffixes are the
    // decoders' constants, so a lookup allocates nothing).
    private static final ConcurrentHashMap<String, Register[]> V = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Register[]> Z = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Register[]> P = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Register[]> PN = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Register[]> P_TYPED = new ConcurrentHashMap<>();
    // Lanes, by bank and element type: [lane][register].
    private static final ConcurrentHashMap<String, Register[][]> V_LANES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Register[][]> Z_LANES = new ConcurrentHashMap<>();

    private static String[] names(String prefix, int count) {
        String[] names = new String[count];
        for (int i = 0; i < count; i++) {
            names[i] = prefix + i;
        }
        return names;
    }

    private static Register[] general(char bank, boolean stackPointer) {
        Register[] registers = new Register[32];
        for (int i = 0; i < 31; i++) {
            registers[i] = new Register(bank + String.valueOf(i), "", X_CANONICAL[i], bank, i, -1);
        }
        registers[31] = stackPointer ? new Register(bank == 'x' ? "sp" : "wsp", "", "sp", bank, 31, -1)
                : new Register(bank + "zr", "", null, bank, 31, -1);
        return registers;
    }

    /** {@code x<n>}, or {@code xzr} for 31. */
    public static Register x(int n) {
        return X[n];
    }

    /** {@code w<n>}, or {@code wzr} for 31. */
    public static Register w(int n) {
        return W[n];
    }

    /** {@code x<n>}, or {@code sp} for 31. */
    public static Register xsp(int n) {
        return XSP[n];
    }

    /** {@code w<n>}, or {@code wsp} for 31. */
    public static Register wsp(int n) {
        return WSP[n];
    }

    /** {@code x<n>} or {@code w<n>}; 31 is the zero register. */
    public static Register general(int n, boolean wide) {
        return wide ? X[n] : W[n];
    }

    /** {@code x<n>} or {@code w<n>}; 31 is the stack pointer. */
    public static Register generalSp(int n, boolean wide) {
        return wide ? XSP[n] : WSP[n];
    }

    /** {@code w<n>} or {@code x<n>} by name ({@code "w"}, {@code "x"}); 31 is the zero register. */
    public static Register general(String width, int n) {
        return width.equals("x") ? X[n] : W[n];
    }

    /** A scalar floating point or SIMD register: {@code b<n>}, {@code h}, {@code s}, {@code d}, {@code q}. */
    public static Register scalar(char type, int n) {
        return SCALARS[type][n];
    }

    /** {@link #scalar(char, int)} by a one-letter name. */
    public static Register scalar(String type, int n) {
        return SCALARS[type.charAt(0)][n];
    }

    /** {@code v<n>.<arrangement>}, or {@code v<n>} for an empty arrangement. */
    public static Register vector(int n, String arrangement) {
        return suffixed(V, 'v', arrangement)[n];
    }

    /** {@code v<n>.<type>[<lane>]}. */
    public static Register lane(int n, String type, int lane) {
        return lanes(V_LANES, 'v', type, lane)[n];
    }

    /** {@code v<n>.<type>[<lane>]}, the type one letter. */
    public static Register lane(int n, char type, int lane) {
        return lane(n, ELEMENT_TYPES[type], lane);
    }

    private static final String[] ELEMENT_TYPES = new String[128];

    static {
        for (char c : "bhsdq".toCharArray()) {
            ELEMENT_TYPES[c] = String.valueOf(c);
        }
    }

    /** {@code z<n>.<type>}, or {@code z<n>} for an empty type. */
    public static Register z(int n, String type) {
        return suffixed(Z, 'z', type)[n];
    }

    /** {@code z<n>.<type>}, the type one letter. */
    public static Register z(int n, char type) {
        return z(n, ELEMENT_TYPES[type]);
    }

    /** {@code z<n>.<type>[<lane>]}, the type one letter. */
    public static Register zLane(int n, char type, int lane) {
        return zLane(n, ELEMENT_TYPES[type], lane);
    }

    /** {@code z<n>.<type>[<lane>]}. */
    public static Register zLane(int n, String type, int lane) {
        return lanes(Z_LANES, 'z', type, lane)[n];
    }

    /** {@code p<n><suffix>}: {@code p0}, {@code p0.b}, {@code p0/m}, {@code p0/z}. */
    public static Register p(int n, String suffix) {
        return suffixed(P, 'p', suffix)[n];
    }

    /** {@code p<n>.<type>}: {@code p0.b}. */
    public static Register predicate(int n, String type) {
        return suffixed(P_TYPED, 't', type)[n];
    }

    /** {@code pn<n><suffix>}. */
    public static Register pn(int n, String suffix) {
        return suffixed(PN, 'n', suffix)[n];
    }

    // For v and z an element type or arrangement, written after a '.'; for p and pn the
    // suffix as written.
    private static Register[] suffixed(ConcurrentHashMap<String, Register[]> cache, char kind, String key) {
        Register[] registers = cache.get(key);
        if (registers == null) {
            registers = cache.computeIfAbsent(key, k -> make(kind, k));
        }
        return registers;
    }

    private static Register[] make(char kind, String key) {
        int count = kind == 'p' || kind == 'n' || kind == 't' ? 16 : 32;
        Register[] registers = new Register[count];
        for (int i = 0; i < count; i++) {
            registers[i] = switch (kind) {
                case 'v' -> new Register("v" + i, key.isEmpty() ? "" : "." + key, V_CANONICAL[i], 'v', i, -1);
                case 'z' -> new Register("z" + i, key.isEmpty() ? "" : "." + key, V_CANONICAL[i], 'z', i, -1);
                case 'p' -> new Register("p" + i, key, P_CANONICAL[i], 'p', i, -1);
                case 't' -> new Register("p" + i, "." + key, P_CANONICAL[i], 'p', i, -1);
                default -> new Register("pn" + i, key, P_CANONICAL[i], 'p', i, -1);
            };
        }
        return registers;
    }

    private static Register[] lanes(ConcurrentHashMap<String, Register[][]> cache, char bank, String type, int lane) {
        Register[][] lanes = cache.get(type);
        if (lanes == null) {
            lanes = cache.computeIfAbsent(type, t -> new Register[64][]);
        }
        Register[] registers = lanes[lane];
        if (registers == null) {
            registers = new Register[32];
            for (int i = 0; i < 32; i++) {
                registers[i] = new Register(bank + String.valueOf(i), "." + type + "[" + lane + "]", V_CANONICAL[i], bank,
                        i, lane);
            }
            // A benign race: equal registers either way, though not the same instances.
            lanes[lane] = registers;
        }
        return registers;
    }

    // What analyses ask of operands.

    /** Whether {@code operand} is a general register written plainly, {@code w0}-{@code w30} or {@code x0}-{@code x30}. */
    public static boolean isGeneral(Operand operand) {
        return operand instanceof Register register && (register.bank() == 'x' || register.bank() == 'w')
                && register.number() < 31 && register.suffix().isEmpty();
    }

    /** Whether {@code operand} is {@code x0}-{@code x30}. */
    public static boolean isX(Operand operand) {
        return operand instanceof Register register && register.bank() == 'x' && register.number() < 31
                && register.suffix().isEmpty();
    }

    /** Whether {@code operand} is {@code x0}-{@code x30} or {@code sp}. */
    public static boolean isXOrSp(Operand operand) {
        return operand instanceof Register register && register.bank() == 'x' && register.suffix().isEmpty()
                && register.canonical() != null;
    }

    /** Whether {@code operand} is the register written {@code name}, with nothing after it. */
    public static boolean is(Operand operand, String name) {
        return operand instanceof Register register && register.suffix().isEmpty() && register.name().equals(name);
    }

    /** Whether {@code operand} is an integer immediate: {@code #0x10}, {@code #-0x8}, {@code #16}. */
    public static boolean isInteger(Operand operand) {
        return operand instanceof Immediate immediate && immediate.isInteger();
    }

    /** Whether {@code operand} is an integer immediate written without a sign: {@code #0x10}, {@code #16}. */
    public static boolean isUnsignedInteger(Operand operand) {
        return operand instanceof Immediate immediate && immediate.isUnsignedInteger();
    }

    /** An integer immediate's value; for anything else, 0. */
    public static long value(Operand operand) {
        return operand instanceof Immediate immediate ? immediate.value() : 0;
    }

    /** The first character of the instruction's operand text, or {@code ' '} if it has none. */
    public static char firstChar(Instruction instruction) {
        if (instruction.operandCount() == 0) {
            return ' ';
        }
        Operand first = instruction.operand(0);
        if (first instanceof Register register) {
            return register.name().charAt(0);
        }
        if (first instanceof RegisterList) {
            return '{';
        }
        if (first instanceof Memory) {
            return '[';
        }
        return first.text().charAt(0);
    }

    /** The instruction's first memory operand, or null. */
    public static Memory memory(Instruction instruction) {
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            if (instruction.operand(i) instanceof Memory memory) {
                return memory;
            }
        }
        return null;
    }

    /** The index of the instruction's first memory operand, or -1. */
    public static int memoryIndex(Instruction instruction) {
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            if (instruction.operand(i) instanceof Memory) {
                return i;
            }
        }
        return -1;
    }

    /** {@link #vectorBytes}: an SVE vector, whose length the code doesn't say. */
    public static final int SCALABLE = -1;

    /**
     * The widest vector the instruction names: {@link #SCALABLE} for an SVE {@code z}
     * register, 16 for a whole Advanced SIMD register ({@code q0}, {@code v0.16b},
     * {@code .8h}, {@code .4s}, {@code .2d}), else 0.
     */
    public static int vectorBytes(Instruction instruction) {
        int widest = 0;
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            Operand operand = instruction.operand(i);
            if (operand instanceof Register register) {
                widest = wider(widest, register);
            } else if (operand instanceof Memory memory) {
                widest = wider(widest, memory.base());
                if (memory.offset() instanceof Register index) {
                    widest = wider(widest, index);
                }
            } else if (operand instanceof RegisterList list) {
                for (Register register : list.registers()) {
                    widest = wider(widest, register);
                }
            }
            if (widest == SCALABLE) {
                return SCALABLE;
            }
        }
        return widest;
    }

    private static int wider(int widest, Register register) {
        return switch (register.bank()) {
            case 'z' -> SCALABLE;
            case 'q' -> 16;
            case 'v' -> isFull(register.suffix()) ? 16 : widest;
            default -> widest;
        };
    }

    private static boolean isFull(String suffix) {
        return suffix.equals(".16b") || suffix.equals(".8h") || suffix.equals(".4s") || suffix.equals(".2d");
    }
}
