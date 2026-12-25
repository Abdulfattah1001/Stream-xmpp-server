package streammessenger.muc;



import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import streammessenger.repository.MessageQueueRepository;
import streammessenger.session.Session;
import streammessenger.util.Ids;
import streammessenger.util.Xml;


final class GroupActor implements Runnable {
    private static final int MAX_MEMBERS = 1024, MAX_SKDM_ITEMS = 2048;
    private static final Logger log = Logger.getLogger(GroupActor.class.getName());
    private final String groupId; private final GroupService svc; private final GroupRepository repo; private final GroupMeta meta;
    private final BlockingQueue<Cmd> mailbox = new LinkedBlockingQueue<>(20_000);
    private final Map<String, Long> recent = new LinkedHashMap<>(16, .75f, true) {
        protected boolean removeEldestEntry(Map.Entry<String, Long> e) { return size() > 10_000; } };
    private volatile GroupState state; private long head; private volatile boolean stopped;
    /** Opened once the state is loaded (or loading failed): IQ handlers wait on it instead of seeing null. */
    private final java.util.concurrent.CountDownLatch loaded = new java.util.concurrent.CountDownLatch(1);

    GroupActor(String g, GroupService svc, GroupRepository repo, GroupMeta meta) { this.groupId = g; this.svc = svc; this.repo = repo; this.meta = meta; }

    GroupState state() { return state; }

    /**
     * The state, waiting up to {@code ms} for a freshly started actor to load it. Actors are dropped after 10 idle
     * minutes and a new one loads on its own thread, so state() is null for a moment: link previews then said
     * "link doesn't work", snapshots and link requests were refused as "forbidden".
     */
    GroupState awaitState(long ms) {
        try { loaded.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return state;
    }


    public boolean isStopped() {
        return stopped;
    }

    void stop() { stopped = true; }
    void submit(Cmd c) { if (!mailbox.offer(c)) c.reply.accept(Cmd.Result.err("resource-constraint")); }


    @Override public void run() {
        try {
            reload();
            loaded.countDown();
        } catch (Throwable e) {
            loaded.countDown();
            log.log(Level.WARNING,"CRITICAL: GroupActor failed to start/reload for group " + groupId, e);
            stopped = true;
            failAll("internal-server-error");
            svc.invalidateActor(groupId);
            return;
        }

        List<Cmd> batch = new ArrayList<>(64);
        while (!stopped) {
            try {
                Cmd first = mailbox.poll(1, TimeUnit.SECONDS);
                if (first == null) continue;
                batch.clear();
                batch.add(first);
                mailbox.drainTo(batch, 63);
                process(batch);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable e) {
                log.log(Level.WARNING,"CRITICAL: Unhandled error in GroupActor loop for group " + groupId, e);
            }
        }

        stopped = true;
        log.log(Level.WARNING, "GroupActor thread exiting for group: {}", groupId);
        failAll("service-unavailable");
        svc.invalidateActor(groupId);
    }

    private void reload() throws SQLException {
        GroupState s = repo.loadState(groupId);
        if (s == null) log.info("UNKNOWN GROUP");
        if (s == null) throw new SQLException("unknown group");
        long[] hf = repo.headAndFloor(groupId);
        state = s; head = hf[0]; meta.floor = hf[1]; meta.head.accumulateAndGet(head, Math::max);
    }
    private void failAll(String err) { Cmd c; while ((c = mailbox.poll()) != null) c.reply.accept(Cmd.Result.err(err)); }

    private void process(List<Cmd> batch) {
        List<Entry> accepted = new ArrayList<>();
        for (Cmd c : batch) {
            try {
                Long dup = recent.get(c.eventId);
                if (dup == null && c.retry && c.type != Cmd.Type.SKDM) dup = repo.findGseq(groupId, c.eventId);
                if (dup != null) { c.reply.accept(Cmd.Result.ok(dup, state.epoch)); continue; }
                if (c.type == Cmd.Type.SKDM) { handleSkdm(c); continue; }
                String err = validate(c);
                if (err != null) { c.reply.accept(Cmd.Result.err(err, state.epoch)); continue; }
                accepted.add(c.type == Cmd.Type.MSG ? buildMsg(c, ++head) : buildSys(c, ++head));   // shadow-applies membership
            } catch (SQLException e) { c.reply.accept(Cmd.Result.err("internal-server-error")); }
        }

        if (accepted.isEmpty()) return;

        try { repo.commitBatch(groupId, accepted, head); }
        catch (SQLException | RuntimeException e) {
            svc.log.warning("commit failed " + groupId + ": " + e);
            try { reload(); } catch (SQLException | RuntimeException ex) { stopped = true; log.log(Level.WARNING,"ACTOR DIED ON STARTUP for group " + groupId, e); }   // drop shadow state
            for (Entry en : accepted) en.cmd().reply.accept(Cmd.Result.err("temporary"));
            return;
        }
        meta.head.set(head);                                                   // BEFORE fan-out (pump's caught-up check)
        for (Entry e : accepted) {
            recent.put(e.eventId(), e.gseq());
            e.cmd().reply.accept(Cmd.Result.ok(e.gseq(), e.epoch()));          // server-received only after commit
            svc.cursors.advance(groupId, GroupCursors.key(e.sender(), e.cmd().origin == null ? 1 : e.cmd().origin.getSlot()), e.gseq());
            svc.afterCommit(groupId, e, state);
        }
    }

    private String validate(Cmd c) {
        if (c.type == Cmd.Type.SYS && "join".equals(c.sysType)) {             // invite link (checked by the handler)
            c.subject = c.sender; c.role = "member";
            if (state.members.containsKey(c.sender)) return "conflict";
            return state.memberCount >= MAX_MEMBERS ? "resource-constraint" : null;
        }
        Member m = state.members.get(c.sender);
        if (m == null) return "forbidden";
        if (c.type == Cmd.Type.MSG) {
            if ("admins".equals(state.sendPolicy) && m.role() != Role.ADMIN) return "forbidden";
            if (c.epoch != state.epoch) return "epoch-mismatch";
            return null;
        }
        boolean admin = m.role() == Role.ADMIN;
        switch (c.sysType) {
            case "add":      if (!admin && !"all".equals(state.joinPolicy)) return "forbidden";   // "Add other members" permission
                             if (state.members.containsKey(c.subject)) return "conflict";
                             return state.memberCount >= MAX_MEMBERS ? "resource-constraint" : null;
            case "remove":   if (!state.members.containsKey(c.subject)) return "item-not-found";
                             return admin ? null : "forbidden";
            case "leave":    c.subject = c.sender;
                             return state.isAdmin(c.sender) && state.adminCount() == 1 && state.memberCount > 1 ? "last-admin" : null;
            case "role":     if (!admin) return "forbidden";
                             if (!state.members.containsKey(c.subject)) return "item-not-found";
                             return "member".equals(c.role) && state.isAdmin(c.subject) && state.adminCount() == 1 ? "last-admin" : null;
            case "info":     return admin || "all".equals(state.editPolicy) ? null : "forbidden";
            case "delete":   return admin ? null : "forbidden";
            case "settings": if (!admin) return "forbidden";
                             for (String k : List.of("send_policy", "edit_policy", "join_policy")) {
                                 String v = c.fields.get(k);
                                 if (v != null && !v.equals("all") && !v.equals("admins")) return "bad-request";
                             }
                             return null;
            default:         return "bad-request";
        }
    }

    private Entry buildMsg(Cmd c, long gseq) {
        String xml = "<message type='groupchat' id='" + Xml.esc(c.eventId) + "' from='" + groupId + "/" + c.sender
                + "' gseq='" + gseq + "' epoch='" + state.epoch + "' ts='" + System.currentTimeMillis() + "' pv='" + svc.profileVersion(c.sender) + "'>"
                + c.body.xml() + "</message>";                                  // c.body = the <encrypted> element, opaque
        return new Entry(gseq, c, c.eventId, c.sender, "msg", state.epoch, xml, null, null, null, true);
    }

    private Entry buildSys(Cmd c, long gseq) {

        GroupMutations.Mutation mut; String type; String extra = "";
        switch (c.sysType) {
            case "add": case "join": {
                Role r = "add".equals(c.sysType) && "admin".equals(c.role) ? Role.ADMIN : Role.MEMBER;
                state.members.put(c.subject, new Member(c.subject, r, gseq, 0)); state.memberCount++;
                mut = GroupMutations.add(groupId, c.subject, r, gseq); type = "member_added";
                state.infoVersion++; extra = infoXml(); break; }                // bootstrap info rides in the event
            case "remove": case "leave":
                state.members.remove(c.subject); state.memberCount--; state.epoch++; state.infoVersion++;
                mut = GroupMutations.remove(groupId, c.subject, gseq); type = c.sysType.equals("leave") ? "member_left" : "member_removed"; break;
            case "delete":
                state.members.clear(); state.memberCount = 0; state.epoch++; state.infoVersion++;
                mut = GroupMutations.delete(groupId, gseq); type = "group_deleted"; break;
            case "role": {
                Role r = "admin".equals(c.role) ? Role.ADMIN : Role.MEMBER; Member o = state.members.get(c.subject);
                state.members.put(c.subject, new Member(c.subject, r, o.joinedGseq(), o.mutedUntilMs())); state.infoVersion++;
                mut = GroupMutations.role(groupId, c.subject, r); type = "role_changed"; break; }
            case "info":
                state.name = c.fields.getOrDefault("name", state.name);
                state.description = c.fields.getOrDefault("description", state.description);
                state.avatarRef = c.fields.getOrDefault("avatar", state.avatarRef); state.infoVersion++;
                mut = GroupMutations.info(groupId, state.name, state.description, state.avatarRef); type = "info_changed"; extra = infoXml(); break;
            default:
                state.sendPolicy = c.fields.getOrDefault("send_policy", state.sendPolicy);
                state.editPolicy = c.fields.getOrDefault("edit_policy", state.editPolicy);
                state.joinPolicy = c.fields.getOrDefault("join_policy", state.joinPolicy); state.infoVersion++;
                mut = GroupMutations.settings(groupId, state.sendPolicy, state.editPolicy, state.joinPolicy); type = "settings_changed"; extra = infoXml();
        }
        String xml = "<message type='groupchat' id='" + Xml.esc(c.eventId) + "' from='" + groupId + "' gseq='" + gseq + "' ts='" + System.currentTimeMillis() + "'>"
                + "<group-event xmlns='urn:xmpp:group:0' type='" + type + "' actor='" + c.sender + "' subject='" + Xml.esc(c.subject == null ? "" : c.subject)
                + "' role='" + Xml.esc(c.role == null ? "" : c.role) + "' info_version='" + state.infoVersion + "' epoch='" + state.epoch
                + "' sig='" + Xml.esc(c.sig == null ? "" : c.sig) + "' nonce='" + Xml.esc(c.nonce)  + "'>" + extra + "</group-event></message>";
        return new Entry(gseq, c, c.eventId, c.sender, "system", state.epoch, xml, mut, c.sysType, c.subject, false);
    }

    private static String digest(String payload) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(payload.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h, 0, 6);
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private String infoXml() {
        return "<info name='" + Xml.esc(state.name) + "' description='" + Xml.esc(state.description == null ? "" : state.description)
             + "' avatar='" + Xml.esc(state.avatarRef == null ? "" : state.avatarRef) + "' send_policy='" + state.sendPolicy
             + "' edit_policy='" + state.editPolicy + "' join_policy='" + state.joinPolicy + "' count='" + state.memberCount + "'/>";
    }

    /** Validate in the actor (ordered against membership changes); the heavy insert runs OFF the actor thread. */
    private void handleSkdm(Cmd c) {
        if (!state.members.containsKey(c.sender))         {  c.reply.accept(Cmd.Result.err("forbidden")); return; }
        if (c.epoch != state.epoch)                       { c.reply.accept(Cmd.Result.err("epoch-mismatch", state.epoch)); return; }
        if (c.items.size() > MAX_SKDM_ITEMS)              { c.reply.accept(Cmd.Result.err("bad-request")); return; }
        List<MessageQueueRepository.Row> rows = new ArrayList<>(c.items.size());
        for (Tree it : c.items) {
            String to = Ids.userId(it.attr("to"));
            int slot;
            try { slot = it.attr("device") == null ? 1 : Integer.parseInt(it.attr("device")); }
            catch (NumberFormatException e)               { c.reply.accept(Cmd.Result.err("bad-request")); return; }
            // Never to a non-member. The others still get theirs: refusing the whole batch meant one person who had just
            // left kept the key from everybody.
            if (to == null || !state.members.containsKey(to)) continue;
            // The digest makes a NEW key in the same epoch (periodic rotation, reinstall, re-key) a new queue row:
            // the queue keeps the old payload on a duplicate id, so the recipient would never get the new key.
            // The same key re-sent (client retry) still dedupes.
            String id = "skdm:" + groupId + ":" + c.epoch + ":" + c.sender + "." + c.device + ">" + to + "." + it.attr("device")
                    + ":" + digest(it.text.toString());
            String xml = "<message id='" + Xml.esc(id) + "' from='" + c.sender + "' to='" + to + "' type='chat'>"
                    + "<skdm xmlns='urn:xmpp:e2ee:group:0' group='" + groupId + "' epoch='" + c.epoch + "' from_device='" + Xml.esc(c.device)
                    + "' to_device='" + Xml.esc(it.attr("device")) + "' ptype='" + Xml.esc(it.attr("ptype")) + "'>"
                    + Xml.esc(it.text.toString()) + "</skdm></message>";
            rows.add(new MessageQueueRepository.Row(to, slot, c.sender, id, "skdm", xml));
        }
        int epoch = state.epoch;
        svc.skdmPool.execute(() -> {
            try { svc.delivery.enqueueBatch(rows);
                for (MessageQueueRepository.Row r : rows) {
                    for (Session s : svc.registry.sessionsOf(r.to())) {
                        if (s.isReady()) {
                            svc.delivery.request(s);
                        }
                    }
                }
                c.reply.accept(Cmd.Result.ok(0, epoch)); }
            catch (SQLException e) { c.reply.accept(Cmd.Result.err("temporary")); }
        });
    }
}
