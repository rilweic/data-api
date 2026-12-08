package com.dataapi.datasource.executor;

import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tracks a live MySQL origin query (CONNECTION_ID + unique SQL comment tag) so that on caller timeout
 * or abnormal client disconnect we can issue KILL QUERY and verify real server-side termination via
 * information_schema.PROCESSLIST BEFORE releasing the physical concurrency lease. Uses an independent
 * control connection supplier (when provided) so cancellation never starves on a saturated query pool (ADR-0007).
 */
@Slf4j
public class MySqlExecutionTracker {

    @FunctionalInterface
    public interface ControlConnectionSupplier {
        Connection open() throws SQLException;
    }

    private final String queryTag;
    private final ControlConnectionSupplier controlConnectionSupplier;
    private final AtomicReference<DataSource> dataSourceRef = new AtomicReference<>();
    private final AtomicReference<Long> connectionIdRef = new AtomicReference<>();
    private final AtomicReference<Statement> statementRef = new AtomicReference<>();
    private final AtomicReference<Connection> connectionRef = new AtomicReference<>();
    private final Object connectionMonitor = new Object();
    private boolean connectionReleased;
    private boolean originCancellationCompleted;

    public MySqlExecutionTracker(String requestId) {
        this(requestId, null);
    }

    public MySqlExecutionTracker(String requestId, ControlConnectionSupplier controlConnectionSupplier) {
        this.controlConnectionSupplier = controlConnectionSupplier;
        String safe = requestId != null ? requestId.replaceAll("[^a-zA-Z0-9_-]", "") : "";
        if (safe.length() > 24) {
            safe = safe.substring(0, 24);
        }
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        this.queryTag = "daq_" + (safe.isEmpty() ? "req" : safe) + "_" + suffix;
    }

    public String getQueryTag() {
        return queryTag;
    }

    /**
     * Embeds the unique query tag into a SELECT statement so information_schema.PROCESSLIST can identify it unambiguously.
     */
    public String tagSql(String sql) {
        if (sql == null) {
            return null;
        }
        String trimmed = sql.trim();
        if (trimmed.length() >= 7 && trimmed.substring(0, 7).equalsIgnoreCase("SELECT ")) {
            return "SELECT /* " + queryTag + " */ " + trimmed.substring(7);
        }
        return "/* " + queryTag + " */ " + trimmed;
    }

    public void bind(DataSource dataSource, long connectionId, Statement statement, Connection connection) {
        synchronized (connectionMonitor) {
            this.dataSourceRef.set(dataSource);
            this.connectionIdRef.set(connectionId);
            this.statementRef.set(statement);
            this.connectionRef.set(connection);
            this.connectionReleased = false;
            this.originCancellationCompleted = false;
        }
    }

    public boolean wasDispatchedToOrigin() {
        return dataSourceRef.get() != null && connectionIdRef.get() != null;
    }

    /**
     * Best-effort immediate cancellation triggered when caller times out:
     * cancels the JDBC statement and sends KILL QUERY <connectionId> on a separate connection.
     */
    public void cancelOnOrigin() {
        synchronized (connectionMonitor) {
            if (connectionReleased) return;
            cancelOnOriginLocked();
        }
    }

    public void closeConnection(Connection connection, boolean completedNormally) {
        synchronized (connectionMonitor) {
            try {
                if (!completedNormally && !connectionReleased && wasDispatchedToOrigin()) {
                    cancelOnOriginLocked();
                }
                if (!connectionReleased) {
                    connection.close();
                }
            } catch (Exception e) {
                log.debug("Failed to close tracked MySQL connection for tag={}: {}", queryTag, e.getMessage());
            } finally {
                if (connectionRef.get() == connection) {
                    connectionReleased = true;
                    statementRef.set(null);
                }
            }
        }
    }

    private void cancelOnOriginLocked() {
        if (originCancellationCompleted) return;
        Statement stmt = statementRef.get();
        if (stmt != null) {
            try {
                stmt.cancel();
            } catch (Exception e) {
                log.debug("JDBC Statement.cancel failed for tag={}: {}", queryTag, e.getMessage());
            }
        }
        sendKillQuery();
        originCancellationCompleted = true;
    }

    /**
     * Synchronously verifies on MySQL server (information_schema.PROCESSLIST) that the origin query
     * has actually terminated. Retries KILL QUERY + PROCESSLIST check briefly; returns false if still
     * running or if server state cannot be confirmed (forcing caller to retain lease & arm shared drain).
     */
    public boolean confirmOriginTerminated() {
        if (!wasDispatchedToOrigin()) {
            // Never reached MySQL (e.g. failed during AST audit or parameter validation)
            return true;
        }
        DataSource ds = dataSourceRef.get();
        Long connId = connectionIdRef.get();
        if (ds == null || connId == null) {
            return false;
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            try (Connection controlConn = openControlConnection()) {
                int running = countRunningOnServer(controlConn, connId);
                if (running == 0) {
                    return true;
                }
                log.warn("MySQL origin query tag={} connId={} is STILL active on server (attempt={}); issuing KILL QUERY",
                        queryTag, connId, attempt + 1);
                killQueryOnConnection(controlConn, connId);
            } catch (Exception e) {
                log.warn("Unable to confirm MySQL origin termination for tag={} connId={}: {}",
                        queryTag, connId, e.getMessage());
                return false;
            }
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        // Final check after last KILL QUERY
        try (Connection controlConn = openControlConnection()) {
            return countRunningOnServer(controlConn, connId) == 0;
        } catch (Exception e) {
            log.warn("Final MySQL origin termination check failed for tag={} connId={}: {}",
                    queryTag, connId, e.getMessage());
            return false;
        }
    }

    private void sendKillQuery() {
        Long connId = connectionIdRef.get();
        if (connId == null || connId <= 0) {
            return;
        }
        try (Connection controlConn = openControlConnection()) {
            killQueryOnConnection(controlConn, connId);
        } catch (Exception e) {
            log.debug("KILL QUERY {} failed for tag={}: {}", connId, queryTag, e.getMessage());
        }
    }

    private Connection openControlConnection() throws SQLException {
        if (controlConnectionSupplier != null) {
            return controlConnectionSupplier.open();
        }
        DataSource ds = dataSourceRef.get();
        if (ds == null) {
            throw new SQLException("No DataSource bound for control connection");
        }
        return ds.getConnection();
    }

    private void killQueryOnConnection(Connection controlConn, long connId) {
        try (Statement killStmt = controlConn.createStatement()) {
            killStmt.execute("KILL QUERY " + connId);
        } catch (Exception e) {
            log.debug("KILL QUERY {} ignored (may have already finished): {}", connId, e.getMessage());
        }
    }

    private int countRunningOnServer(Connection controlConn, long connId) throws Exception {
        String checkSql = "SELECT COUNT(*) FROM information_schema.PROCESSLIST "
                + "WHERE COMMAND = 'Query' AND INFO NOT LIKE '%PROCESSLIST%' "
                + "AND (INFO LIKE ? OR (ID = ? AND INFO LIKE ?))";
        try (PreparedStatement ps = controlConn.prepareStatement(checkSql)) {
            String likePattern = "%" + queryTag + "%";
            ps.setString(1, likePattern);
            ps.setLong(2, connId);
            ps.setString(3, likePattern);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 1;
            }
        }
    }
}
