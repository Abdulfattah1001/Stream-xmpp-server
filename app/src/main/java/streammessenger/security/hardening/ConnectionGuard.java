package streammessenger.security.hardening;

import java.net.InetAddress;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-IP and global concurrent-connection caps (security review FINDINGS #2).
 * <p>
 * Bounds the amplification of connection-exhaustion / slowloris attacks: a single
 * source IP can hold at most {@code perIpMax} concurrent connections, and the server
 * as a whole at most {@code globalMax}. One instance is shared by the accept loop.
 * <p>
 * NOTE: this keys on the socket's peer address. Behind a TLS-terminating reverse proxy
 * every peer is the loopback address, so the per-IP cap only becomes meaningful once the
 * real client IP is restored (FINDINGS #4 — PROXY protocol). The global cap is effective
 * regardless.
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

    /** Reserve a slot; returns false (reserving nothing) if a cap would be exceeded. */
    public boolean tryAcquire(InetAddress address) {
        if (globalCount.incrementAndGet() > globalMax) {
            globalCount.decrementAndGet();
            return false;
        }
        String ip = key(address);
        AtomicInteger c = perIp.computeIfAbsent(ip, k -> new AtomicInteger());
        if (c.incrementAndGet() > perIpMax) {
            c.decrementAndGet();
            globalCount.decrementAndGet();
            return false;
        }
        return true;
    }

    /** Release a previously acquired slot. Safe to call once per successful acquire. */
    public void release(InetAddress address) {
        globalCount.decrementAndGet();
        AtomicInteger c = perIp.get(key(address));
        if (c != null && c.decrementAndGet() <= 0) {
            perIp.remove(key(address), c); // prune empty buckets to bound the map
        }
    }

    public int active() { return globalCount.get(); }

    public int activeFor(InetAddress address) {
        AtomicInteger c = perIp.get(key(address));
        return c == null ? 0 : c.get();
    }

    private static String key(InetAddress a) {
        return a == null ? "unknown" : a.getHostAddress();
    }
}
