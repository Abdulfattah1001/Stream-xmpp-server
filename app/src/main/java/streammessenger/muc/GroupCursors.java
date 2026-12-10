package streammessenger.muc;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

public final class GroupCursors {
    private record Key(String g, String u) {}
    private static final class C { final AtomicLong acked = new AtomicLong(), read = new AtomicLong(); volatile boolean dirty; }
    private final ConcurrentHashMap<Key, C> map = new ConcurrentHashMap<>();
    private final GroupRepository repo;
    private final ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "group-cursors"); t.setDaemon(true); return t; });

    public GroupCursors(GroupRepository repo) { this.repo = repo; sched.scheduleWithFixedDelay(this::flushAll, 30, 30, TimeUnit.SECONDS); }

    /** Whose position: the user for their main phone, "user#slot" for a linked device. */
    public static String key(String userId, int slot) { return slot == 1 ? userId : userId + "#" + slot; }

    public void advance(String g, String u, long v)     { C c = map.computeIfAbsent(new Key(g, u), k -> new C()); if (c.acked.accumulateAndGet(v, Math::max) == v) c.dirty = true; }
    public void advanceRead(String g, String u, long v) { C c = map.computeIfAbsent(new Key(g, u), k -> new C()); c.read.accumulateAndGet(v, Math::max); c.dirty = true; }
    public long acked(String g, String u, long dbValue) { C c = map.get(new Key(g, u)); return c == null ? dbValue : Math.max(dbValue, c.acked.get()); }
    public Optional<long[]> peek(String g, String u)    { C c = map.get(new Key(g, u)); return c == null ? Optional.empty() : Optional.of(new long[]{c.acked.get(), c.read.get()}); }

    public void flushUser(String u) { flush(e -> e.getKey().u().equals(u) || e.getKey().u().startsWith(u + "#")); }
    public void flushAll()          { flush(e -> true); }
    private void flush(Predicate<Map.Entry<Key, C>> f) {
        List<GroupRepository.CursorRow> rows = new ArrayList<>();
        for (var e : map.entrySet()) if (f.test(e) && e.getValue().dirty) {
            e.getValue().dirty = false;
            rows.add(new GroupRepository.CursorRow(e.getKey().g(), e.getKey().u(), e.getValue().acked.get(), e.getValue().read.get()));
        }
        try { repo.flushCursors(rows); } catch (SQLException ex) { rows.forEach(r -> map.get(new Key(r.groupId(), r.userId())).dirty = true); }
    }
}
