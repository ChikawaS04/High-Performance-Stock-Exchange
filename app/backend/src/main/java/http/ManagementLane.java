package http;

import db.Database;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * One management lane's database connection (P24-7a), confined to its thread. It is opened by the first request that
 * needs it, so a venue nobody administers holds none, and kept after that.
 *
 * <p>Unlike {@link AuthConnection} it never repeats work: a commit whose answer was lost may have happened, and a
 * second run would make a second key or deposit. Instead a kept connection is tested before it is used.
 */
final class ManagementLane {

    static final int STATEMENT_TIMEOUT_MS = 5_000;
    /** Below the statement timeout, so waiting for a row or the ledger is told apart from a slow statement. */
    static final int LOCK_TIMEOUT_MS = 3_000;
    private static final int TEST_TIMEOUT_SECONDS = 2;

    private final ApiService.ConnectionSource source;
    private Connection connection;

    ManagementLane(ApiService.ConnectionSource source) {
        this.source = source;
    }

    /** A connection that answered just now, with no transaction open. */
    Connection ready() throws SQLException {
        if (connection != null && !connection.isValid(TEST_TIMEOUT_SECONDS)) close();
        if (connection == null) connection = open();
        return connection;
    }

    private Connection open() throws SQLException {
        Connection c = source.connect();
        try {
            try (Statement s = c.createStatement()) {
                s.execute("SET statement_timeout = " + STATEMENT_TIMEOUT_MS);
                s.execute("SET lock_timeout = " + LOCK_TIMEOUT_MS);
            }
            c.setAutoCommit(false);
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            return c;
        } catch (SQLException e) {
            closeQuietly(c);
            throw e;
        }
    }

    /** Ends a transaction that failed. The connection is dropped when that fails too, or when it is the cause. */
    void rollback(Throwable cause) {
        if (connection == null) return;
        if (Database.isUnavailable(cause)) {
            close();
            return;
        }
        try {
            connection.rollback();
        } catch (SQLException e) {
            close();
        }
    }

    void close() {
        Connection c = connection;
        connection = null;
        if (c != null) closeQuietly(c);
    }

    private static void closeQuietly(Connection c) {
        try {
            c.close();
        } catch (SQLException ignored) {
            // nothing to recover
        }
    }
}
