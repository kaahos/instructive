package instructive.analyse.aarch64;

import instructive.disassemble.Instruction;
import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Memory;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand.RegisterList;
import instructive.disassemble.Operand.Shift;
import instructive.disassemble.Operand.Word;
import java.util.ArrayList;
import java.util.List;

/**
 * The scalar registers of an instruction, for {@link Aarch64VectorisationModel}: general
 * ({@code w}, {@code x}, their zero registers and {@code sp}) and floating point
 * ({@code b}, {@code h}, {@code s}, {@code d}, {@code q}), in the order the instruction's
 * text has them. Vector registers ({@code v0.4s}, SVE's) aren't among them.
 */
final class ScalarRegisters {
    private ScalarRegisters() {
    }

    /** Whether {@code register} is a scalar register, written plainly. */
    static boolean isScalar(Register register) {
        if (!register.suffix().isEmpty()) {
            return false;
        }
        String name = register.name();
        return switch (register.bank()) {
            case 'w', 'x' -> register.number() < 31 || name.endsWith("zr") || name.equals("sp");
            case 'b', 'h', 's', 'd', 'q' -> true;
            default -> false;
        };
    }

    /** The instruction's scalar registers, in text order. */
    static List<Register> of(Instruction instruction) {
        List<Register> found = new ArrayList<>(4);
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            Operand operand = instruction.operand(i);
            if (operand instanceof Register register) {
                add(register, found);
            } else if (operand instanceof Memory memory) {
                add(memory.base(), found);
                if (memory.offset() instanceof Register index) {
                    add(index, found);
                }
            } else if (operand instanceof RegisterList list) {
                for (Register register : list.registers()) {
                    add(register, found);
                }
            }
        }
        return found;
    }

    private static void add(Register register, List<Register> into) {
        if (isScalar(register)) {
            into.add(register);
        }
    }

    /** Whether the instruction's text has a {@code #}: an immediate, a shift's amount. */
    static boolean hasHash(Instruction instruction) {
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            Operand operand = instruction.operand(i);
            if (operand instanceof Immediate || operand instanceof Word word && word.text().indexOf('#') >= 0
                    || operand instanceof Shift shift && shift.amount() != null) {
                return true;
            }
            if (operand instanceof Memory memory && (memory.offset() instanceof Immediate
                    || memory.extend() instanceof Shift shift && shift.amount() != null)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The instruction's text with its first scalar register replaced by its first letter (its
     * width) and each other, but zero registers, by {@code _}, whose canonical names go in
     * {@code sources}, in order; null if one of those is {@code sp}.
     */
    static String shape(Instruction instruction, List<String> sources) {
        StringBuilder shape = new StringBuilder(instruction.mnemonic()).append(' ');
        boolean[] destination = {true};
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            if (i > 0) {
                shape.append(", ");
            }
            Operand operand = instruction.operand(i);
            if (operand instanceof Register register) {
                if (!append(register, shape, sources, destination)) {
                    return null;
                }
            } else if (operand instanceof Memory memory) {
                shape.append('[');
                if (!append(memory.base(), shape, sources, destination)) {
                    return null;
                }
                if (memory.offset() != null) {
                    shape.append(", ");
                    if (memory.offset() instanceof Register index) {
                        if (!append(index, shape, sources, destination)) {
                            return null;
                        }
                    } else {
                        memory.offset().appendTo(shape);
                    }
                }
                if (memory.extend() != null) {
                    shape.append(", ");
                    memory.extend().appendTo(shape);
                }
                shape.append(']');
                if (memory.preIndexed()) {
                    shape.append('!');
                }
            } else if (operand instanceof RegisterList list) {
                shape.append("{ ");
                Register[] registers = list.registers();
                for (int r = 0; r < registers.length; r++) {
                    if (r > 0) {
                        shape.append(", ");
                    }
                    if (!append(registers[r], shape, sources, destination)) {
                        return null;
                    }
                }
                shape.append(" }");
                if (list.lane() >= 0) {
                    shape.append('[').append(list.lane()).append(']');
                }
            } else {
                operand.appendTo(shape);
            }
        }
        return shape.toString();
    }

    private static boolean append(Register register, StringBuilder shape, List<String> sources, boolean[] destination) {
        if (!isScalar(register)) {
            register.appendTo(shape);
        } else if (destination[0]) {
            shape.append(register.name().charAt(0));
            destination[0] = false;
        } else if (register.name().endsWith("zr")) {
            shape.append(register.name());
        } else if (register.name().equals("sp")) {
            return false;
        } else {
            shape.append('_');
            sources.add(register.canonical());
        }
        return true;
    }
}
