package streammessenger.security;

import static java.lang.Thread.sleep;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.logging.Logger;

import streammessenger.repository.MessageQueueRepository;
import streammessenger.session.Session;
import streammessenger.session.SessionRegistry;

public final class DeliveryService {
    private static final Logger log = Logger.getLogger(DeliveryService.class.getName());
    private static final int BATCH = 50, MAX_IN_FLIGHT = 200;
    private static final long TTL_SECONDS = 30L * 24 * 3600; // 30 days

    private final MessageQueueRepository repo;
    private final SessionRegistry registry;
    private final BiConsumer<String,String> offlineNotifier;   // (userId, kind) -> coalesced push
    private final ExecutorService pumps = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<String, Pump> pumpBySession = new ConcurrentHashMap<>();

    private static final class Pump {
        volatile boolean armed;
        final AtomicBoolean running = new AtomicBoolean(), dirty = new AtomicBoolean();
    }

    public DeliveryService(MessageQueueRepository repo, SessionRegistry registry, BiConsumer<String, String> offlineNotifier) {
        this.repo = repo;
        this.registry = registry;
        this.offlineNotifier = offlineNotifier;
    }

    /** The user's linked devices, besides their main phone (slot 1). */
    public interface LinkedDevices { java.util.Set<Integer> of(String userId) throws SQLException; }
    private volatile LinkedDevices linkedDevices = uid -> java.util.Set.of();
    public void setLinkedDevices(LinkedDevices l) { this.linkedDevices = l; }
    private record Linked(java.util.Set<Integer> slots, long at) {}
    private final ConcurrentHashMap<String, Linked> linkedCache = new ConcurrentHashMap<>();
    private static final long LINKED_CACHE_MS = 10_000;

    public java.util.Set<Integer> linkedSlots(String userId) {
        long now = System.currentTimeMillis();
        Linked l = linkedCache.get(userId);
        if (l != null && now - l.at() < LINKED_CACHE_MS) return l.slots();
        try {
            java.util.Set<Integer> slots = linkedDevices.of(userId);
            if (linkedCache.size() > 20_000) linkedCache.clear();
            linkedCache.put(userId, new Linked(slots, now));
            return slots;
        } catch (SQLException e) {
            log.warning("linked devices: " + e);
            return l == null ? java.util.Set.of() : l.slots();
        }
    }

    /** Something every device of the user can read. Persist FIRST: false only if it isn't stored for the main phone. */
    public boolean enqueue(String toUser, String fromUser, String messageId, String kind, String stanzaXml) {
        String to = bare(toUser);
        if (!enqueueTo(to, 1, fromUser, messageId, kind, stanzaXml)) return false;
        for (int slot : linkedSlots(to)) enqueueTo(to, slot, fromUser, messageId, kind, stanzaXml);
        return true;
    }

    /** For the user's own other devices: what one of them just did. */
    public void enqueueOwn(String uid, int exceptSlot, String messageId, String kind, String stanzaXml) {
        java.util.Set<Integer> linked = linkedSlots(uid);
        if (linked.isEmpty()) return;
        if (exceptSlot != 1) enqueueTo(uid, 1, uid, messageId, kind, stanzaXml);
        for (int slot : linked) if (slot != exceptSlot) enqueueTo(uid, slot, uid, messageId, kind, stanzaXml);
    }

    /** For one device (a message is encrypted separately for each). */
    public boolean enqueueTo(String toUser, int slot, String fromUser, String messageId, String kind, String stanzaXml) {
        String to = bare(toUser);
        try {
            repo.enqueue(to, slot, fromUser, messageId, kind, stanzaXml, TTL_SECONDS);
        } catch (SQLException e) {
            log.severe("enqueue failed: " + e);
            return false;
        }
        boolean mainOnline = false;
        for (Session s : registry.readySessions(to)) {
            if (s.getSlot() == slot) request(s);
            if (s.getSlot() == 1) mainOnline = true;
        }
        // A linked device doesn't get pushes yet: it catches up when it's opened. Its user's main phone does the ringing.
        if (slot == 1 && !mainOnline && !to.equals(fromUser)) offlineNotifier.accept(to, kind);
        return true;
    }

    private static String bare(String user) { return user.contains("@") ? user.substring(0, user.indexOf('@')) : user; }

    public void enqueueBatch(List<MessageQueueRepository.Row> rows) throws SQLException {
        repo.enqueueBatch(rows, TTL_SECONDS);
    }

    /** Called once per session on first client activity after READY. */
    public void arm(Session s) {
        log.info("ARMED CALLED");
        pump(s).armed = true; 
        try { onArmed.accept(s.getUid()); } catch (RuntimeException ignored) {}
        request(s); 
    }

    public void request(Session s) {
        Pump p = pump(s);
        if(!p.armed) log.info("PUMP IS NOT ARMED");
        if (!p.armed) return;
        p.dirty.set(true);
        if (p.running.compareAndSet(false, true)) pumps.execute(() -> run(s, p));
    }

    public interface ExtraPump { boolean pump(Session s) throws Exception; }   // true = every group caught up (live)
    private volatile ExtraPump extra = s -> true;
    public void setExtraPump(ExtraPump e) { this.extra = e; }

    private void run(Session s, Pump p) {
        try {
            while (p.dirty.getAndSet(false)) {
                boolean worked = false, queueEmpty = false;
                while (s.isReady() && s.inFlightDurable() < MAX_IN_FLIGHT) {   // 1:1 queue FIRST (SKDMs must precede group msgs)
                    var batch = repo.claimBatch(s.getUid(), s.getSlot(), s.getSessionId(), BATCH);
                    log.info("FETCH BATCH "+batch.size() +" FOR USER "+s.getUid());
                    if (batch.isEmpty()) { queueEmpty = true; break; }
                    worked = true;
                    for (int i = 0; i < batch.size(); i++) {
                        var it = batch.get(i);
                        if (!s.writeDurable(it.stanza(System.currentTimeMillis()), it.seq())) {
                            repo.requeueSeqs(batch.subList(i + 1, batch.size()).stream().map(MessageQueueRepository.QueuedItem::seq).toList());
                            s.closeQuietly(); return;
                        }
                    }
                }
                boolean groupsLive = extra.pump(s);
                if (queueEmpty && groupsLive && !p.dirty.get() && worked) s.writeRaw("<synced xmlns='urn:xmpp:custom:sync:0'/>");
            }
        } catch (Exception e) {
            log.warning("pump error: " + e);               // DB hiccup: retry shortly
            pumps.execute(() -> {
                try { sleep(1000); } catch (InterruptedException ignored) {}
                request(s);
            });
        }finally {
            p.running.set(false);
            if (p.dirty.get()) request(s);
        }
    }
    private void runOld(Session s, Pump p) {
        try {
            while (p.dirty.getAndSet(false)) {
                while (s.isReady() && s.inFlightDurable() < MAX_IN_FLIGHT) {
                    List<MessageQueueRepository.QueuedItem> batch =
                            repo.claimBatch(s.getUid(), s.getSlot(), s.getSessionId(), BATCH);
                    log.info("Pump claimed " + batch.size() + " rows for user " + s.getUid());
                    if (batch.isEmpty()) break;
                    
                    for (int i = 0; i < batch.size(); i++) {
                        var it = batch.get(i);
                        if (!s.writeDurable(it.stanza(System.currentTimeMillis()), it.seq())) {
                            // roll back the rest of the claimed batch, then drop the dead session
                            repo.requeueSeqs(batch.subList(i + 1, batch.size()).stream()
                                                  .map(MessageQueueRepository.QueuedItem::seq).toList());
                            s.closeQuietly();
                            return;
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warning("pump error: " + e);               // DB hiccup: retry shortly
            pumps.execute(() -> { 
                try { sleep(1000); } catch (InterruptedException ignored) {}
                request(s); 
            });
        } finally {
            p.running.set(false);
            if (p.dirty.get()) request(s);                 // lost-wakeup guard
        }
    }

    /** From SM <a h=N>. Runs off the reader thread. */
    public void onAcked(Session s, List<Long> dbSeqs) {
        if (dbSeqs.isEmpty()) return;
        pumps.execute(() -> {
            try {
                repo.ack(s.getUid(), dbSeqs);
            } catch (SQLException e) { 
                log.warning("ack: " + e); 
            }
            request(s);                                    // window reopened
        });
    }

    /** True while the item is still waiting for the recipient's device to acknowledge it. */
    public boolean isQueued(String toUser, String messageId, String kind) {
        String bareTo = toUser.contains("@") ? toUser.substring(0, toUser.indexOf('@')) : toUser;
        try { return repo.isQueued(bareTo, messageId, kind); }
        catch (SQLException e) { log.warning("isQueued: " + e); return false; }
    }

    /** True if the user's main phone is connected (that's the one pushes go to). */
    public boolean isReachable(String toUser) {
        String bareTo = toUser.contains("@") ? toUser.substring(0, toUser.indexOf('@')) : toUser;
        return registry.readySessions(bareTo).stream().anyMatch(s -> s.getSlot() == 1);
    }

    private volatile java.util.function.Consumer<String> onArmed = uid -> {};
    /** Called with the user id when a session becomes ready (used to reset push coalescing). */
    public void setOnArmed(java.util.function.Consumer<String> c) { this.onArmed = c; }

    public void ackNow(String userId, List<Long> seqs) throws SQLException { repo.ack(userId, seqs); }
    public void reassign(String oldSid, String newSid) throws SQLException { repo.reassignSession(oldSid, newSid); }
    public void requeueSession(String sid) { try { repo.requeueSession(sid); } catch (SQLException e) { log.warning(e.toString()); } }

    /**
     * What was written to a connection that won't be resumed goes back in the queue, and out again at once if the device
     * is connected anew. Without it those messages stayed "sent" to a connection that no longer exists: the device never
     * got them, until the server was restarted.
     */
    public void requeueLost(String userId, int slot, String sid) {
        try {
            int n = repo.requeueSession(sid);
            if (n > 0) log.info(n + " unconfirmed for " + userId + " back in the queue");
        } catch (SQLException e) {
            log.warning("requeue " + sid + ": " + e);
        }
        for (Session s : registry.readySessions(userId)) if (s.getSlot() == slot && !s.getSessionId().equals(sid)) request(s);
    }

    /** True if this device has another connection that is ready. */
    public boolean connectedElsewhere(Session gone) {
        return gone.getUid() != null && registry.readySessions(gone.getUid()).stream()
                .anyMatch(s -> s != gone && s.getSlot() == gone.getSlot());
    }
    public void onSessionClosed(Session s) { pumpBySession.remove(s.getSessionId()); }
    private Pump pump(Session s) { return pumpBySession.computeIfAbsent(s.getSessionId(), k -> new Pump()); }
}