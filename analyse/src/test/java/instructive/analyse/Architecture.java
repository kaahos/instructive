package instructive.analyse;

import instructive.analyse.aarch64.Aarch64AllocationModel;
import instructive.analyse.aarch64.Aarch64BranchModel;
import instructive.analyse.aarch64.Aarch64CardMarkModel;
import instructive.analyse.aarch64.Aarch64CheckModel;
import instructive.analyse.aarch64.Aarch64InductionModel;
import instructive.analyse.aarch64.Aarch64InlineCacheModel;
import instructive.analyse.aarch64.Aarch64MemoryOrderingModel;
import instructive.analyse.aarch64.Aarch64VectorisationModel;
import instructive.analyse.x86.X86AllocationModel;
import instructive.analyse.x86.X86BranchModel;
import instructive.analyse.x86.X86CardMarkModel;
import instructive.analyse.x86.X86CheckModel;
import instructive.analyse.x86.X86InductionModel;
import instructive.analyse.x86.X86InlineCacheModel;
import instructive.analyse.x86.X86MemoryOrderingModel;
import instructive.analyse.x86.X86VectorisationModel;
import instructive.disassemble.Disassembler;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.aarch64.Aarch64Disassembler;
import instructive.disassemble.aarch64.Aarch64RegisterModel;
import instructive.disassemble.x86.X86Disassembler;
import instructive.disassemble.x86.X86RegisterModel;

/** An architecture's decoder and models, and where its listings are, for rules tested on both. */
enum Architecture {
    AARCH64("", new Aarch64Disassembler(), new Aarch64RegisterModel(), new Aarch64VectorisationModel(),
            new Aarch64MemoryOrderingModel(), new Aarch64AllocationModel(), new Aarch64CardMarkModel(),
            new Aarch64CheckModel(), new Aarch64BranchModel(), new Aarch64InlineCacheModel(), new Aarch64InductionModel()),
    X86("x86/", new X86Disassembler(), new X86RegisterModel(), new X86VectorisationModel(), new X86MemoryOrderingModel(),
            new X86AllocationModel(), new X86CardMarkModel(), new X86CheckModel(), new X86BranchModel(),
            new X86InlineCacheModel(), new X86InductionModel());

    final String directory;
    final Disassembler disassembler;
    final RegisterModel registers;
    final VectorisationModel vectorisation;
    final MemoryOrderingModel ordering;
    final AllocationModel allocation;
    final CardMarkModel cardMarks;
    final CheckModel checks;
    final BranchModel branches;
    final InlineCacheModel inlineCaches;
    final InductionModel induction;

    Architecture(String directory, Disassembler disassembler, RegisterModel registers, VectorisationModel vectorisation,
            MemoryOrderingModel ordering, AllocationModel allocation, CardMarkModel cardMarks, CheckModel checks,
            BranchModel branches, InlineCacheModel inlineCaches, InductionModel induction) {
        this.directory = directory;
        this.disassembler = disassembler;
        this.registers = registers;
        this.vectorisation = vectorisation;
        this.ordering = ordering;
        this.allocation = allocation;
        this.cardMarks = cardMarks;
        this.checks = checks;
        this.branches = branches;
        this.inlineCaches = inlineCaches;
        this.induction = induction;
    }

    /** A listing in this architecture's directory. */
    Listing load(String resource) {
        return Listing.load(directory + resource, disassembler);
    }
}
