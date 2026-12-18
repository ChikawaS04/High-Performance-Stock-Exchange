package http;

import db.Database;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * One auth executor thread's read-write database connection (P24-2, shared with the upgrade lane in P24-3): opened
 * when first needed, kept between requests, and replaced once when it turns out to have died while idle. Confined
 * to its thread.
 */
final class AuthConnection {

    /** One request's database work; it may run twice, so it must be one transaction. */
    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private final ApiService.ConnectionSource source;
    private final int statementTimeoutMs;
    private Connection connection;

    AuthConnection(ApiService.ConnectionSource source, int statementTimeoutMs) {
        this.source = source;
        this.statementTimeoutMs = statementTimeoutMs;
    }

    /**
     * Runs {@code work}. A connection kept from an earlier request that cannot reach the database is replaced and
     * the work run once more; one opened for this request is not retried. After any failure none is kept.
     */
    <T> T run(Work<T> work) throws SQLException {
        boolean fresh = connection == null;
        try {
            if (fresh) connection = open();
            return work.run(connection);
        } catch (SQLException e) {
            close();
            if (fresh || !Database.isUnavailable(e)) throw e;
        } catch (RuntimeException e) {
            close();
            throw e;
        }
        try {
            connection = open();
            return work.run(connection);
        } catch (SQLException | RuntimeException e) {
            close();
            throw e;
        }
    }

    private Connection open() throws SQLException {
        Connection c = source.connect();
        try {
            try (Statement s = c.createStatement()) {
                s.execute("SET statement_timeout = " + statementTimeoutMs);
            }
            c.setAutoCommit(false);
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            return c;
        } catch (SQLException e) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // already failing
            }
            throw e;
        }
    }

    void close() {
        Connection c = connection;
        connection = null;
        if (c == null) return;
        try {
            c.close();
        } catch (SQLException ignored) {
            // nothing to recover
        }
    }
}
