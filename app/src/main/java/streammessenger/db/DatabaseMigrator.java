package streammessenger.db;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import streammessenger.config.ServerConfig;

import java.util.logging.Logger;

public final class DatabaseMigrator {

    private static final Logger logger = Logger.getLogger(DatabaseMigrator.class.getName());

    private DatabaseMigrator() {}

    /** Runs the files of resources/db/migration that this database hasn't had. Once at the start, before the connection pool. */
    public static void migrate(ServerConfig config) {
        String password = System.getenv("DB_PASSWORD");
        if (password == null || password.isBlank()) throw new IllegalStateException("DB_PASSWORD environment variable is not set");
        try {
            int applied = migrate(config.getDbUrl(), config.getDbUser(), password);
            logger.info(applied == 0 ? "Database is up to date" : "Database: " + applied + " migration(s) applied");
        } catch (FlywayException e) {
            throw new IllegalStateException("Database migration failed, the server doesn't start. Run the Message API's migrations first "
                    + "(npm run migrate); db.migrate=false in config.properties skips this. " + e.getMessage(), e);
        }
    }

    /**
     * A database from before this ran has the tables already and no history: it starts at 0, and V1 and V2 find nothing to do.
     * The history table has its own name, since the Message API shares the database.
     */
    static int migrate(String url, String user, String password) {
        return Flyway.configure()
                .dataSource(url, user, password)
                .locations("classpath:db/migration")
                .table("xmpp_schema_history")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load().migrate().migrationsExecuted;
    }
}
