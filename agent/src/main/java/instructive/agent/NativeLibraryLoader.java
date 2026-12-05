package instructive.agent;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * Loads the native library packaged at {@code META-INF/native-libs/<os>-<arch>/} for the
 * operating system and architecture of the running JVM.
 *
 * <p>The library belongs to the class loader that defined this class. Defined by an
 * {@link AgentClassLoader} (the agent attached at runtime), it is loaded with
 * {@code System.loadLibrary}, which the loader resolves by extracting it; otherwise (the
 * agent on the command line, or a program using {@link Sampler} directly) it is
 * extracted and loaded here. Only one class loader may load it per JVM: each copy would
 * run a sampler of its own.
 */
public final class NativeLibraryLoader {
    static final String LIBRARY_NAME = "instructive";

    // Which class loader loaded the library, as a system property: each class loader has
    // its own copy of this class, but they share the JVM.
    private static final String OWNER_PROPERTY = "instructive.nativeLibrary.loader";

    private static volatile boolean loaded;

    private NativeLibraryLoader() {}

    /**
     * Loads the library for this class's class loader, if it hasn't been already.
     *
     * @throws UnsatisfiedLinkError if there is no library for this platform, or another
     *     class loader has loaded it
     */
    public static synchronized void load() {
        if (loaded) {
            return;
        }
        ClassLoader loader = NativeLibraryLoader.class.getClassLoader();
        String owner = String.valueOf(loader);
        Object previous = System.getProperties().putIfAbsent(OWNER_PROPERTY, owner);
        if (previous != null) {
            throw new UnsatisfiedLinkError("The " + LIBRARY_NAME + " native library is already loaded by " + previous);
        }
        try {
            if (loader instanceof AgentClassLoader) {
                System.loadLibrary(LIBRARY_NAME);
            } else {
                System.load(extract(loader));
            }
            loaded = true;
        } finally {
            if (!loaded) {
                System.getProperties().remove(OWNER_PROPERTY, owner);
            }
        }
    }

    /**
     * Gives up {@code loader}'s claim to the library, once the agent attached in it has
     * been detached and its sampler destroyed, so the agent can be attached again.
     */
    static void released(ClassLoader loader) {
        System.getProperties().remove(OWNER_PROPERTY, String.valueOf(loader));
    }

    public static boolean isLoaded() {
        return loaded;
    }

    /** Extracts this platform's library from {@code loader}'s resources to a temporary file. */
    static String extract(ClassLoader loader) {
        String resource = "META-INF/native-libs/" + platform() + "/" + System.mapLibraryName(LIBRARY_NAME);
        try (InputStream in = loader.getResourceAsStream(resource)) {
            if (in == null) {
                throw new UnsatisfiedLinkError("No native library at " + resource);
            }
            Path file = Files.createTempFile(LIBRARY_NAME, System.mapLibraryName(""));
            file.toFile().deleteOnExit();
            Files.copy(in, file, StandardCopyOption.REPLACE_EXISTING);
            return file.toAbsolutePath().toString();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to extract " + resource, e);
        }
    }

    /**
     * The {@code <os>-<arch>} directory name, e.g. {@code linux-x86_64}, or
     * {@code linux-musl-aarch64} on musl-based Linux. Must agree with
     * normaliseOperatingSystem and normaliseArchitecture in agent/build.gradle.kts.
     */
    static String platform() {
        return operatingSystem() + "-" + architecture();
    }

    static String operatingSystem() {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (os.startsWith("linux")) {
            return isMusl() ? "linux-musl" : "linux";
        } else if (os.startsWith("mac")) {
            return "macos";
        } else if (os.startsWith("windows")) {
            return "windows";
        }
        throw new UnsatisfiedLinkError("Unsupported operating system: " + os);
    }

    // musl-based Linux (e.g. Alpine) needs its own build: a library linked against glibc
    // can't load there. It is recognised by musl's dynamic loader, as in the build.
    private static boolean isMusl() {
        File[] files = new File("/lib").listFiles((directory, name) -> name.startsWith("ld-musl-"));
        return files != null && files.length > 0;
    }

    static String architecture() {
        String arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
        return switch (arch) {
            case "x86_64", "amd64" -> "x86_64";
            case "aarch64", "arm64" -> "aarch64";
            default -> throw new UnsatisfiedLinkError("Unsupported architecture: " + arch);
        };
    }
}
