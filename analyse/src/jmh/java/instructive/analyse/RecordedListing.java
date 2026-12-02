package instructive.analyse;

import instructive.analyse.aarch64.Aarch64AllocationModel;
import instructive.analyse.aarch64.Aarch64CardMarkModel;
import instructive.analyse.aarch64.Aarch64MemoryOrderingModel;
import instructive.analyse.aarch64.Aarch64VectorisationModel;
import instructive.analyse.x86.X86AllocationModel;
import instructive.analyse.x86.X86CardMarkModel;
import instructive.analyse.x86.X86MemoryOrderingModel;
import instructive.analyse.x86.X86VectorisationModel;
import instructive.parse.Disassembler;
import instructive.parse.Instruction;
import instructive.parse.RegisterModel;
import instructive.parse.aarch64.Aarch64Disassembler;
import instructive.parse.aarch64.Aarch64RegisterModel;
import instructive.parse.x86.X86Disassembler;
import instructive.parse.x86.X86RegisterModel;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * A recorded method's code and samples, from the tests' listings (bytes, samples, then the
 * disassembly, tab-separated; {@code #} starts a comment). A listing under {@code x86/} is
 * x86-64, any other AArch64.
 */
record RecordedListing(Architecture architecture, List<Instruction> code, Map<Long, Long> samples) {
    private static final long BASE = 0x1000;

    enum Architecture {
        AARCH64(new Aarch64Disassembler(), new Aarch64RegisterModel(), new Aarch64VectorisationModel(),
                new Aarch64MemoryOrderingModel(), new Aarch64AllocationModel(), new Aarch64CardMarkModel()),
        X86(new X86Disassembler(), new X86RegisterModel(), new X86VectorisationModel(), new X86MemoryOrderingModel(),
                new X86AllocationModel(), new X86CardMarkModel());

        final Disassembler disassembler;
        final RegisterModel registers;
        final VectorisationModel vectorisation;
        final MemoryOrderingModel ordering;
        final AllocationModel allocation;
        final CardMarkModel cardMarks;

        Architecture(Disassembler disassembler, RegisterModel registers, VectorisationModel vectorisation,
                MemoryOrderingModel ordering, AllocationModel allocation, CardMarkModel cardMarks) {
            this.disassembler = disassembler;
            this.registers = registers;
            this.vectorisation = vectorisation;
            this.ordering = ordering;
            this.allocation = allocation;
            this.cardMarks = cardMarks;
        }
    }

    /** The listing at {@code resource}, relative to {@code instructive/analyse}. */
    static RecordedListing load(String resource) {
        Architecture architecture = resource.startsWith("x86/") ? Architecture.X86 : Architecture.AARCH64;
        StringBuilder bytes = new StringBuilder();
        List<Long> counts = new ArrayList<>();
        try (InputStream in = RecordedListing.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalArgumentException("no resource " + resource);
            }
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] columns = line.split("\t");
                bytes.append(bytes.length() == 0 ? "" : " ").append(columns[0]);
                counts.add(Long.parseLong(columns[1]));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<Instruction> code = architecture.disassembler.decodeAll(HexFormat.ofDelimiter(" ").parseHex(bytes), BASE);
        if (code.size() != counts.size()) {
            throw new IllegalStateException(resource + ": " + counts.size() + " rows decode as " + code.size() + " instructions");
        }
        Map<Long, Long> samples = new HashMap<>();
        for (int i = 0; i < code.size(); i++) {
            samples.put(code.get(i).address(), counts.get(i));
        }
        return new RecordedListing(architecture, code, samples);
    }

    RegisterModel registers() {
        return architecture.registers;
    }

    long count(Instruction instruction) {
        return samples.getOrDefault(instruction.address(), 0L);
    }
}
