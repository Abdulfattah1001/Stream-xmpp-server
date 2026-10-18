package streammessenger.features;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class PresenceWatchManager {

    // Map of TargetUserId -> Set of WatcherUserIds (who is looking at Target)
    private final ConcurrentHashMap<String, Set<String>> watchers = new ConcurrentHashMap<>();

    // Map of WatcherUserId -> Set of TargetUserIds (who is Watcher looking at)
    // Used for O(1) cleanup when a watcher disconnects abruptly
    private final ConcurrentHashMap<String, Set<String>> watching = new ConcurrentHashMap<>();

    public void addWatcher(String targetUid, String watcherUid) {
        watchers.computeIfAbsent(targetUid, k -> ConcurrentHashMap.newKeySet()).add(watcherUid);
        watching.computeIfAbsent(watcherUid, k -> ConcurrentHashMap.newKeySet()).add(targetUid);
    }

    public void removeWatcher(String targetUid, String watcherUid) {
        Set<String> wSet = watchers.get(targetUid);
        if (wSet != null) wSet.remove(watcherUid);

        Set<String> tSet = watching.get(watcherUid);
        if (tSet != null) tSet.remove(targetUid);
    }

    public Set<String> getWatchersFor(String targetUid) {
        return watchers.getOrDefault(targetUid, Set.of());
    }

    /**
     * Prevents memory leaks. Call this when a user's TCP socket disconnects.
     */
    public void removeWatcherGlobally(String watcherUid) {
        Set<String> targets = watching.remove(watcherUid);
        if (targets != null) {
            for (String targetUid : targets) {
                Set<String> wSet = watchers.get(targetUid);
                if (wSet != null) {
                    wSet.remove(watcherUid);
                }
            }
        }
    }

    /**
     * In the PresenceHandler
     *
     * @Override
     *     public void handle(StartElement element, XMLEventReader reader, Session session) {
     *         if (!session.isAuthenticated()) return;
     *
     *         String to = getAttr(element, "to");
     *         String type = getAttr(element, "type");
     *         String watcherUid = session.getUid();
     *
     *         // 1. If no 'to' attribute, it's a broad presence. Ignore it for this architecture.
     *         if (to == null || to.isBlank()) {
     *             consumeElement(reader);
     *             return;
     *         }
     *
     *         String targetUid = bareJid(to);
     *
     *         // 2. Handle 'unavailable' (Chat screen closed)
     *         if ("unavailable".equals(type)) {
     *             watchManager.removeWatcher(targetUid, watcherUid);
     *             consumeElement(reader);
     *             return;
     *         }
     *
     *         // 3. Handle 'available' / directed presence (Chat screen opened)
     *         watchManager.addWatcher(targetUid, watcherUid);
     *
     *         // 4. Immediately push the target's current state back to the watcher
     *         boolean isOnline = registry.getByUserId(targetUid)
     *                 .filter(Session::isAuthenticated)
     *                 .isPresent();
     *
     *         long lastSeen = isOnline ? 0L : db.getUserLastSeen(targetUid);
     *
     *         String responseStanza = String.format("""
     *                 <presence from='%s' to='%s' type='%s' last_seen='%d'/>
     *                 """,
     *                 targetUid, watcherUid, isOnline ? "available" : "unavailable", lastSeen);
     *
     *         session.writeXML(responseStanza);
     *
     *
     *         // MOBILE APP SIDE
     *
     *         override fun onStart() {
     *     super.onStart()
     *     // Subscribe to presence
     *     xmppClient.sendStanza("<presence to='$participantUid'/>")
     * }
     *
     * override fun onStop() {
     *     super.onStop()
     *     // Unsubscribe from presence to stop receiving real-time updates and save battery
     *     xmppClient.sendStanza("<presence to='$participantUid' type='unavailable'/>")
     * }
     */
}