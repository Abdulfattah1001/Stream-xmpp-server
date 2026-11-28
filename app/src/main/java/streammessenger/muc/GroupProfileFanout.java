package streammessenger.muc;

import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import streammessenger.session.Session;
import streammessenger.session.SessionRegistry;

public final class GroupProfileFanout {
    private final GroupService groups; private final SessionRegistry registry;
    private final ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
    private final ExecutorService fanout = new ThreadPoolExecutor(2, 16, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(10_000), new ThreadPoolExecutor.CallerRunsPolicy());
    private final ConcurrentHashMap<String, long[]> pending = new ConcurrentHashMap<>();   // user -> {version, seq}

    public GroupProfileFanout(GroupService service, SessionRegistry registry) {
        this.groups = service; this.registry = registry;
    }

    /** Call from SyncWorker.dispatch next to the contact-interest fan-out. */
    public void onProfileChanged(String userId, long version, long seq) {
        boolean first = pending.put(userId, new long[]{version, seq}) == null;
        if (first) sched.schedule(() -> flush(userId), 3, TimeUnit.SECONDS);             // debounce bursts of edits
    }
    private void flush(String userId) {
        long[] v = pending.remove(userId);
        if (v == null) return;
        Set<Session> targets = new HashSet<>();
        for (String g : groups.groupIdsOf(userId))
            for (Session s : groups.watchersOf(g)) if (s.isReady() && s.isClientActive() && !userId.equals(s.getUid())) targets.add(s);   // set dedupes shared groups
        targets.removeAll(registry.interestedIn(userId));                                // contacts are already served by the existing path
        if (targets.size() > 5000) targets = targets.stream().sorted(Comparator.comparingLong(Session::getLastActivity).reversed()).limit(5000).collect(Collectors.toSet());
        Set<Session> out = targets;
        fanout.execute(() -> { for (Session s : out) s.invalidate(userId, v[0], v[1]); });   // non-durable; CSI-inactive sessions drop it
    }
}
