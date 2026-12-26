package streammessenger.sync;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.logging.Logger;

import streammessenger.push.PushNotificationService;

public class OfflineNotifier implements BiConsumer<String, String> {
    private static final Logger log = Logger.getLogger(OfflineNotifier.class.getName());
    
    // Only these message kinds trigger a high-priority device wake
    // 1:1 chat pushes are sent by EncryptedMessageHandler (they carry the ciphertext); calls by the
    // call handler. Here: group messages, which only need a wake-up.
    private static final Set<String> PUSHABLE = Set.of("group", "reaction");   // one to one messages have a push of their own
    
    private final ConcurrentHashMap<String, PushState> pushState = new ConcurrentHashMap<>();
    private final PushNotificationService push; // Your FCM API client

    private static class PushState {
        volatile long lastConnectAt = 0;
        volatile long lastPushAt = 0;
    }

    public OfflineNotifier(PushNotificationService push) {
        this.push = push;
    }

    /** Call this from the Session activation hook so the server knows the device is awake */
    public void onUserConnected(String userId) {
        pushState.computeIfAbsent(userId, k -> new PushState()).lastConnectAt = System.currentTimeMillis();
    }

    @Override
    public void accept(String userId, String kind) {
        if (!PUSHABLE.contains(kind)) return;
        
        long now = System.currentTimeMillis();
        PushState st = pushState.computeIfAbsent(userId, k -> new PushState());
        
        // Coalesce: one wake per window until device connects
        if (st.lastConnectAt > st.lastPushAt && now - st.lastPushAt < 20_000) return;    
        // Already woke it; give it time to boot up and connect
        if (st.lastPushAt > st.lastConnectAt && now - st.lastPushAt < 60_000) return;    
        
        st.lastPushAt = now;
        if (push != null) push.sendWake(userId, kind); // data-only, high priority, NO content
    }
}