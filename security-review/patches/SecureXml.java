package streammessenger.security.hardening;

import javax.xml.stream.XMLInputFactory;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Drop-in hardening for the inbound XML path. Addresses FINDINGS #1.
 *
 * Two problems it fixes:
 *   1. The existing {@code StanzaSizeLimitingInputStream} classes are never wired in,
 *      so a single unbounded stanza can OOM the JVM.
 *   2. The {@code XMLInputFactory} only disables DTD/entities; it sets no StAX
 *      structural limits (depth, attribute size, child count).
 *
 * Usage inside ConnectionHandler (replace the two getInputStream() returns and
 * the buildSecureXMLFactory() body):
 *
 *   InputStream raw = ssl != null ? ssl.getInputStream() : socket.getInputStream();
 *   return SecureXml.boundedStream(raw);                 // in resolveInputStream()
 *
 *   XMLInputFactory f = SecureXml.hardenedFactory();     // in buildSecureXMLFactory()
 *
 * This class is self-contained; copy it into the tree (or adjust the package) to use.
 */
public final class SecureXml {

    /** Hard ceiling on bytes read from a single uninterrupted stanza stream window. */
    public static final long MAX_BYTES = 128 * 1024;

    private SecureXml() {}

    /**
     * Wraps a stream so that no more than {@link #MAX_BYTES} are read before the
     * stream throws. Note: XMPP is one long document, so for a production fix the
     * counter should reset per top-level stanza (hook it to the StAX
     * end-of-stanza event) rather than per-connection. This conservative version
     * caps total bytes, which is sufficient to stop the single-giant-stanza OOM;
     * raise MAX_BYTES or make it per-stanza once stanza boundaries are tracked.
     */
    public static InputStream boundedStream(InputStream in) {
        return new FilterInputStream(in) {
            private long count;

            @Override public int read() throws IOException {
                int b = super.read();
                if (b != -1 && ++count > MAX_BYTES) throw tooBig();
                return b;
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (count >= MAX_BYTES) throw tooBig();
                int capped = (int) Math.min(len, MAX_BYTES - count);
                int n = super.read(b, off, capped);
                if (n > 0) count += n;
                return n;
            }
        };
    }

    private static IOException tooBig() {
        return new IOException("Stanza/stream byte limit exceeded: " + MAX_BYTES);
    }

    /**
     * XMLInputFactory with XXE off AND structural DoS limits on. Falls back
     * gracefully if a given implementation does not recognize a property.
     */
    public static XMLInputFactory hardenedFactory() {
        XMLInputFactory f = XMLInputFactory.newInstance();

        // XXE / entity protections (same intent as the original)
        set(f, XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        set(f, XMLInputFactory.SUPPORT_DTD, false);
        set(f, XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);

        // Structural limits. Property names are impl-specific; set what is recognized.
        // JDK built-in (com.sun) StAX honors these jdk.xml.* limits.
        set(f, "jdk.xml.maxElementDepth", 64);
        set(f, "jdk.xml.maxChildren", 20_000);
        set(f, "http://www.oracle.com/xml/jaxp/properties/maxElementDepth", 64);
        // Woodstox equivalents (no-op on other impls):
        set(f, "com.ctc.wstx.maxElementDepth", 64);
        set(f, "com.ctc.wstx.maxAttributesPerElement", 256);
        set(f, "com.ctc.wstx.maxAttributeSize", 64 * 1024);
        set(f, "com.ctc.wstx.maxChildrenPerElement", 20_000);
        set(f, "com.ctc.wstx.maxTextLength", 100 * 1024);
        set(f, "com.ctc.wstx.maxCharacters", (long) MAX_BYTES);

        return f;
    }

    private static void set(XMLInputFactory f, String name, Object value) {
        try { f.setProperty(name, value); } catch (Exception ignored) { /* unsupported by impl */ }
    }
}
