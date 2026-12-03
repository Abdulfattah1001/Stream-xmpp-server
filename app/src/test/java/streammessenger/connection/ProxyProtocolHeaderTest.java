package streammessenger.connection;

import org.junit.jupiter.api.Test;
import streammessenger.security.hardening.CidrMatcher;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.*;

/** Covers PROXY protocol v1/v2 parsing and trusted-proxy CIDR matching (FINDINGS #4). */
class ProxyProtocolHeaderTest {

    @Test
    void v1_tcp4_parsesClientIpAndLeavesStreamAtAppData() throws Exception {
        String wire = "PROXY TCP4 203.0.113.9 10.0.0.1 56324 5222\r\n<stream>";
        InputStream in = new ByteArrayInputStream(wire.getBytes("US-ASCII"));
        ProxyProtocolHeader h = ProxyProtocolHeader.read(in);
        assertEquals("203.0.113.9", h.clientIp());
        assertEquals("<stream>", new String(in.readAllBytes(), "US-ASCII"));
    }

    @Test
    void v1_unknown_yieldsNullClient() throws Exception {
        ProxyProtocolHeader h = ProxyProtocolHeader.read(
                new ByteArrayInputStream("PROXY UNKNOWN\r\nX".getBytes("US-ASCII")));
        assertNull(h.clientIp());
    }

    @Test
    void v2_afInet_parsesClientIpAndLeavesStreamAtAppData() throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        bo.write(new byte[]{0x0D,0x0A,0x0D,0x0A,0x00,0x0D,0x0A,0x51,0x55,0x49,0x54,0x0A});
        bo.write(0x21); bo.write(0x11); bo.write(0x00); bo.write(12);
        bo.write(new byte[]{(byte)198,51,100,7});
        bo.write(new byte[]{10,0,0,1});
        bo.write(new byte[]{(byte)0xDC,0x04});
        bo.write(new byte[]{0x14,0x66});
        bo.write("APP".getBytes("US-ASCII"));
        InputStream in = new ByteArrayInputStream(bo.toByteArray());
        ProxyProtocolHeader h = ProxyProtocolHeader.read(in);
        assertEquals("198.51.100.7", h.clientIp());
        assertEquals("APP", new String(in.readAllBytes(), "US-ASCII"));
    }

    @Test
    void v2_local_healthCheckYieldsNull() throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        bo.write(new byte[]{0x0D,0x0A,0x0D,0x0A,0x00,0x0D,0x0A,0x51,0x55,0x49,0x54,0x0A});
        bo.write(0x20); bo.write(0x00); bo.write(0x00); bo.write(0x00);
        ProxyProtocolHeader h = ProxyProtocolHeader.read(new ByteArrayInputStream(bo.toByteArray()));
        assertNull(h.clientIp());
    }

    @Test
    void nonProxyBytes_throw() {
        assertThrows(IOException.class, () ->
                ProxyProtocolHeader.read(new ByteArrayInputStream("<stream/>".getBytes())));
    }

    @Test
    void cidrMatcher_matchesTrustedRangesOnly() throws Exception {
        CidrMatcher m = new CidrMatcher("127.0.0.1/32,::1/128,10.0.0.0/8");
        assertTrue(m.matches(InetAddress.getByName("127.0.0.1")));
        assertTrue(m.matches(InetAddress.getByName("10.5.4.3")));
        assertTrue(m.matches(InetAddress.getByName("::1")));
        assertFalse(m.matches(InetAddress.getByName("203.0.113.9")));
    }
}
