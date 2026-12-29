package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.Operand;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * The instructions in a method that move values out of general purpose registers and back
 * because the register allocator had nowhere else to keep them: spills and reloads.
 *
 * <p>To the stack: inside a loop, a store to a slot addressed from the stack pointer is a
 * spill, and anything else reading one (a load, or on x86 an instruction with the load
 * folded in, {@code add eax, dword ptr [rsp + 0x8]}) a reload. C2's compiled code uses the
 * stack inside loops for nothing else. Outside loops such accesses are the prologue and
 * epilogue, and aren't counted.
 *
 * <p>Not every stack access in a loop is the register allocator's: some follow a calling
 * convention, and are told apart as call saves and restores. HotSpot's compiled code keeps no
 * values in registers across a call, so before one (a call the loop makes, a slow path's call
 * into the runtime, an uncommon trap) every live value is stored to the stack, and loaded
 * after it; and a call into the VM's own C++ code (a GC barrier's slow path) saves the
 * registers the C calling convention lets the callee overwrite, pushing them below the stack
 * pointer and popping them after. A store from which every path forward reaches a call before
 * a load of its slot (and one does), a load from which every path back reaches a call before
 * a store to its slot, and any access that moves the stack pointer (a pre- or post-indexed
 * {@code stp}/{@code ldp}, {@code [sp, #-0x50]!}) is one of these. Slots are compared by the
 * bytes they cover ({@link FrameModel#stackSlot}). Those of a slow path, whose next (for a
 * load, previous) control flow instruction is the call, in a block that doesn't run every
 * iteration, are told apart again: saved for a slow-path call.
 *
 * <p>To a floating point or vector register ({@link SpillModel}): a move from a general
 * purpose register into one is a spill when everything that reads the value there is a
 * move back to a general purpose register, so no floating point or vector operation ever
 * uses it; a move back is a reload when every value reaching it was put there by such a
 * spill. A value moved over to be computed with ({@code Double.longBitsToDouble}) or a
 * floating point result moved back ({@code doubleToRawLongBits}) is neither. These are
 * found throughout the method, in loops or not, since such a move means the same anywhere.
 */
public final class Spills {

    /** What a spilling instruction does. */
    public enum Kind {
        /** Stores a value to a stack slot. */
        STACK_SPILL,
        /** Reads a value back from a stack slot. */
        STACK_RELOAD,
        /** Moves a value from a general purpose register into a floating point or vector one. */
        VECTOR_SPILL,
        /** Moves a spilled value back into a general purpose register. */
        VECTOR_RELOAD,
        /**
         * Stores a value or register to the stack for a call, as the calling convention
         * requires: before a call in its block, or pushing below the stack pointer.
         */
        CALL_SAVE,
        /** Loads a value or register a call save stored, after the call. */
        CALL_RESTORE,
        /**
         * A call save on a slow path: its next control flow instruction is a call, in a block
         * that doesn't run every iteration of its loop (a runtime call, an uncommon trap, a GC
         * barrier's call into the VM).
         */
        SLOW_PATH_SAVE,
        /** A call restore whose previous control flow instruction is a slow path's call. */
        SLOW_PATH_RESTORE,
        /**
         * Loads a call save's value to pass to the call that follows: between it and the call
         * only stack accesses and instructions setting up the call's registers.
         */
        CALL_LOAD,
        /** A call load in a block that doesn't run every iteration. */
        SLOW_PATH_LOAD;

        /** Whether this is a stack slot's spill or reload, not a call's save or restore. */
        public boolean stack() {
            return this == STACK_SPILL || this == STACK_RELOAD;
        }

        /** Whether this is the register allocator's: a spill or reload, not a call's save or restore. */
        public boolean spill() {
            return this == STACK_SPILL || this == STACK_RELOAD || this == VECTOR_SPILL || this == VECTOR_RELOAD;
        }
    }

    private final Map<Integer, Kind> kinds;

    private Spills(Map<Integer, Kind> kinds) {
        this.kinds = kinds;
    }

    /** The spilling instruction at {@code index}, if it is one. */
    public Optional<Kind> of(int index) {
        return Optional.ofNullable(kinds.get(index));
    }

    /** Every spilling instruction, by index, ascending. */
    public Map<Integer, Kind> all() {
        return Collections.unmodifiableMap(kinds);
    }

    /** Finds the spills in {@code graph}'s method. */
    public static Spills find(DependencyGraph graph, RegisterModel registers, FrameModel frames, SpillModel moves) {
        ControlFlowGraph controlFlow = graph.controlFlow();
        List<Instruction> code = controlFlow.instructions();
        // By index: the method's cache, the one MethodGraphs shares if it is.
        CachingRegisterModel caching = CachingRegisterModel.forCode(registers, controlFlow);
        Map<Integer, Kind> kinds = new TreeMap<>();
        // Every access to the stack in the method, loops or not: a slot stored before a loop
        // and reloaded in it is a spill all the same.
        Kind[] access = new Kind[code.size()];
        FrameModel.StackSlot[] slots = new FrameModel.StackSlot[code.size()];
        // Between a push (a store moving the stack pointer down, stp ..., [sp, #-0x50]!) and
        // its pop in the same block, offsets aren't the frame's slots, so those accesses aren't
        // matched with others.
        boolean pushed = false;
        for (int i = 0; i < code.size(); i++) {
            Instruction instruction = code.get(i);
            if (controlFlow.blocks().get(controlFlow.blockOf(i)).start() == i) {
                pushed = false;
            }
            if (!caching.addresses(i).contains(frames.stackPointer())) {
                continue;
            }
            access[i] = stackAccess(instruction, caching.usage(i)).orElse(null);
            boolean movesSp = caching.usage(i).writes().contains(frames.stackPointer());
            if (movesSp && access[i] == Kind.STACK_SPILL) {
                pushed = true;
            }
            if (!pushed) {
                slots[i] = frames.stackSlot(instruction).orElse(EVERY_SLOT);
            }
            if (movesSp && access[i] == Kind.STACK_RELOAD) {
                pushed = false;
            }
        }
        CallSequences calls = new CallSequences(controlFlow, caching, frames, access, slots);
        for (int i = 0; i < code.size(); i++) {
            if (access[i] == null || controlFlow.innermostLoop(controlFlow.blockOf(i)) < 0) {
                continue;
            }
            boolean push = caching.usage(i).writes().contains(frames.stackPointer());
            boolean save = access[i] == Kind.STACK_SPILL;
            boolean slowPath = !controlFlow.runsEveryIteration(controlFlow.blockOf(i),
                    controlFlow.loops().get(controlFlow.innermostLoop(controlFlow.blockOf(i))));
            if (slowPath && slowPathCall(controlFlow, i, save)) {
                kinds.put(i, save ? Kind.SLOW_PATH_SAVE : Kind.SLOW_PATH_RESTORE);
            } else if (push) {
                kinds.put(i, save ? Kind.CALL_SAVE : Kind.CALL_RESTORE);
            } else if (save) {
                kinds.put(i, calls.storeForCall(i) ? Kind.CALL_SAVE : Kind.STACK_SPILL);
            } else if (!calls.reloadForCall(i)) {
                kinds.put(i, Kind.STACK_RELOAD);
            } else if (calls.beforeCall(i)) {
                kinds.put(i, slowPath ? Kind.SLOW_PATH_LOAD : Kind.CALL_LOAD);
            } else {
                kinds.put(i, Kind.CALL_RESTORE);
            }
        }
        // Moves into vector registers, and the readers of each one's result (from the
        // dependency graph's writers): few instructions are such moves, so readers are kept
        // for those alone.
        boolean[] toVector = new boolean[code.size()];
        boolean anyToVector = false;
        for (int i = 0; i < code.size(); i++) {
            if (moves.transfer(code.get(i)).orElse(null) == SpillModel.Direction.TO_VECTOR) {
                toVector[i] = true;
                anyToVector = true;
            }
        }
        if (anyToVector) {
            // Per move, whether it has a reader and whether every reader moves out of a vector.
            boolean[] read = new boolean[code.size()];
            boolean[] allFromVector = new boolean[code.size()];
            java.util.Arrays.fill(allFromVector, true);
            for (int i = 0; i < code.size(); i++) {
                for (Relation writers : graph.allWriters()) {
                    for (int wk = writers.start(i), wEnd = writers.end(i); wk < wEnd; wk++) {
                        int writer = writers.value(wk);
                        if (toVector[writer]) {
                            read[writer] = true;
                            allFromVector[writer] &= moves.transfer(code.get(i)).orElse(null)
                                    == SpillModel.Direction.FROM_VECTOR;
                        }
                    }
                }
            }
            for (int i = 0; i < code.size(); i++) {
                if (toVector[i] && read[i] && allFromVector[i]) {
                    kinds.put(i, Kind.VECTOR_SPILL);
                }
            }
        }
        for (int i = 0; i < code.size(); i++) {
            if (moves.transfer(code.get(i)).orElse(null) != SpillModel.Direction.FROM_VECTOR) {
                continue;
            }
            List<Integer> writers = new ArrayList<>();
            Relation withinRows = graph.writers();
            for (int wk = withinRows.start(i), wEnd = withinRows.end(i); wk < wEnd; wk++) {
                int writer = withinRows.value(wk);
                writers.add(writer);
            }
            Relation carriedRows = graph.carriedWriters();
            for (int wk = carriedRows.start(i), wEnd = carriedRows.end(i); wk < wEnd; wk++) {
                int writer = carriedRows.value(wk);
                writers.add(writer);
            }
            if (!writers.isEmpty() && writers.stream().allMatch(writer -> kinds.get(writer) == Kind.VECTOR_SPILL)) {
                kinds.put(i, Kind.VECTOR_RELOAD);
            }
        }
        return new Spills(kinds);
    }

    // Whether a store's next control flow instruction in its block (a load's previous one) is
    // a call.
    private static boolean slowPathCall(ControlFlowGraph controlFlow, int index, boolean save) {
        ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(controlFlow.blockOf(index));
        List<Instruction> code = controlFlow.instructions();
        for (int i = save ? index + 1 : index - 1; save ? i < block.end() : i >= block.start(); i += save ? 1 : -1) {
            switch (code.get(i).kind()) {
                case CALL, INDIRECT_CALL:
                    return true;
                case BRANCH, CONDITIONAL_BRANCH, INDIRECT_BRANCH, RETURN, EXCEPTION:
                    return false;
                default:
                    break;
            }
        }
        return false;
    }

    // An access whose offset can't be told: taken to touch every slot.
    private static final FrameModel.StackSlot EVERY_SLOT = new FrameModel.StackSlot(Long.MIN_VALUE / 2, Integer.MAX_VALUE);

    /*
     * Which stack accesses belong to a call's sequence rather than the register allocator. A
     * store does when every load of its slot reachable from it, before the slot is
     * overwritten, fetches a call's argument ({@link #beforeCall}), with at least one such
     * load or a call reached first: paths are followed forward from the store, retreating
     * edges too (a value saved at the end of an iteration may be read at the start of the
     * next), ending at a call, at an access to the slot, or at the code's end. A load does
     * when, walking back from it, every path reaches a call or a store of its slot that
     * belongs to a call's sequence. A load right after a call (after its post-call marker,
     * other reloads and computation) is reached from its store only through the call, so
     * needs no test of its own.
     */
    private static final class CallSequences {
        private final ControlFlowGraph controlFlow;
        private final List<Instruction> code;
        private final CachingRegisterModel registers;
        private final Set<String> callRegisters;
        private final Kind[] access;
        private final FrameModel.StackSlot[] slots;
        private final Map<Integer, Boolean> stores = new HashMap<>();

        CallSequences(ControlFlowGraph controlFlow, CachingRegisterModel registers, FrameModel frames, Kind[] access,
                FrameModel.StackSlot[] slots) {
            this.controlFlow = controlFlow;
            this.code = controlFlow.instructions();
            this.registers = registers;
            this.callRegisters = frames.callRegisters();
            this.access = access;
            this.slots = slots;
        }

        boolean storeForCall(int store) {
            Boolean known = stores.get(store);
            if (known == null) {
                known = walk(store, true);
                stores.put(store, known);
            }
            return known;
        }

        boolean reloadForCall(int reload) {
            return walk(reload, false);
        }

        // Whether a load fetches a call's argument: between it and a call in its block there are
        // only stack accesses (more reloads, values moved from slot to slot, as before an
        // uncommon trap) and instructions writing nothing but the registers calls take
        // (arguments, the inline cache, the call's target: add x0, x10, #0x10; mov w1, #-0x24).
        boolean beforeCall(int load) {
            ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(controlFlow.blockOf(load));
            for (int i = load + 1; i < block.end(); i++) {
                Instruction instruction = code.get(i);
                InstructionKind kind = instruction.kind();
                if (kind == InstructionKind.CALL || kind == InstructionKind.INDIRECT_CALL) {
                    return true;
                }
                if (controlFlow(kind)) {
                    return false;
                }
                if (access[i] != null) {
                    continue;
                }
                if (writesMemory(i) || !callRegisters.containsAll(registers.usage(i).writes())) {
                    return false;
                }
            }
            return false;
        }

        private boolean walk(int index, boolean forward) {
            List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
            FrameModel.StackSlot slot = slots[index] == null ? EVERY_SLOT : slots[index];
            boolean found = false;
            BitSet visited = new BitSet();
            // A queue of blocks, each queued at most once (visited).
            int[] work = new int[blocks.size()];
            int head = 0;
            int tail = 0;
            ControlFlowGraph.BasicBlock block = blocks.get(controlFlow.blockOf(index));
            int step = forward ? 1 : -1;
            int scan = index + step;
            while (true) {
                int to = forward ? block.end() : block.start() - 1;
                boolean ended = false;
                for (int i = scan; i != to; i += step) {
                    InstructionKind kind = code.get(i).kind();
                    if (kind == InstructionKind.CALL || kind == InstructionKind.INDIRECT_CALL) {
                        found = true;
                        ended = true;
                        break;
                    }
                    if (access[i] == null || slots[i] == null || !slots[i].overlaps(slot)) {
                        continue;
                    }
                    if (forward) {
                        // A load reads the value; a store overwrites it.
                        if (access[i] == Kind.STACK_RELOAD) {
                            if (!beforeCall(i)) {
                                return false;
                            }
                            found = true;
                        }
                        ended = true;
                        break;
                    }
                    // Back, a store wrote the value; loads tell nothing.
                    if (access[i] == Kind.STACK_SPILL) {
                        if (!storeForCall(i)) {
                            return false;
                        }
                        found = true;
                        ended = true;
                        break;
                    }
                }
                if (!ended) {
                    for (int next : forward ? block.successors() : block.predecessors()) {
                        if (!visited.get(next)) {
                            visited.set(next);
                            work[tail++] = next;
                        }
                    }
                }
                if (head == tail) {
                    return found;
                }
                block = blocks.get(work[head++]);
                scan = forward ? block.start() : block.end() - 1;
            }
        }

        private static boolean controlFlow(InstructionKind kind) {
            return switch (kind) {
                case BRANCH, CONDITIONAL_BRANCH, INDIRECT_BRANCH, RETURN, EXCEPTION -> true;
                default -> false;
            };
        }

        private boolean writesMemory(int index) {
            InstructionKind kind = code.get(index).kind();
            return kind == InstructionKind.STORE || kind == InstructionKind.ATOMIC
                    || !registers.usage(index).stored().isEmpty();
        }
    }

    // Whether an x86 operand is memory with a size and no segment: "qword ptr [rsp + 0x8]".
    private static boolean sizedMemory(Instruction instruction) {
        if (!instruction.hasOperandList()) {
            return false;
        }
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            Operand operand = instruction.operand(i);
            if (operand instanceof Operand.Masked masked) {
                operand = masked.operand();
            }
            if (operand instanceof Operand.Pointer pointer && pointer.segment() == null
                    && !Operand.Pointer.sizeName(pointer.size()).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    // A store to a stack slot is a spill; anything else that reads memory from one a reload.
    private static Optional<Kind> stackAccess(Instruction instruction, RegisterUsage usage) {
        InstructionKind kind = instruction.kind();
        if (kind == InstructionKind.STORE || !usage.stored().isEmpty()) {
            return Optional.of(Kind.STACK_SPILL);
        }
        if (kind == InstructionKind.LOAD) {
            return Optional.of(Kind.STACK_RELOAD);
        }
        // x86 folds a reload into other instructions; lea computes an address without a load.
        boolean memory = sizedMemory(instruction) && !instruction.mnemonic().equals("lea")
                && !instruction.mnemonic().startsWith("prefetch");
        if (memory && kind != InstructionKind.ATOMIC && kind != InstructionKind.PREFETCH) {
            return Optional.of(Kind.STACK_RELOAD);
        }
        return Optional.empty();
    }
}
