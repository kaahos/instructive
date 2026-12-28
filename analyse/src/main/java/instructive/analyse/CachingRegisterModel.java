package instructive.analyse;

import instructive.disassemble.Address;
import instructive.disassemble.Instruction;
import instructive.disassemble.MemoryAccess;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A register model that remembers what it said about each instruction of one method's code,
 * so a method's graphs and rules parse each instruction's operands once between them. Kept in
 * arrays by instruction index: an instruction is found by its address (the code is in address
 * order, each address once) and must be the code's own instruction there; any other is passed
 * to the model uncached. Meant to live as long as one method's {@link MethodGraphs}; not
 * thread-safe.
 */
final class CachingRegisterModel implements RegisterModel {

    private final RegisterModel model;
    private final ControlFlowGraph controlFlow;
    private final List<Instruction> code;
    private final RegisterUsage[] usage;
    private final Set<String>[] addresses;
    private final List<MemoryAccess>[] memoryAccesses;
    private final Optional<Map.Entry<String, Address>>[] computedAddress;

    @SuppressWarnings("unchecked")
    private CachingRegisterModel(RegisterModel model, ControlFlowGraph controlFlow) {
        this.model = model;
        this.controlFlow = controlFlow;
        this.code = controlFlow.instructions();
        int size = code.size();
        this.usage = new RegisterUsage[size];
        this.addresses = new Set[size];
        this.memoryAccesses = new List[size];
        this.computedAddress = new Optional[size];
    }

    /** {@code model} with a cache of its own for {@code controlFlow}'s code, or null for null. */
    static RegisterModel of(RegisterModel model, ControlFlowGraph controlFlow) {
        if (model == null || model instanceof CachingRegisterModel) {
            return model;
        }
        return new CachingRegisterModel(model, controlFlow);
    }

    // The instruction's index in the code, or -1 if it isn't the code's own.
    private int indexOf(Instruction instruction) {
        int index = controlFlow.indexOfAddress(instruction.address());
        return index >= 0 && code.get(index) == instruction ? index : -1;
    }

    @Override
    public RegisterUsage usage(Instruction instruction) {
        int i = indexOf(instruction);
        if (i < 0) {
            return model.usage(instruction);
        }
        RegisterUsage known = usage[i];
        if (known == null) {
            known = usage[i] = model.usage(instruction);
        }
        return known;
    }

    @Override
    public Set<String> addresses(Instruction instruction) {
        int i = indexOf(instruction);
        if (i < 0) {
            return model.addresses(instruction);
        }
        Set<String> known = addresses[i];
        if (known == null) {
            known = addresses[i] = model.addresses(instruction);
        }
        return known;
    }

    @Override
    public List<MemoryAccess> memoryAccesses(Instruction instruction) {
        int i = indexOf(instruction);
        if (i < 0) {
            return model.memoryAccesses(instruction);
        }
        List<MemoryAccess> known = memoryAccesses[i];
        if (known == null) {
            known = memoryAccesses[i] = model.memoryAccesses(instruction);
        }
        return known;
    }

    @Override
    public Optional<Map.Entry<String, Address>> computedAddress(Instruction instruction) {
        int i = indexOf(instruction);
        if (i < 0) {
            return model.computedAddress(instruction);
        }
        Optional<Map.Entry<String, Address>> known = computedAddress[i];
        if (known == null) {
            known = computedAddress[i] = model.computedAddress(instruction);
        }
        return known;
    }

    @Override
    public Optional<String> stackPointer() {
        return model.stackPointer();
    }
}
