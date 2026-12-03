package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.agent.AttachedAgentMain;
import instructive.recording.Recording;
import instructive.recording.RecordingReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The agent attached at runtime bootstraps its sampler in a class loader of its own. This
 * JVM already has the library (loaded by {@code premain}), so the check runs in a new JVM
 * started without the agent, on this one's class path, which includes the agent jar.
 */
class AgentClassLoaderTest {
    @TempDir
    Path directory;

    @Test
    void agentmainBootstrapsTheSamplerInItsOwnClassLoader() throws IOException, InterruptedException {
        // Recorded to instructive-<pid>-<epoch>.rec in the working directory by default.
        Process process = attach("");
        Recording recording = RecordingReader.read(directory.resolve("instructive-" + process.pid() + "-0.rec"));
        assertEquals(1, recording.windows().size(), "one epoch's window");
    }

    @Test
    void agentmainRecordsToTheFileItIsGiven() throws IOException, InterruptedException {
        Path file = directory.resolve("named.rec");
        Process process = attach("recording=" + file.toAbsolutePath());
        assertFalse(Files.exists(directory.resolve("instructive-" + process.pid() + "-0.rec")));
        assertFalse(Files.exists(file), "the base name itself isn't written");
        assertEquals(1, RecordingReader.read(directory.resolve("named-0.rec")).windows().size());
    }

    // Runs AttachedAgentMain, which attaches the agent with these options, in `directory`.
    private Process attach(String options) throws IOException, InterruptedException {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Process process = new ProcessBuilder(
                        java.toString(),
                        "--enable-native-access=ALL-UNNAMED",
                        "-cp",
                        System.getProperty("java.class.path"),
                        AttachedAgentMain.class.getName(),
                        options)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "timed out: " + output);
        assertEquals(0, process.exitValue(), output);
        assertTrue(output.contains("OK"), output);
        return process;
    }
}
