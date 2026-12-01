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
import instructive.parse.RegisterModel;
import instructive.parse.aarch64.Aarch64Disassembler;
import instructive.parse.aarch64.Aarch64RegisterModel;
import instructive.parse.x86.X86Disassembler;
import instructive.parse.x86.X86RegisterModel;

/** An architecture's decoder and models, and where its listings are, for rules tested on both. */
enum Architecture {
    AARCH64("", new Aarch64Disassembler(), new Aarch64RegisterModel(), new Aarch64VectorisationModel(),
            new Aarch64MemoryOrderingModel(), new Aarch64AllocationModel(), new Aarch64CardMarkModel()),
    X86("x86/", new X86Disassembler(), new X86RegisterModel(), new X86VectorisationModel(), new X86MemoryOrderingModel(),
            new X86AllocationModel(), new X86CardMarkModel());

    final String directory;
    final Disassembler disassembler;
    final RegisterModel registers;
    final VectorisationModel vectorisation;
    final MemoryOrderingModel ordering;
    final AllocationModel allocation;
    final CardMarkModel cardMarks;

    Architecture(String directory, Disassembler disassembler, RegisterModel registers, VectorisationModel vectorisation,
            MemoryOrderingModel ordering, AllocationModel allocation, CardMarkModel cardMarks) {
        this.directory = directory;
        this.disassembler = disassembler;
        this.registers = registers;
        this.vectorisation = vectorisation;
        this.ordering = ordering;
        this.allocation = allocation;
        this.cardMarks = cardMarks;
    }

    /** A listing in this architecture's directory. */
    Listing load(String resource) {
        return Listing.load(directory + resource, disassembler);
    }
}
