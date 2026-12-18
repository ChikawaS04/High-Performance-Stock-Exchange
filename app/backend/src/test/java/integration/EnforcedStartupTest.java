package integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Sign-in enforced with no database to check it in refuses startup before the journal is touched (P24-3). */
class EnforcedStartupTest {

    @TempDir
    Path root;

    @Test
    void enforcedWithoutADatabaseRefusesStartup() throws Exception {
        Path output = root.resolve("out.log");
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--add-exports", "java.base/jdk.internal.misc=ALL-UNNAMED",
                "-cp", System.getProperty("java.class.path"), "Main")
                .redirectErrorStream(true).redirectOutput(output.toFile());
        Map<String, String> env = builder.environment();
        env.keySet().removeIf(k -> k.startsWith("DB_") || k.startsWith("AUTH_"));
        env.put("AUTH_ENFORCED", "true");
        env.put("EXCHANGE_DATA_DIR", root.resolve("data").toString());
        env.put("AERON_DIR", root.resolve("aeron").toString());
        Process child = builder.start();
        try {
            assertTrue(child.waitFor(60, TimeUnit.SECONDS), "it exits by itself");
        } finally {
            child.destroyForcibly();
        }
        String log = Files.readString(output, StandardCharsets.UTF_8);
        assertEquals(2, child.exitValue(), log);
        assertTrue(log.contains("AUTH_ENFORCED is true but DB_URL is not set"), log);
        assertFalse(Files.exists(root.resolve("data")), "nothing was created");
    }
}
