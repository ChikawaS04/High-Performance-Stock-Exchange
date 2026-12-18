package auth;

import db.RequiresTestDatabase;
import db.TestDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code admin-bootstrap} (P24-2, amendment h): the link lands in a new 0600 file, standard output holds only its
 * path, nothing secret goes anywhere else, and a second run is refused. The mode needs a POSIX file system: on
 * Windows those cases are skipped, and the command's refusal there is tested instead.
 */
@RequiresTestDatabase
class AuthAdminCommandTest {

    private static final long NOW = 1_797_483_600L * 1_000_000_000L;

    @TempDir
    Path dir;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @BeforeEach
    void database() {
        TestDatabase.cleanAndMigrate();
    }

    private int run(String... args) {
        return AuthAdminCommand.run(args, AuthSettings.defaults().withOrigins(java.util.List.of("https://davidsexchange.com")),
                TestDatabase.database()::connect, () -> NOW,
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    @Test
    void theLinkLandsInANew0600FileAndOnlyThePathIsPrinted() throws Exception {
        assumeTrue(posix(), "needs a POSIX file system for the 0600 mode");
        Path file = dir.resolve("admin-setup-link");
        assertEquals(AuthAdminCommand.OK, run("--email", "ops@credo.test", "--out", file.toString()));
        assertEquals(file.toAbsolutePath().normalize() + System.lineSeparator(), out.toString(StandardCharsets.UTF_8));
        assertEquals("", err.toString(StandardCharsets.UTF_8));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        String content = Files.readString(file);
        assertTrue(content.matches("https://davidsexchange\\.com/admin/setup#[A-Za-z0-9_-]{43}\n"), content);
        String token = content.substring(content.indexOf('#') + 1).trim();
        assertEquals(HexFormat.of().formatHex(Tokens.hash(token)),
                TestDatabase.queryOne("SELECT encode(token_hash, 'hex') FROM setup_link"));
        assertEquals("ops@credo.test INVITED", TestDatabase.queryOne("SELECT email || ' ' || status FROM venue_admin"));
        assertEquals("SYSTEM ADMIN_BOOTSTRAP", TestDatabase.queryOne("SELECT actor_kind || ' ' || action FROM admin_audit"));
        assertFalse(out.toString(StandardCharsets.UTF_8).contains(token));
    }

    @Test
    void anOriginFlagReplacesTheDefaultOrigin() throws Exception {
        assumeTrue(posix(), "needs a POSIX file system for the 0600 mode");
        Path file = dir.resolve("link");
        assertEquals(AuthAdminCommand.OK, run("--email", "ops@credo.test", "--out", file.toString(), "--origin", "https://x.test"));
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
        assertTrue(Files.readString(file).startsWith("https://x.test/admin/setup#"));
    }

    @Test
    void aSecondRunForTheSameEmailIsRefusedAndWritesNothing() throws Exception {
        assumeTrue(posix(), "needs a POSIX file system for the 0600 mode");
        assertEquals(AuthAdminCommand.OK, run("--email", "ops@credo.test", "--out", dir.resolve("a").toString()));
        out.reset();
        assertEquals(AuthAdminCommand.FAILED, run("--email", "OPS@credo.test", "--out", dir.resolve("b").toString()));
        assertFalse(Files.exists(dir.resolve("b")));
        assertEquals("", out.toString(StandardCharsets.UTF_8));
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM venue_admin"));
    }

    @Test
    void anExistingFileOrAMissingDirectoryIsRefusedBeforeTheDatabase() throws Exception {
        Path existing = Files.writeString(dir.resolve("existing"), "keep");
        assertEquals(AuthAdminCommand.FAILED, run("--email", "ops@credo.test", "--out", existing.toString()));
        assertEquals("keep", Files.readString(existing));
        assertEquals(AuthAdminCommand.FAILED, run("--email", "ops@credo.test", "--out", dir.resolve("no/such/file").toString()));
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM venue_admin"));
        assertEquals("", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void withoutPosixPermissionsItRefusesAndCreatesNoAdmin() {
        assumeFalse(posix(), "on a POSIX file system the file is made");
        assertEquals(AuthAdminCommand.FAILED, run("--email", "ops@credo.test", "--out", dir.resolve("link").toString()));
        assertFalse(Files.exists(dir.resolve("link")));
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM venue_admin"));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("readable by its owner only"));
    }

    @Test
    void badArgumentsAreAUsageError() {
        assertEquals(AuthAdminCommand.USAGE, run());
        assertEquals(AuthAdminCommand.USAGE, run("--email", "ops@credo.test"));
        assertEquals(AuthAdminCommand.USAGE, run("--email", "not-an-email", "--out", dir.resolve("x").toString()));
        assertEquals(AuthAdminCommand.USAGE, run("--email", "ops@credo.test", "--out", dir.resolve("x").toString(), "--bogus", "1"));
        assertEquals(AuthAdminCommand.USAGE, run("--email"));
        assertEquals("", out.toString(StandardCharsets.UTF_8));
    }
}
