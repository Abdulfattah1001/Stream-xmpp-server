package streammessenger.connection;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

/**
 * Parses a HAProxy PROXY protocol header (v1 text and v2 binary) from the front of a
 * connection, so the real client IP is recovered when TLS is terminated by a reverse
 * proxy (security review FINDINGS #4).
 * <p>
 * This MUST be called before any application bytes are read, and only for connections
 * arriving from a trusted proxy source — otherwise a direct client could forge its own
 * source IP. The caller enforces the trust decision.
 * <p>
 * Bytes are read exactly (no over-read), so after {@link #read} returns the same
 * underlying {@link InputStream} is positioned at the first application byte and can be
 * handed straight to the XML parser.
 * <p>
 * Reference: https://www.haproxy.org/download/2.8/doc/proxy-protocol.txt
 */
public final class ProxyProtocolHeader {

    /** 12-byte v2 signature. */
    private static final byte[] V2_SIG = {
            0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A
    };

    private static final int V1_MAX = 108; // spec max line length incl CRLF

    /** Resolved client address, or null for LOCAL / UNKNOWN (no proxied client). */
    private final String clientIp;

    private ProxyProtocolHeader(String clientIp) { this.clientIp = clientIp; }

    public String clientIp() { return clientIp; }

    /**
     * Reads and consumes a PROXY header. Returns the parsed client IP (null for
     * LOCAL/UNKNOWN). Throws IOException if no valid header is present — callers that
     * require the header (proxy mode enabled) should treat that as fail-closed.
     */
    public static ProxyProtocolHeader read(InputStream in) throws IOException {
        int first = in.read();
        if (first == -1) throw new EOFException("connection closed before PROXY header");

        if (first == 'P') {
            return readV1(in);
        }
        if ((first & 0xFF) == (V2_SIG[0] & 0xFF)) {
            return readV2(in);
        }
        throw new IOException("not a PROXY protocol header (first byte=0x"
                + Integer.toHexString(first & 0xFF) + ")");
    }

    // ---- v1 text: "PROXY TCP4 src dst sport dport\r\n" -----------------------------

    private static ProxyProtocolHeader readV1(InputStream in) throws IOException {
        // 'P' already consumed; read the rest of the line up to LF.
        StringBuilder sb = new StringBuilder(64).append('P');
        int c;
        while ((c = in.read()) != -1) {
            sb.append((char) c);
            if (c == '\n') break;
            if (sb.length() > V1_MAX) throw new IOException("PROXY v1 header too long");
        }
        String line = sb.toString();
        if (!line.endsWith("\r\n")) throw new IOException("PROXY v1 header missing CRLF");

        String[] parts = line.substring(0, line.length() - 2).split(" ");
        if (parts.length < 2 || !"PROXY".equals(parts[0])) {
            throw new IOException("malformed PROXY v1 header");
        }
        String proto = parts[1];
        if ("UNKNOWN".equals(proto)) {
            return new ProxyProtocolHeader(null);
        }
        if (("TCP4".equals(proto) || "TCP6".equals(proto)) && parts.length >= 6) {
            return new ProxyProtocolHeader(validateIp(parts[2]));
        }
        throw new IOException("unsupported PROXY v1 proto: " + proto);
    }

    // ---- v2 binary -----------------------------------------------------------------

    private static ProxyProtocolHeader readV2(InputStream in) throws IOException {
        // Verify the remaining 11 signature bytes (first already matched).
        for (int i = 1; i < V2_SIG.length; i++) {
            int b = in.read();
            if (b == -1) throw new EOFException("truncated PROXY v2 signature");
            if ((byte) b != V2_SIG[i]) throw new IOException("bad PROXY v2 signature");
        }
        int verCmd = readByte(in);
        int famProto = readByte(in);
        int len = (readByte(in) << 8) | readByte(in);

        byte[] addr = readN(in, len); // consume the full address block regardless

        int version = (verCmd & 0xF0) >> 4;
        int command = verCmd & 0x0F;
        if (version != 2) throw new IOException("unsupported PROXY version: " + version);

        // command 0 = LOCAL (health check): no real client.
        if (command == 0x0) return new ProxyProtocolHeader(null);
        if (command != 0x1) throw new IOException("unsupported PROXY v2 command: " + command);

        int family = (famProto & 0xF0) >> 4;
        // 1 = AF_INET (4-byte addrs), 2 = AF_INET6 (16-byte addrs).
        if (family == 0x1 && addr.length >= 12) {
            return new ProxyProtocolHeader(ipv4(addr, 0));
        }
        if (family == 0x2 && addr.length >= 36) {
            return new ProxyProtocolHeader(ipv6(addr, 0));
        }
        // AF_UNIX / AF_UNSPEC: no usable client IP.
        return new ProxyProtocolHeader(null);
    }

    // ---- helpers -------------------------------------------------------------------

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b == -1) throw new EOFException("truncated PROXY v2 header");
        return b & 0xFF;
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        if (n < 0 || n > 4096) throw new IOException("invalid PROXY v2 length: " + n);
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r == -1) throw new EOFException("truncated PROXY v2 address block");
            off += r;
        }
        return buf;
    }

    private static String ipv4(byte[] b, int off) {
        return (b[off] & 0xFF) + "." + (b[off + 1] & 0xFF) + "."
                + (b[off + 2] & 0xFF) + "." + (b[off + 3] & 0xFF);
    }

    private static String ipv6(byte[] b, int off) {
        try {
            byte[] a = new byte[16];
            System.arraycopy(b, off, a, 0, 16);
            return InetAddress.getByAddress(a).getHostAddress();
        } catch (Exception e) {
            return null;
        }
    }

    private static String validateIp(String ip) throws IOException {
        // Guard against junk/injection in a text header; accept only literal IPs.
        for (int i = 0; i < ip.length(); i++) {
            char ch = ip.charAt(i);
            boolean ok = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f')
                    || (ch >= 'A' && ch <= 'F') || ch == '.' || ch == ':';
            if (!ok) throw new IOException("illegal char in PROXY v1 address");
        }
        if (ip.length() > 45) throw new IOException("PROXY v1 address too long");
        return new String(ip.getBytes(StandardCharsets.US_ASCII), StandardCharsets.US_ASCII);
    }
}
