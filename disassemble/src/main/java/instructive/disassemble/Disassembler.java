package instructive.disassemble;

import instructive.disassemble.aarch64.Aarch64Disassembler;
import instructive.disassemble.x86.X86Disassembler;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Decodes machine code for one architecture. */
public interface Disassembler {

    /** The disassembler for an {@code os.arch} value, if there is one. */
    static Optional<Disassembler> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64Disassembler());
            case "amd64", "x86_64" -> Optional.of(new X86Disassembler());
            default -> Optional.empty();
        };
    }

    /**
     * Decodes the instruction at {@code offset} in {@code code}, which is located at
     * {@code address}. Never throws for undecodable bytes: those come back with kind
     * {@link InstructionKind#UNKNOWN}.
     */
    Instruction decode(byte[] code, int offset, long address);

    /** Decodes {@code code}, located at {@code address}, from start to end. */
    default List<Instruction> decodeAll(byte[] code, long address) {
        List<Instruction> instructions = new ArrayList<>();
        for (int offset = 0; offset < code.length; ) {
            Instruction instruction = decode(code, offset, address + offset);
            instructions.add(instruction);
            offset += instruction.length();
        }
        return instructions;
    }
}
