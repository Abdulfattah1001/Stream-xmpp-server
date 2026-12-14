package streammessenger.service;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import org.slf4j.LoggerFactory;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.logging.Logger;

import streammessenger.db.DatabaseManager;
import streammessenger.session.Session;
import streammessenger.session.SessionRegistry;
import streammessenger.stanza.PrivacyHandler;

public final class PresenceService {
    private final Logger logger = Logger.getLogger(PresenceService.class.getName());
    private static final long OFFLINE_GRACE_MS = 8_000;     // absorbs mobile reconnect flapping
    private static final int  PUSH_CAP = 2_000;             // above this, watchers pull instead of being pushed

    private final SessionRegistry registry;
    private final DatabaseManager db;
    private final String domain;
    private final ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
    private final ConcurrentHashMap<String, ScheduledFuture<?>> pendingOffline = new ConcurrentHashMap<>();

    /** How often online users' last_seen is refreshed, so a crash leaves it at most this stale. */
    private static final long HEARTBEAT_MS = 60_000;

    public PresenceService(SessionRegistry registry, DatabaseManager db, String domain) {
        this.registry = registry;
        this.db = db;
        this.domain = domain;
        // last_seen used to be written only when a session closed cleanly. After a crash or kill it
        // stayed at the user's login time. Refresh it for everyone online, once a minute.
        sched.scheduleWithFixedDelay(this::heartbeat, HEARTBEAT_MS, HEARTBEAT_MS, MILLISECONDS);
    }

    private void heartbeat() {
        try {
            Set<String> online = new java.util.HashSet<>();
            for (Session s : registry.getAllSessions()) {
                if (s.isAuthenticated() && s.getUid() != null && s.isAnnounced()) online.add(s.getUid());   // not a phone fetching in the background
            }
            if (!online.isEmpty()) db.touchLastSeen(online);
            // Contacts added since they connected: start telling them about those people now, not at the next connect
            for (Session s : registry.getAllSessions()) {
                if (s.isReady() && s.isClientActive() && s.getUid() != null && !db.getContactEdges(s.getUid()).equals(registry.watchedBy(s))) onUserOnline(s);
            }
        } catch (Exception e) {
            logger.warning("last_seen heartbeat failed: " + e.getMessage());
        }
    }

    private String jid(String uid) { return uid + "@" + domain; }

    /** Activation hook: first client activity after READY. */
    public void onUserOnline(Session s) {
        // The app isn't on screen (woken by a push to fetch messages): not online. <active/> calls this again.
        if (!s.isClientActive()) return;
        String uid = s.getUid();
        var f = pendingOffline.remove(uid);
        if (f != null) f.cancel(false);                        // reconnected within grace: nobody ever saw "offline"

        registry.watch(s, db.getContactEdges(uid));
        broadcast(uid, "<presence from='" + jid(uid) + "'/>");  // tell watchers
        s.setAnnounced(true);

        // probe: tell THIS session about each contact, one batched query
        Set<String> contacts = registry.watchedBy(s);
        Map<String, Timestamp> lastSeen = db.getLastSeenBatch(contacts);

        // The server only increments once, making the client inbound to be higher than the server outbound stanza
        for (String c : contacts) {
            if (!registry.readySessions(c).isEmpty()) {
                // Write each stanza individually so SM tracks outboundSeq++ for each contact
                s.writeXML("<presence from='" + jid(c) + "'/>");

            } else if (canSeeLastSeen(c, uid)) {
                Timestamp ts = lastSeen.get(c);
                String delayTag = (ts != null)
                        ? "<delay xmlns='urn:xmpp:delay' stamp='" + ts.toInstant() + "'/>"
                        : "";
                s.writeXML("<presence from='" + jid(c) + "' type='unavailable'>" + delayTag + "</presence>");
            } else {
                // Offline but last seen is hidden from this user: still say "offline" (no time).
                // Sending nothing left them showing the last "online" they heard, e.g. from before a server crash.
                s.writeXML("<presence from='" + jid(c) + "' type='unavailable'/>");
            }
        }
    }

    /** Lifecycle hook: a session closed. */
    public void onSessionGone(String uid, Instant lastActivity) {
        pendingOffline.put(uid, sched.schedule(() -> {
            pendingOffline.remove(uid);
            //if (!registry.readySessions(uid).isEmpty()) return;     // still online on another device / reconnected
            if(!registry.activeSessions(uid).isEmpty()) return;
            
            db.setLastSeen(uid, lastActivity);
            String xml = "<presence from='" + jid(uid) + "' type='unavailable'>"
                       + "<delay xmlns='urn:xmpp:delay' stamp='" + lastActivity + "'/></presence>";
            broadcast(uid, xml);
        }, OFFLINE_GRACE_MS, MILLISECONDS));
    }

    private void broadcast(String uid, String xml) {

        Set<Session> watchers = registry.interestedIn(uid);
        if (watchers.size() > PUSH_CAP) return;                // big accounts: clients pull on chat open
        boolean unavailable = xml.contains("type='unavailable'");
        
        for (Session w : watchers) {
            if (!w.isReady() || w.getUid().equals(uid)) continue;
            if (unavailable && !canSeeLastSeen(uid, w.getUid())) {
                w.writeXML("<presence from='" + jid(uid) + "' type='unavailable'/>");   // offline, no timestamp
                continue;
            }
            w.writeXML(xml);
        }
    }

    public boolean canSeeLastSeen(String ownerUid, String viewerUid) {
        PrivacyHandler.Privacy p = db.getPrivacy(ownerUid).orElseGet(PrivacyHandler.Privacy::defaults);
        // 1. per-user exceptions (ALLOW / DENY) win; 2. otherwise everyone/contacts/nobody
        for (var ex : db.getPrivacyExceptions(ownerUid)) {
            if (ex.field().equals("last_seen") && ex.jid().equals(viewerUid))
                return ex.type() == PrivacyHandler.PrivacyException.ExceptionType.ALLOW;
        }
        return switch (p.lastSeenVisibility()) {
            case "everyone" -> true;
            case "contacts" -> db.getContactEdges(ownerUid).contains(viewerUid);  // the owner has the viewer in their contacts
            default         -> false;
        };
    }
}