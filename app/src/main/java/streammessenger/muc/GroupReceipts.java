package streammessenger.muc;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import streammessenger.session.Session;

/** Delivered/read FLOORS instead of per-member receipts. */
public final class GroupReceipts {
    private static final Logger logger = Logger.getLogger(GroupReceipts.class.getName());
    private final GroupService svc; private final GroupRepository repo;
    private final Set<String> dirty = ConcurrentHashMap.newKeySet();
    private final Map<String, long[]> last = new ConcurrentHashMap<>();           // group -> {deliveredFloor, readFloor}
    public GroupReceipts(GroupService svc, GroupRepository repo, ScheduledExecutorService s) { this.svc = svc; this.repo = repo; s.scheduleWithFixedDelay(this::tick, 2, 2, TimeUnit.SECONDS); }
    public void markDirty(String g) { dirty.add(g); }

    public void onRead(Session s, String g, long upto) {
        logger.info("Group receipts onRead called: "+upto);
        svc.cursors.advanceRead(g, s.getUid(), Math.min(upto, svc.committedHead(g))); dirty.add(g);
    }
    private void tick() {
        for (String g : new ArrayList<>(dirty)) {
            dirty.remove(g);
            try {
                GroupState st = svc.stateOf(g); if (st == null) continue;
                Map<String, long[]> db = repo.cursorsOf(g);
                long dMin = Long.MAX_VALUE, rMin = Long.MAX_VALUE; int n = 0;
                for (var m : db.entrySet()) {
                    long[] c = svc.cursors.peek(g, m.getKey()).orElse(m.getValue());
                    dMin = Math.min(dMin, Math.max(c[0], m.getValue()[0])); rMin = Math.min(rMin, Math.max(c[1], m.getValue()[1])); n++;
                }
                if (n <= 1) continue;
                long[] prev = last.put(g, new long[]{dMin, rMin});
                if (prev != null && prev[0] == dMin && prev[1] == rMin) continue;
                String xml = "<message id='" + UUID.randomUUID() + "'><group-receipts xmlns='urn:xmpp:group:0' group='" + g + "' delivered='" + dMin + "' read='" + rMin + "'/></message>";
                for (Session s : svc.watchersOf(g)) if (s.isReady() && s.isClientActive()) s.writeXML(xml);   // clients ignore if they sent nothing
            } catch (SQLException | RuntimeException e) { /* next tick */ }
        }
    }
}