package streammessenger.security.hardening;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * Matches an address against a set of CIDR ranges (and bare IPs). Used to decide which
 * source addresses are trusted to supply a PROXY protocol header (FINDINGS #4).
 * Immutable after construction; safe to share.
 */
public final class CidrMatcher {

    private static final Logger logger = Logger.getLogger(CidrMatcher.class.getName());

    private record Range(byte[] network, int prefixBits) {}

    private final List<Range> ranges = new ArrayList<>();

    /** @param spec comma-separated CIDRs/IPs, e.g. "127.0.0.1/32,::1/128,10.0.0.0/8". */
    public CidrMatcher(String spec) {
        if (spec == null) return;
        for (String raw : spec.split(",")) {
            String token = raw.trim();
            if (token.isEmpty()) continue;
            try {
                ranges.add(parse(token));
            } catch (Exception e) {
                logger.warning("Ignoring invalid trusted-proxy entry '" + token + "': " + e.getMessage());
            }
        }
    }

    public boolean matches(InetAddress address) {
        if (address == null) return false;
        byte[] addr = address.getAddress();
        for (Range r : ranges) {
            if (r.network.length == addr.length && inRange(addr, r.network, r.prefixBits)) {
                return true;
            }
        }
        return false;
    }

    private static Range parse(String token) throws Exception {
        String ipPart;
        int prefix;
        int slash = token.indexOf('/');
        if (slash >= 0) {
            ipPart = token.substring(0, slash);
            prefix = Integer.parseInt(token.substring(slash + 1).trim());
        } else {
            ipPart = token;
            prefix = -1; // full-length match
        }
        byte[] network = InetAddress.getByName(ipPart).getAddress();
        if (prefix < 0) prefix = network.length * 8;
        if (prefix > network.length * 8) throw new IllegalArgumentException("prefix too large");
        return new Range(network, prefix);
    }

    private static boolean inRange(byte[] addr, byte[] network, int prefixBits) {
        int fullBytes = prefixBits / 8;
        for (int i = 0; i < fullBytes; i++) {
            if (addr[i] != network[i]) return false;
        }
        int remBits = prefixBits % 8;
        if (remBits == 0) return true;
        int mask = 0xFF << (8 - remBits);
        return (addr[fullBytes] & mask) == (network[fullBytes] & mask);
    }
}
