package streammessenger.session;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import streammessenger.db.DatabaseManager;
import streammessenger.exception.StreamException;

/**
 * Disconnects phones whose login has ended: the account moved to another phone, or a linked device was removed. The web
 * API only changes the sessions table, so this looks at it every few seconds. When the database can't be asked, nobody
 * is disconnected.
 */
public final class RevokedLoginSweeper {
    private static final Logger log = Logger.getLogger(RevokedLoginSweeper.class.getName());
    private static final int INTERVAL_SEC = 5;

    private final SessionRegistry registry;
    private final DatabaseManager db;

    public RevokedLoginSweeper(SessionRegistry registry, DatabaseManager db) { this.registry = registry; this.db = db; }

    public void start() {
        ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "revoked-logins"); t.setDaemon(true); return t; });
        sched.scheduleWithFixedDelay(this::sweep, INTERVAL_SEC, INTERVAL_SEC, TimeUnit.SECONDS);
    }

    void sweep() {
        try {
            List<Session> sessions = new ArrayList<>();
            Set<String> hashes = new HashSet<>();
            for (Session s : registry.getAllSessions()) {
                if (s.isAuthenticated() && s.getTokenHash() != null) { sessions.add(s); hashes.add(s.getTokenHash()); }
            }
            if (sessions.isEmpty()) return;
            Set<String> active = db.activeLogins(hashes);
            for (Session s : sessions) {
                if (active.contains(s.getTokenHash())) continue;
                log.info("Login ended, disconnecting uid=" + s.getUid() + " device=" + s.getSlot());
                s.writeStreamError(StreamException.Condition.NOT_AUTHORIZED, "session-ended");
                s.closeGracefully();
            }
        } catch (Exception e) {                                    // a dying scheduler would let revoked phones stay
            log.warning("revoked logins not checked: " + e);
        }
    }
}
