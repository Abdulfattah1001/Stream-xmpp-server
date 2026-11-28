package streammessenger.security.hardening;

import java.net.InetAddress;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-IP and global concurrent-connection caps. Addresses FINDINGS #2 (and gives
 * teeth to #4 once the real client IP is restored behind the proxy).
 *
 * Usage in Server.acceptLoop, right after accept():
 *
 *   InetAddress ip = connection.getInetAddress();          // or the proxy-real IP
 *   if (!guard.tryAcquire(ip)) {
 *       metrics.connectionRejected();
 *       sendResourceConstraint(connection);
 *       connection.close();
 *       continue;
 *   }
 *   // ...and in ConnectionHandler.cleanup(): guard.release(ip);
 *
 * Thread-safe. One instance for the whole server.
 */
public final class ConnectionGuard {

    private final int perIpMax;
    private final int globalMax;
    private final AtomicInteger globalCount = new AtomicInteger();
    private final ConcurrentHashMap<String, AtomicInteger> perIp = new ConcurrentHashMap<>();

    public ConnectionGuard(int perIpMax, int globalMax) {
        this.perIpMax = perIpMax;
        this.globalMax = globalMax;
    }

    public boolean tryAcquire(InetAddress address) {
        String ip = address == null ? "unknown" : address.getHostAddress();

        if (globalCount.incrementAndGet() > globalMax) {
            globalCount.decrementAndGet();
            return false;
        }

        AtomicInteger c = perIp.computeIfAbsent(ip, k -> new AtomicInteger());
        if (c.incrementAndGet() > perIpMax) {
            c.decrementAndGet();
            globalCount.decrementAndGet();
            return false;
        }
        return true;
    }

    public void release(InetAddress address) {
        String ip = address == null ? "unknown" : address.getHostAddress();
        globalCount.decrementAndGet();
        AtomicInteger c = perIp.get(ip);
        if (c != null && c.decrementAndGet() <= 0) {
            // best-effort cleanup; safe to leave the entry, but prune to bound the map
            perIp.remove(ip, c);
        }
    }

    public int active()        { return globalCount.get(); }
    public int activeFor(String ip) { AtomicInteger c = perIp.get(ip); return c == null ? 0 : c.get(); }
}
