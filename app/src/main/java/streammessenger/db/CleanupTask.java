package streammessenger.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Deletes what nobody can get any more, every hour (the first time 5 minutes after start):
 * <ul>
 *   <li>statuses a day after they expired or were deleted, with who could see and who saw them (foreign key)</li>
 *   <li>messages that weren't collected in time: each carries its own expiry, 30 days for chats</li>
 *   <li>saved connections that are too old to resume</li>
 *   <li>sessions logged out more than 30 days ago</li>
 * </ul>
 * A status's photo or video isn't touched: its address is inside the encrypted post, so this server never knows it.
 */
public final class CleanupTask {

    private static final Logger logger = Logger.getLogger(CleanupTask.class.getName());

    /** Rows per statement: a big backlog must not lock a table people are writing to. */
    static final int BATCH = 5000;

    /** What's deleted, by name. MySQL; each ends in the batch's LIMIT. */
    static final Map<String, String> JOBS = new LinkedHashMap<>();
    static {
        JOBS.put("statuses", "DELETE FROM status_posts WHERE expires_at < NOW(3) - INTERVAL 1 DAY OR deleted_at < NOW(3) - INTERVAL 1 DAY");
        JOBS.put("undelivered messages", "DELETE FROM message_queue WHERE expires_at < NOW()");
        JOBS.put("old offline messages", "DELETE FROM offline_messages WHERE COALESCE(expires_at, created_at + INTERVAL 30 DAY) < NOW()");
        JOBS.put("saved connections", "DELETE FROM sm_sessions WHERE expires_at < NOW()");
        JOBS.put("logged-out sessions", "DELETE FROM session_tokens WHERE revoked_at < NOW() - INTERVAL 30 DAY");
    }

    private final ConnectionPool pool;

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "db-cleanup");
                t.setDaemon(true);
                return t;
            });

    public CleanupTask(ConnectionPool pool) {
        this.pool = pool;
    }

    public void start() {
        scheduler.scheduleWithFixedDelay(this::runCleanup, 5, 60, TimeUnit.MINUTES);
        logger.info("Database cleanup runs every hour");
    }

    public void stop() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(30, TimeUnit.SECONDS)) scheduler.shutdownNow();
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** One job failing doesn't stop the others. Returns how many rows each deleted; -1 for one that failed. */
    Map<String, Integer> runCleanup() {
        long start = System.currentTimeMillis();
        Map<String, Integer> deleted = new LinkedHashMap<>();
        JOBS.forEach((name, sql) -> {
            try {
                deleted.put(name, delete(sql + " LIMIT " + BATCH));
            } catch (Exception e) {     // anything that got out would silently end the schedule
                logger.warning("Cleanup of " + name + " failed: " + e.getMessage());
                deleted.put(name, -1);
            }
        });
        logger.info("Database cleanup in " + (System.currentTimeMillis() - start) + " ms, rows deleted: " + deleted);
        return deleted;
    }

    private int delete(String sql) throws SQLException {
        int total = 0;
        while (true) {
            int rows;
            try (Connection conn = pool.getConnection(); PreparedStatement stmt = conn.prepareStatement(sql)) {
                rows = stmt.executeUpdate();
                conn.commit();
            }
            total += rows;
            if (rows < BATCH) return total;
        }
    }
}
