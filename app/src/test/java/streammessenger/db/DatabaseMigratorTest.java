package streammessenger.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.DriverManager;

import static org.junit.jupiter.api.Assertions.*;

/** Needs a throwaway database, empty or with the Message API's tables: TEST_DB_URL, TEST_DB_USER, TEST_DB_PASSWORD. */
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class DatabaseMigratorTest {
    private final String url = System.getenv("TEST_DB_URL"), user = System.getenv("TEST_DB_USER"), password = System.getenv("TEST_DB_PASSWORD");

    @Test
    void makesTheTablesOnceAndLeavesThemAloneAfterwards() throws Exception {
        // What the Message API makes and V1 refers to
        try (var c = DriverManager.getConnection(url, user, password); var st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS users (user_id VARCHAR(32) NOT NULL PRIMARY KEY) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci");
            st.execute("CREATE TABLE IF NOT EXISTS `groups` (group_id CHAR(36) NOT NULL PRIMARY KEY) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci");
        }
        DatabaseMigrator.migrate(url, user, password);
        assertEquals(0, DatabaseMigrator.migrate(url, user, password));
        try (var c = DriverManager.getConnection(url, user, password)) {
            for (String t : new String[]{"message_queue", "call_records", "pending_receipts", "status_posts", "status_audience"})
                try (var rs = c.getMetaData().getTables(c.getCatalog(), null, t, null)) { assertTrue(rs.next(), t); }
        }
    }
}
