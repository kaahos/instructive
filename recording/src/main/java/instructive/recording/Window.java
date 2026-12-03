package instructive.recording;

import java.util.List;

/**
 * One sampling window, between two resets of the agent's counts: a CHUNK section.
 *
 * @param startNanos when the window started, in nanoseconds since the epoch
 * @param endNanos when it ended
 * @param compiled samples in JIT-compiled code
 * @param interpreted samples in the interpreter
 * @param stub samples in other code in the code cache
 * @param nativeCode samples outside the code cache
 * @param unknown samples that couldn't be classified
 * @param methods the methods sampled in the window, each at least once
 */
public record Window(
        long startNanos,
        long endNanos,
        long compiled,
        long interpreted,
        long stub,
        long nativeCode,
        long unknown,
        List<MethodRecord> methods) {

    public Window {
        if (compiled < 0 || interpreted < 0 || stub < 0 || nativeCode < 0 || unknown < 0) {
            throw new IllegalArgumentException("negative sample count");
        }
        methods = List.copyOf(methods);
    }
}
