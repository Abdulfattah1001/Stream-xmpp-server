package streammessenger.xep.sm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.Socket;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import streammessenger.db.ConnectionPool;
import streammessenger.repository.MessageQueueRepository;
import streammessenger.security.DeliveryService;
import streammessenger.session.Session;
import streammessenger.session.SessionRegistry;
import streammessenger.session.SessionState;

/** A message written to a connection that turned out to be dead. Needs a throwaway database: TEST_DB_URL, TEST_DB_USER, TEST_DB_PASSWORD. */
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class LostConnectionTest {
    private static final String URL = System.getenv("TEST_DB_URL"), USER = System.getenv("TEST_DB_USER"), PASSWORD = System.getenv("TEST_DB_PASSWORD");
    private static final long MINUTE = 60_000;
    private static ConnectionPool pool;
    private static MessageQueueRepository repo;
    private static final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();

    @BeforeAll
    static void open() throws Exception {
        try (var c = DriverManager.getConnection(URL, USER, PASSWORD); var st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS message_queue");
            st.execute("CREATE TABLE message_queue (seq BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, message_id VARCHAR(80) NOT NULL, to_user_id VARCHAR(32) NOT NULL, "
                    + "from_user_id VARCHAR(32) NOT NULL, kind VARCHAR(32) NOT NULL, payload MEDIUMTEXT NOT NULL, status ENUM('pending','sent') NOT NULL DEFAULT 'pending', "
                    + "sent_session_id VARCHAR(64) NULL, attempts INT NOT NULL DEFAULT 0, created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), "
                    + "expires_at TIMESTAMP NOT NULL, to_device INT NOT NULL DEFAULT 1, UNIQUE KEY uq_msg (to_user_id, message_id, kind))");
        }
        pool = new ConnectionPool(URL, USER, PASSWORD, 1, 4, 5_000);
        repo = new MessageQueueRepository(pool);
    }

    @AfterAll static void close() { timer.shutdownNow(); pool.shutdown(); }

    private final SessionRegistry registry = SessionRegistry.getInstance();
    private final StreamManagementHandler sm = new StreamManagementHandler(registry, new DeliveryService(repo, registry, (u, k) -> {}), null, null);
    private final String bob = "u_" + UUID.randomUUID().toString().substring(0, 8);

    private Session phone() {
        String id = UUID.randomUUID().toString();
        Session s = new Session(new Socket(), id, timer);
        s.setUid(bob);
        s.setContactId(bob + "@localhost");
        s.setLogin("hash", 1);
        s.setSessionState(SessionState.AUTHENTICATED);
        s.enableStreamManagement("sm-" + id, true);
        return s;
    }

    /** A message for Bob, written to this connection. */
    private void writtenTo(Session s) throws Exception {
        repo.enqueue(bob, 1, "u_ada", UUID.randomUUID().toString(), "chat", "<message/>", 3600);
        assertEquals(1, repo.claimBatch(bob, 1, s.getSessionId(), 50).size());
    }

    private int waiting() throws Exception { return repo.claimBatch(bob, 1, "next", 50).size(); }

    @Test
    void waitsInTheQueueAgainOnceTheConnectionCantBeResumed() throws Exception {
        Session s = phone();
        writtenTo(s);
        sm.onSessionDisconnect(s);
        sm.cleanExpiredStates(System.currentTimeMillis() + 4 * MINUTE);
        assertEquals(0, waiting(), "still the resumed connection's to send");
        sm.cleanExpiredStates(System.currentTimeMillis() + 6 * MINUTE);
        assertEquals(1, waiting());
    }

    @Test
    void atOnceWhenThePhoneHasSignedInAnew() throws Exception {
        Session old = phone(), now = phone();
        writtenTo(old);
        now.setReady(true);
        registry.bindAuthenticatedSession(now.getContactId(), now, null);
        sm.onSessionDisconnect(old);
        assertEquals(1, waiting());
    }
}
