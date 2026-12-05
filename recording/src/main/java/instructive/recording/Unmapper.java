package instructive.recording;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;

/**
 * Unmaps a file mapping now rather than whenever the buffer is collected, so a finished
 * recording isn't left mapped in the process that wrote it (the agent's, a JVM that may
 * run for a long time after). Uses {@code sun.misc.Unsafe.invokeCleaner}, in the
 * {@code jdk.unsupported} module, but only before JDK 24, which prints a warning about it
 * to the process's standard error, where it isn't ours to print. Otherwise the mapping is
 * left to the collector, which unmaps it once the buffer is unreachable.
 */
final class Unmapper {
    private static final MethodHandle INVOKE_CLEANER = invokeCleaner();

    private Unmapper() {}

    /**
     * Unmaps {@code buffer}, a mapping no one may touch again: any access afterwards would
     * read unmapped memory.
     */
    static void unmap(ByteBuffer buffer) {
        if (INVOKE_CLEANER == null || !buffer.isDirect()) {
            return;
        }
        try {
            INVOKE_CLEANER.invokeExact(buffer);
        } catch (Throwable e) {
            // Left mapped until collected.
        }
    }

    private static MethodHandle invokeCleaner() {
        if (Runtime.version().feature() >= 24) {
            return null;
        }
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            return MethodHandles.lookup()
                    .findVirtual(unsafeClass, "invokeCleaner", MethodType.methodType(void.class, ByteBuffer.class))
                    .bindTo(theUnsafe.get(null));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }
}
