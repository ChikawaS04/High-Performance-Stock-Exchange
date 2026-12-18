package auth;

import config.ExchangeConfig;
import db.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Creates the first venue admin (P24-2, finding H, amendment h): {@code admin-bootstrap --email <email> --out <file>
 * [--name <display name>] [--origin <origin>]}. It inserts an INVITED admin and an invite link (audited as SYSTEM),
 * and writes the link, {@code <origin>/admin/setup#<token>}, to a new file created with mode 0600. Standard output
 * gets only the file's path; nothing secret goes to standard output, standard error or a log. The origin defaults to
 * the first of {@code AUTH_ALLOWED_ORIGINS}.
 *
 * <p>Refuses (and writes nothing) when the file exists, when its directory is missing, when the file system cannot
 * hold POSIX permissions, or when an admin with that email exists. The database row and the file are made in that
 * order; a file that cannot be written after the commit leaves an INVITED admin whose link nobody has, which a
 * second run cannot repeat (the email is taken) and P24-7a's reissue replaces.
 *
 * <p>How S9 runs it on the server, as david (never root), so the file is david's and readable by no one else:
 * <pre>
 *   install -d -m 700 /srv/credo/bootstrap
 *   docker compose --env-file credo.env run --rm --no-deps --user "$(id -u):$(id -g)" \
 *       -v /srv/credo/bootstrap:/out admin-bootstrap --email &lt;email&gt; --out /out/admin-setup-link
 * </pre>
 * {@code --rm} removes the container and its log; the container prints only {@code /out/admin-setup-link}.
 */
public final class AuthAdminCommand {

    private static final Logger log = LoggerFactory.getLogger(AuthAdminCommand.class);

    static final int OK = 0;
    static final int FAILED = 1;
    static final int USAGE = 64;

    static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    private AuthAdminCommand() {
    }

    public static void main(String[] args) {
        ExchangeConfig config = ExchangeConfig.fromEnvironment();
        if (config.dbUrl() == null) {
            System.err.println("admin-bootstrap: " + ExchangeConfig.DB_URL + " is not set");
            System.exit(FAILED);
        }
        Database database = Database.from(config);
        System.exit(run(args, config.authSettings(), database::connect, AuthService::wallNanos, System.out, System.err));
    }

    /** Where the connection comes from; a seam for tests. */
    interface Connections {
        Connection connect() throws SQLException;
    }

    static int run(String[] args, AuthSettings settings, Connections connections, LongSupplier clock,
                   PrintStream out, PrintStream err) {
        String email = null;
        String name = "Venue admin";
        String outFile = null;
        String origin = settings.allowedOrigins().isEmpty() ? null : settings.allowedOrigins().get(0);
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (i + 1 >= args.length) return usage(err, "missing value after " + a);
            String v = args[++i];
            switch (a) {
                case "--email" -> email = v;
                case "--name" -> name = v;
                case "--out" -> outFile = v;
                case "--origin" -> origin = v;
                default -> {
                    return usage(err, "unknown argument " + a);
                }
            }
        }
        if (email == null || outFile == null || origin == null) return usage(err, "--email and --out are required");
        if (!email.matches("^[^@\\s]+@[^@\\s]+$") || email.length() > 254) return usage(err, "not an email address");

        Path path = Path.of(outFile).toAbsolutePath().normalize();
        Path dir = path.getParent();
        if (dir == null || !Files.isDirectory(dir)) {
            err.println("admin-bootstrap: the directory of " + path + " does not exist");
            return FAILED;
        }
        if (Files.exists(path)) {
            err.println("admin-bootstrap: " + path + " exists; refusing to overwrite it");
            return FAILED;
        }
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            err.println("admin-bootstrap: this file system cannot make a file readable by its owner only");
            return FAILED;
        }

        AuthService service = new AuthService(settings, new PasswordHasher(), clock, new AuthCounters(settings.enforced()));
        AuthService.IssuedLink link;
        try (Connection c = connections.connect()) {
            link = service.bootstrapAdmin(c, email, name);
        } catch (SQLException e) {
            err.println("admin-bootstrap: the database refused (SQLState " + e.getSQLState() + ")");
            return FAILED;
        }
        if (link == null) {
            err.println("admin-bootstrap: an admin with that email already exists; nothing written");
            return FAILED;
        }
        String url = origin + "/admin/setup#" + link.token() + "\n";
        FileAttribute<Set<PosixFilePermission>> mode = PosixFilePermissions.asFileAttribute(OWNER_ONLY);
        try (FileChannel ch = FileChannel.open(path, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), mode);
             Writer w = Channels.newWriter(ch, StandardCharsets.UTF_8)) {
            w.write(url);
        } catch (FileAlreadyExistsException e) {
            err.println("admin-bootstrap: " + path + " appeared meanwhile; the admin exists without a link");
            return FAILED;
        } catch (IOException e) {
            err.println("admin-bootstrap: cannot write " + path + " (" + e.getClass().getSimpleName()
                    + "); the admin exists without a link");
            return FAILED;
        }
        try {
            // The umask may narrow the creation mode, never widen it; set it exactly.
            Files.setPosixFilePermissions(path, OWNER_ONLY);
        } catch (IOException e) {
            err.println("admin-bootstrap: cannot set the mode of " + path);
            return FAILED;
        }
        log.info("Created an invited venue admin; the setup link is in a 0600 file");
        out.println(path);
        return OK;
    }

    private static int usage(PrintStream err, String why) {
        err.println("admin-bootstrap: " + why);
        err.println("usage: admin-bootstrap --email <email> --out <file> [--name <display name>] [--origin <origin>]");
        return USAGE;
    }
}
