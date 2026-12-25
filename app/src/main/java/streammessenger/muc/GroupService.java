package streammessenger.muc;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.github.benmanes.caffeine.cache.RemovalListener;
import com.google.common.cache.RemovalNotification;

import org.jspecify.annotations.Nullable;

import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import streammessenger.security.DeliveryService;
import streammessenger.session.Session;
import streammessenger.session.SessionRegistry;
import streammessenger.util.Ids;
import streammessenger.util.Xml;

public final class GroupService implements DeliveryService.ExtraPump {
    static final Logger log = Logger.getLogger(GroupService.class.getName());
    private static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{8,64}");

    private static final int PAGE = 100, MAX_IN_FLIGHT = 200;
    final GroupRepository repo; final DeliveryService delivery; final SessionRegistry registry;
    final BiConsumer<String, String> offlineNotifier; final ToLongFunction<String> profileVersion; final Predicate<String> rateOk;
    final GroupCursors cursors; final ExecutorService skdmPool = Executors.newVirtualThreadPerTaskExecutor();
    private final ExecutorService actorExec = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<String, GroupMeta> metas = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<Session>> watchers = new ConcurrentHashMap<>();
    private final Cache<String, GroupActor> actors = Caffeine.newBuilder().expireAfterAccess(Duration.ofMinutes(10))
            .removalListener((RemovalListener<String, GroupActor>) (key, value, cause) -> {
                if(value != null) value.stop();
            })
            .build();
    final Cache<String, List<String>> groupsCache = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(60)).maximumSize(200_000).build();
    private final String domain;
    private GroupReceipts receipts;

    private final ScheduledExecutorService maintainance;

    public GroupService(GroupRepository repo, DeliveryService d, SessionRegistry r, BiConsumer<String, String> notifier,
                        ToLongFunction<String> pv, Predicate<String> rateOk, String domain) {
        this.repo = repo; this.delivery = d; this.registry = r; this.offlineNotifier = notifier; this.profileVersion = pv;
        this.rateOk = rateOk; this.domain = domain; this.cursors = new GroupCursors(repo);
        d.setExtraPump(this);
        this.maintainance = Executors.newSingleThreadScheduledExecutor(ra -> {
            Thread t = new Thread(ra, "group-maintainance-job");
            t.setDaemon(true);
            return  t;
        });
        startMaintenanceJobs();
    }

    private void startMaintenanceJobs() {
        // Run the pruning job every 1 hour, starting 1 hour after server boot
        maintainance.scheduleAtFixedRate(() -> {
            try {
                log.info("Starting scheduled group log pruning (TTL: 30 days)...");
                repo.pruneLogs(30);
                log.info("Group log pruning completed successfully.");
            } catch (Throwable t) {
                // Catch Throwable (not just Exception) to prevent the scheduled thread from dying silently
                log.log(Level.SEVERE, "CRITICAL: Scheduled group log pruning failed!", t);
            }
        }, 1, 1, TimeUnit.HOURS);
    }

    public void setReceipts(GroupReceipts receipts) {
        this.receipts = receipts;
    }

    public GroupReceipts getReceipts() {
        return receipts;
    }

    public long profileVersion(String u) { return profileVersion.applyAsLong(u); }
    GroupMeta meta(String g) { return metas.computeIfAbsent(g, k -> new GroupMeta()); }
    public long committedHead(String g) { return meta(g).head.get(); }
    public void invalidateActor(String groupId) {
        actors.invalidate(groupId);
    }

    GroupActor actor(String g) {
        GroupActor a = actors.getIfPresent(g);
        if (a != null && a.isStopped()) {
            log.warning("Evicting stopped actor from cache for group: " + g);
            actors.invalidate(g);
            a = null;
        }
        if (a == null) {
            a = actors.get(g, k -> {
                GroupActor newActor = new GroupActor(k, this, repo, meta(k));
                actorExec.execute(newActor);
                return newActor;
            });
        }
        return a;
    }

    // ------------------------------------------------------------------ inbound
    public void submitMessage(Session s, Tree msg) {
        String g = Ids.userId(msg.attr("to")), id = msg.attr("id"); Tree enc = msg.child("encrypted");
        if (g == null || id == null || enc == null) { replyMsgErr(s, id, new Cmd.Result(false, "bad-request", 0, 0)); return; }
        if (!rateOk.test(s.getUid() + ":" + g)) { replyMsgErr(s, id, Cmd.Result.err("policy-violation")); return; }

        Cmd c = new Cmd(Cmd.Type.MSG, s, id, "1".equals(msg.attr("r")), r -> {
            if (r.ok()) s.writeXML("<message id='" + UUID.randomUUID() + "'><server-received xmlns='urn:xmpp:receipts' id='" + Xml.esc(id) + "' gseq='" + r.gseq() + "'/></message>");
            else replyMsgErr(s, id, r); });

        try { c.epoch = Integer.parseInt(msg.attr("epoch")); } catch (RuntimeException e) { replyMsgErr(s, id, Cmd.Result.err("bad-request")); return; }
        c.body = enc;
        actor(g).submit(c);
    }
    private void replyMsgErr(Session s, String id, Cmd.Result r) {
        String type = r.error().equals("temporary") || r.error().equals("resource-constraint") ? "wait" : "cancel";
        String cond = switch (r.error()) { case "epoch-mismatch" -> "not-acceptable"; case "temporary" -> "internal-server-error"; default -> r.error(); };
        s.writeXML("<message type='error' id='" + Xml.esc(id == null ? "" : id) + "'><error type='" + type + "'><" + cond
                + " xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/>" + (r.error().equals("epoch-mismatch")
                ? "<epoch-mismatch xmlns='urn:xmpp:group:0' current='" + r.epoch() + "'/>" : "") + "</error></message>");
    }

    public void submitSys(Session s, String iqId, String g, String sysType, Tree cmd) { submitSys(s, iqId, g, sysType, cmd, ok -> {}); }

    /** [after] hears whether it was accepted. */
    void submitSys(Session s, String iqId, String g, String sysType, Tree cmd, java.util.function.Consumer<Boolean> after) {
        String nonce = cmd.attr("nonce");
        if (nonce == null || !NONCE.matcher(nonce).matches()) { after.accept(false); GroupHandler.iqError(s, iqId, "bad-request"); return; }
        Cmd c = new Cmd(Cmd.Type.SYS, s, "sys:" + g + ":" + sysType + ":" + nonce, "1".equals(cmd.attr("r")), r ->
        { after.accept(r.ok()); if (r.ok()) GroupHandler.iqResult(s, iqId, "<seq xmlns='urn:xmpp:group:0' group='" + g + "' gseq='" + r.gseq() + "' epoch='" + r.epoch() + "'/>");
        else GroupHandler.iqError(s, iqId, r.error()); });
        c.sysType = sysType; c.subject = Ids.userId(cmd.attr("user")); c.role = cmd.attr("role");
        c.sig = cmd.attr("sig");c.fields = cmd.attrs; c.nonce = nonce;
        if (sysType.equals("add") && c.subject != null && !askedToJoin(g, c.subject) && !repo.refusingToBeAdded(s.getUid(), List.of(c.subject)).isEmpty()) {
            after.accept(false);
            GroupHandler.iqError(s, iqId, "not-allowed"); return;       // they only let their contacts add them
        }
        /*if (sysType.equals("add")) {                                   // card is looked up HERE, never on the actor thread
            ProfileCards.Card cd = cards.card(c.subject);
            c.cardXml = "<card u='" + c.subject + "' n='" + Xml.esc(cd.name()) + "' pv='" + cd.version() + "'/>";
        }*/
        actor(g).submit(c);
    }

    private boolean askedToJoin(String g, String u) {
        try { return repo.hasJoinRequest(g, u); } catch (SQLException e) { return false; }
    }

    /** The group's admins who are connected are told that someone asks to join; the others ask when they connect. */
    void tellAdmins(String g, GroupState st, String who) {
        String xml = "<message type='groupchat' id='" + UUID.randomUUID() + "' from='" + g + "'><join-request xmlns='urn:xmpp:group:0' group='" + g + "' u='" + Xml.esc(who) + "'/></message>";
        for (Member m : st.members.values()) if (m.role() == Role.ADMIN) {
            boolean on = false;
            for (Session s : registry.sessionsOf(m.userId())) if (s.isReady()) { s.writeXML(xml); on = true; }
            if (!on) offlineNotifier.accept(m.userId(), "group");
        }
    }

    public void submitSkdm(Session s, String iqId, String g, Tree batch) {
        Cmd c = new Cmd(Cmd.Type.SKDM, s, iqId, false, r -> { if (r.ok()) GroupHandler.iqResult(s, iqId, "");
                                                               else GroupHandler.iqError(s, iqId, r.error()); });
        try { c.epoch = Integer.parseInt(batch.attr("epoch")); } catch (RuntimeException e) { GroupHandler.iqError(s, iqId, "bad-request"); return; }
        c.device = String.valueOf(s.getSlot());
        c.items = batch.kids;
        actor(g).submit(c);
    }

    // ------------------------------------------------------------------ create
    public void create(Session s, String iqId, Tree cmd, java.util.function.Predicate<Collection<String>> allExist) {
        String name = cmd.attr("name");
        Set<String> members = new LinkedHashSet<>();
        for (Tree k : cmd.kids) if (k.name.equals("m") && !Ids.userId(k.attr("u")).equals(s.getUid())) members.add(Ids.userId(k.attr("u")));
        if (members.size() > 1023) { GroupHandler.iqError(s, iqId, "resource-constraint"); return; }
        if (name == null || name.isBlank() || !allExist.test(members)) { GroupHandler.iqError(s, iqId, "bad-request"); return; }
        // Someone who only lets their contacts add them, and doesn't have the creator in theirs: the app says so
        if (!repo.refusingToBeAdded(s.getUid(), members).isEmpty()) { GroupHandler.iqError(s, iqId, "not-allowed"); return; }
        String g = "g_" + HexFormat.of().formatHex(randomBytes(6)), eventId = "sys:" + g + ":created";
        StringBuilder roster = new StringBuilder("<members>");
        roster.append("<m u='").append(s.getUid()).append("' r='admin'/>");
        for (String m : members) roster.append("<m u='").append(m).append("' r='member'/>");
        roster.append("</members>");
        String xml = "<message type='groupchat' id='" + eventId + "' from='" + g + "' gseq='1' ts='" + System.currentTimeMillis() + "'><group-event xmlns='urn:xmpp:group:0' type='created' actor='"
                + s.getUid() + "' subject='' role='' info_version='1' epoch='1' sig='" + Xml.esc(cmd.attr("sig") == null ? "" : cmd.attr("sig"))
                + "' nonce='" + Xml.esc(cmd.attr("nonce") == null ? "" : cmd.attr("nonce")) + "'>"
                + "<info name='" + Xml.esc(name) + "' description='' avatar='' send_policy='all' edit_policy='admins' join_policy='admins' count='" + (members.size() + 1) + "'/>"
                + roster + "</group-event></message>";                      // full roster inside the event: creator & members need no snapshot
        try { repo.createGroup(g, name, s.getUid(), members, eventId, xml); }
        catch (SQLException e) { GroupHandler.iqError(s, iqId, "internal-server-error"); return; }
        meta(g).head.set(1);
        List<String> all = new ArrayList<>(members);
        all.add(s.getUid());
        for (String u : all) bindUser(g, u, 0, 1);
        for (String m : members) wakeIfOffline(m);          // else they hear of the group only once someone writes in it
        GroupHandler.iqResult(s, iqId, "<created xmlns='urn:xmpp:group:0' group='" + g + "' gseq='1' epoch='1'/>");
    }

    // ------------------------------------------------------------------ fan-out
    /** Runs on the group's actor thread right after commit. */
    void afterCommit(String g, Entry e, GroupState st) {
        Set<Session> ws = watchers.getOrDefault(g, Set.of());
        for (Session s : ws) {
            if (s == e.cmd().origin) {
                // Always advance the sender's cursor and send the ack/result
                //TODO:  advanceOrigin(s, g, e.gseq());

                // If it is a standard chat message, skip the echo.
                // If it IS a system event (like info_changed), let it fall through to offerLive!
                if (e.sysType() == null) {
                    continue;
                }
            }

            // Broadcast the stanza to the socket
            offerLive(s, g, e.gseq(), e.payload());
        }

        if (e.sysType() != null) onMembership(g, e);
        if (e.pushworthy()) pushOffline(g, e, st, ws);
        groupTouched(g);
    }
    /*void afterCommit(String g, Entry e, GroupState st) {
        Set<Session> ws = watchers.getOrDefault(g, Set.of());
        for (Session s : ws) {
            if (s == e.cmd().origin) {
                //offerLive(s, g, e.gseq(), e.payload()); // Patch added this to push live updates back to the sender
                advanceOrigin(s, g, e.gseq()); continue; }   // origin got server-received(gseq)
            offerLive(s, g, e.gseq(), e.payload());
        }
        if (e.sysType() != null) onMembership(g, e);
        if (e.pushworthy()) pushOffline(g, e, st, ws);
        groupTouched(g);
    }*/

    private void advanceOrigin(Session s, String g, long gseq) {
        SessionGroupState st = s.groupState(g);
        if (st == null) return;
        synchronized (st) { if (st.isLive() && st.sent() == gseq - 1) st.setSent(gseq); }
    }

    private void offerLive(Session s, String g, long gseq, String xml) {
        SessionGroupState st = s.groupState(g);
        if (st == null) return;
        synchronized (st) {
            if (!st.isLive() || gseq <= st.sent() || gseq > st.left()) return;
            if (gseq != st.sent() + 1 || s.outboxDepth() > 500 || s.unackedCount() > 800) {   // gap or slow consumer => pull
                st.setLive(false); delivery.request(s); return;
            }
            if (!s.writeGroup(xml, g, gseq)) return;                                           // failure closed the session
            st.setSent(gseq);
        }
    }

    private void onMembership(String g, Entry e) {
        switch (e.sysType()) {
            case "add", "join" -> {
                bindUser(g, e.subject(), e.gseq() - 1, e.gseq());
                groupsCache.invalidate(e.subject());
                if (!e.subject().equals(e.sender())) wakeIfOffline(e.subject());
            }
            case "remove", "leave" -> { for (Session s : registry.sessionsOf(e.subject())) unbind(s, g, e.gseq()); groupsCache.invalidate(e.subject()); }
            case "delete" -> {
                for (Session s : new ArrayList<>(watchers.getOrDefault(g, Set.of()))) { unbind(s, g, e.gseq()); groupsCache.invalidate(s.getUid()); }
                watchers.remove(g);
            }
            default -> {}
        }
    }

    /** Not in the group any more: gets everything up to [last], the event that says so, and nothing after. */
    private void unbind(Session s, String g, long last) {
        SessionGroupState st = s.groupState(g);
        if (st != null) synchronized (st) {
            if (st.sent() >= last) s.dropGroupState(g);                       // delivered live
            else { st.setLeft(last); st.setLive(false); delivery.request(s); }
        }
        Set<Session> w = watchers.get(g); if (w != null) w.remove(s);
    }

    private void bindUser(String g, String userId, long sentBefore, long joined) {
        for (Session s : registry.sessionsOf(userId)) {
            if (!s.isReady()) continue;
            s.putGroupStateIfAbsent(g, new SessionGroupState(sentBefore, joined));
            watchers.computeIfAbsent(g, k -> ConcurrentHashMap.newKeySet()).add(s);
            delivery.request(s);
        }
    }

    /** Wakes someone's phone, so it connects and learns it was added to a group. */
    private void wakeIfOffline(String userId) {
        for (Session s : registry.sessionsOf(userId)) if (s.isReady()) return;
        offlineNotifier.accept(userId, "group");
    }

    private void pushOffline(String g, Entry e, GroupState st, Set<Session> ws) {
        Set<String> online = new HashSet<>();
        for (Session s : ws) if (s.isReady()) online.add(s.getUid());
        long now = System.currentTimeMillis();
        List<String> looksOnline = new ArrayList<>();
        for (Member m : st.members.values()) {
            if (m.userId().equals(e.sender()) || m.mutedUntilMs() >= now) continue;
            if (!online.contains(m.userId())) offlineNotifier.accept(m.userId(), "group");   // coalesced per user (20-30s) inside the notifier
            else looksOnline.add(m.userId());
        }
        // A phone whose socket still looks open (asleep, lost its network) doesn't acknowledge: wake it after 15 s,
        // as 1:1 messages do. Its main phone's acknowledged position says whether it got this one.
        if (looksOnline.isEmpty()) return;
        long gseq = e.gseq();
        maintainance.schedule(() -> {
            for (String u : looksOnline)
                if (cursors.acked(g, GroupCursors.key(u, 1), 0) < gseq) {
                    log.info("Group " + g + " message " + gseq + " not acknowledged by " + u + " after 15 s: waking");
                    offlineNotifier.accept(u, "group");
                }
        }, 15, java.util.concurrent.TimeUnit.SECONDS);
    }

    // ------------------------------------------------------------------ session lifecycle
    public void onSessionActive(Session s) {
        try {
            log.info("SESSION ACTIVE FOR "+s.getUid());
            String u = s.getUid();
            // A linked device catches up on its own; until it has read something it starts where the main phone is
            String key = GroupCursors.key(u, s.getSlot());
            Map<String, Long> own = s.getSlot() == 1 ? Map.of() : repo.deviceCursors(key);
            for (GroupRepository.Membership m : repo.membershipsOf(u)) {
                GroupMeta mt = meta(m.groupId()); mt.head.accumulateAndGet(m.head(), Math::max); mt.floor = m.floor();
                long cur = Math.max(Math.max(cursors.acked(m.groupId(), key, own.getOrDefault(m.groupId(), m.ackedGseq())), m.joinedGseq() - 1),
                                    s.resumedGroupFloor().getOrDefault(m.groupId(), 0L));
                SessionGroupState st = new SessionGroupState(cur, m.joinedGseq());
                if (m.leftGseq() != Long.MAX_VALUE) {                          // left or removed while this phone was away
                    if (cur < m.leftGseq()) { st.setLeft(m.leftGseq()); s.putGroupStateIfAbsent(m.groupId(), st); }
                    continue;
                }
                s.putGroupStateIfAbsent(m.groupId(), st);
                watchers.computeIfAbsent(m.groupId(), k -> ConcurrentHashMap.newKeySet()).add(s);
            }
            delivery.request(s);
        } catch (SQLException e) { log.warning("group bind failed, closing: " + e); s.closeQuietly(); }
    }


    public void onSessionClosed(Session s) {
        for (String g : s.groupIds()) { Set<Session> w = watchers.get(g); if (w != null) w.remove(s); }
        cursors.flushUser(s.getUid());
    }

    public void onAcked(String userId, int slot, Map<String, Long> groupMax) {
        groupMax.forEach((g, m) -> cursors.advance(g, GroupCursors.key(userId, slot), m));
    }

    // ------------------------------------------------------------------ catch-up pump
    @Override public boolean pump(Session s) throws SQLException {
        boolean allLive = true;
        for (String g : new ArrayList<>(s.groupIds())) {
            SessionGroupState st = s.groupState(g);
            if (st == null) continue;
            GroupMeta mt = meta(g);
            int rounds = 0;
            while (!st.isLive() && s.isReady() && s.inFlightDurable() < MAX_IN_FLIGHT && rounds++ < 5) {
                if (st.sent() + 1 < mt.floor && st.sent() + 1 >= st.joined()) {              // history pruned past our cursor
                    if (st.left() == Long.MAX_VALUE) s.writeRaw("<group-resync xmlns='urn:xmpp:group:0' group='" + g + "' as_of='" + mt.floor + "'/>");
                    st.setSent(mt.floor - 1);
                }
                List<GroupRepository.LogRow> rows = repo.readLog(g, st.sent(), st.joined(), st.left(), PAGE);
                synchronized (st) {
                    for (GroupRepository.LogRow r : rows) {
                        // 1. If we somehow fetched an old message, just skip it.
                        if (r.gseq() <= st.sent()) {
                            continue;
                        }

                        // 2. We REMOVED the strict (r.gseq() != st.sent() + 1) check!
                        // If there's a gap (e.g. cursor is 0, message is 65), we just accept 65.

                        // 3. Write it to the socket
                        if (!s.writeGroup(r.payload(), g, r.gseq())) {
                            return false;
                        }

                        // 4. Advance the cursor to the actual gseq we just sent
                        st.setSent(r.gseq());
                    }

                    if (st.sent() >= Math.min(mt.head.get(), st.left())) {
                        if (st.left() == Long.MAX_VALUE) st.setLive(true); else s.dropGroupState(g);
                    }
                }
                /*List<GroupRepository.LogRow> rows = repo.readLog(g, st.sent(), st.joined(), st.left(), PAGE);   // OUTSIDE the lock
                synchronized (st) {
                    for (GroupRepository.LogRow r : rows) {
                        log.info("ROWS TO SENT IS: "+r.payload());
                        if (r.gseq() != st.sent() + 1) log.info("CAN'T SENT");
                        if (r.gseq() != st.sent() + 1) break;                             // raced with live; re-read next round
                        if (!s.writeGroup(r.payload(), g, r.gseq())) return false;
                        st.setSent(r.gseq());
                    }
                    if (st.sent() >= Math.min(mt.head.get(), st.left())) {
                        if (st.left() == Long.MAX_VALUE) st.setLive(true); else s.dropGroupState(g);
                    }
                }*/
            }
            SessionGroupState now = s.groupState(g);
            if (now != null && !now.isLive()) allLive = false;
        }
        return allLive;
    }

    // ------------------------------------------------------------------ misc
    public List<String> groupIdsOf(String u) {
        return groupsCache.get(u, k -> { try { return repo.groupIdsOf(k); } catch (SQLException e) { return List.of(); } });
    }
    public Set<Session> watchersOf(String g) { return watchers.getOrDefault(g, Set.of()); }
    public GroupState stateOf(String g) { return actor(g).state(); }               // may be null while loading
    /** The group's state, waiting (bounded) for it to load; null if the group doesn't exist or didn't load in time. */
    public GroupState loadedStateOf(String g) { return actor(g).awaitState(5_000); }
    private void groupTouched(String g) { receipts.markDirty(g); }

    private static byte[] randomBytes(int n) { byte[] b = new byte[n]; new SecureRandom().nextBytes(b); return b; }

    public void stop() {
        log.info("Shutting down GroupService...");


        if (maintainance != null && !maintainance.isShutdown()) {
            maintainance.shutdown();
            try {
                // Give it 2 seconds to finish a currently running prune job
                if (!maintainance.awaitTermination(2, TimeUnit.SECONDS)) {
                    maintainance.shutdownNow();
                }
            } catch (InterruptedException e) {
                maintainance.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }
}
