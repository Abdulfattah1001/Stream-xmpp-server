package streammessenger.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import streammessenger.config.ServerConfig;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Needs a MySQL to empty and fill: CLEANUP_TEST_DB=jdbc:mysql://host:port/something_test, CLEANUP_TEST_USER and
 * DB_PASSWORD. Tables already there (a copy of the server's real definitions) are used as they are.
 */
@EnabledIfEnvironmentVariable(named = "CLEANUP_TEST_DB", matches = "jdbc:mysql://.*_test")
class CleanupTaskTest {

    private static final String[] TABLES = {
            "users (user_id VARCHAR(32) PRIMARY KEY)",
            "status_posts (status_id CHAR(36) PRIMARY KEY, owner_user_id VARCHAR(32) NOT NULL, ciphertext MEDIUMTEXT NOT NULL, expires_at DATETIME(3) NOT NULL, deleted_at DATETIME(3))",
            "status_audience (status_id CHAR(36), viewer_user_id VARCHAR(32), PRIMARY KEY (status_id, viewer_user_id), FOREIGN KEY (status_id) REFERENCES status_posts (status_id) ON DELETE CASCADE)",
            "message_queue (seq BIGINT AUTO_INCREMENT PRIMARY KEY, message_id VARCHAR(80), to_user_id VARCHAR(32), from_user_id VARCHAR(32), kind VARCHAR(32), payload MEDIUMTEXT, expires_at TIMESTAMP NOT NULL)",
            "offline_messages (id BIGINT AUTO_INCREMENT PRIMARY KEY, message_id VARCHAR(64), from_user_id VARCHAR(20), to_user_id VARCHAR(20), message_type VARCHAR(20), encrypted_content TEXT, created_at TIMESTAMP NULL, expires_at TIMESTAMP NULL)",
            "sm_sessions (sm_id VARCHAR(64) PRIMARY KEY, user_id VARCHAR(32), expires_at TIMESTAMP NOT NULL)",
            "session_tokens (id BIGINT AUTO_INCREMENT PRIMARY KEY, user_id VARCHAR(32), token_hash VARCHAR(64), revoked_at TIMESTAMP NULL)",
    };

    @Test
    void deletesWhatIsOverAndKeepsTheRest() throws Exception {
        ConnectionPool pool = new ConnectionPool(new ServerConfig.Builder()
                .sslContext(javax.net.ssl.SSLContext.getDefault()).dbUrl(System.getenv("CLEANUP_TEST_DB")).dbUser(System.getenv("CLEANUP_TEST_USER")).build());
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            for (String t : TABLES) s.execute("CREATE TABLE IF NOT EXISTS " + t);
            for (String t : List.of("status_audience", "status_posts", "message_queue", "offline_messages", "sm_sessions", "session_tokens")) s.execute("DELETE FROM " + t);
            s.execute("INSERT IGNORE INTO users (user_id) VALUES ('u_ann')");

            s.execute("INSERT INTO status_posts (status_id, owner_user_id, ciphertext, expires_at, deleted_at) VALUES " +
                    "('live','u_ann','x', NOW() + INTERVAL 5 HOUR, NULL), ('just-over','u_ann','x', NOW() - INTERVAL 5 HOUR, NULL)," +
                    "('just-deleted','u_ann','', NOW() + INTERVAL 5 HOUR, NOW()), ('over','u_ann','x', NOW() - INTERVAL 25 HOUR, NULL)," +
                    "('deleted','u_ann','', NOW() + INTERVAL 5 HOUR, NOW() - INTERVAL 25 HOUR)");
            s.execute("INSERT INTO status_audience (status_id, viewer_user_id) VALUES ('live','u_bob'), ('over','u_bob'), ('deleted','u_bob')");
            // More than one batch
            StringBuilder many = new StringBuilder("INSERT INTO message_queue (message_id, to_user_id, from_user_id, kind, payload, expires_at) VALUES ('waiting','u_ann','u_bob','chat','x', NOW() + INTERVAL 1 DAY)");
            for (int i = 0; i < CleanupTask.BATCH + 10; i++) many.append(",('m").append(i).append("','u_ann','u_bob','chat','x', NOW() - INTERVAL 1 MINUTE)");
            s.execute(many.toString());
            s.execute("INSERT INTO offline_messages (message_id, from_user_id, to_user_id, message_type, encrypted_content, created_at, expires_at) VALUES " +
                    "('new','u_ann','u_ann','text','x', NOW(), NULL), ('old','u_ann','u_ann','text','x', NOW() - INTERVAL 31 DAY, NULL), ('over','u_ann','u_ann','text','x', NOW(), NOW() - INTERVAL 1 DAY)");
            s.execute("INSERT INTO sm_sessions (sm_id, user_id, expires_at) VALUES ('now','u_ann', NOW() + INTERVAL 5 MINUTE), ('old','u_ann', NOW() - INTERVAL 5 MINUTE)");
            s.execute("INSERT INTO session_tokens (user_id, token_hash, revoked_at) VALUES ('u_ann','in',NULL), ('u_ann','out',NOW()), ('u_ann','long-out',NOW() - INTERVAL 31 DAY)");
            c.commit();
        }

        CleanupTask task = new CleanupTask(pool);
        assertEquals(Map.of("statuses", 2, "undelivered messages", CleanupTask.BATCH + 10, "old offline messages", 2,
                "saved connections", 1, "logged-out sessions", 1), task.runCleanup());
        assertEquals(List.of("just-deleted", "just-over", "live"), column(pool, "SELECT status_id FROM status_posts ORDER BY 1"));
        assertEquals(List.of("live"), column(pool, "SELECT status_id FROM status_audience"));
        assertEquals(List.of("waiting"), column(pool, "SELECT message_id FROM message_queue"));
        assertEquals(List.of("new"), column(pool, "SELECT message_id FROM offline_messages"));
        assertEquals(List.of("now"), column(pool, "SELECT sm_id FROM sm_sessions"));
        assertEquals(List.of("in", "out"), column(pool, "SELECT token_hash FROM session_tokens ORDER BY 1"));
        assertTrue(task.runCleanup().values().stream().allMatch(n -> n == 0), "nothing left the second time");
    }

    private static List<String> column(ConnectionPool pool, String sql) throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = pool.getConnection(); Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            while (r.next()) out.add(r.getString(1));
        }
        return out;
    }
}
