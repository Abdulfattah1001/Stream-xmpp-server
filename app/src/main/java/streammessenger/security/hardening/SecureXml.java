package streammessenger.security.hardening;

import javax.xml.stream.XMLInputFactory;
import java.util.logging.Logger;

/**
 * Hardening for the inbound XML path (security review FINDINGS #1).
 * <p>
 * The original {@code buildSecureXMLFactory()} disabled DTD/external entities (good,
 * XXE is closed) but set no <b>structural</b> limits. The active StAX implementation on
 * the classpath is Woodstox (pulled transitively via jackson-dataformat-xml), so the
 * {@code com.ctc.wstx.*} limits below actually take effect and bound a <i>single</i>
 * stanza — element depth, attribute size/count, child count and text length — without
 * capping the long-lived XMPP document as a whole.
 * <p>
 * Deliberately <b>not</b> set: {@code com.ctc.wstx.maxCharacters} / any cumulative
 * byte cap. XMPP is one continuous document per connection, so a whole-document cap
 * would terminate healthy long-running sessions. Per-stanza limits are the correct tool.
 */
public final class SecureXml {

    private static final Logger logger = Logger.getLogger(SecureXml.class.getName());

    // Per-stanza structural ceilings. Generous enough for encrypted bodies/keys,
    // tight enough to stop single-stanza memory-exhaustion.
    private static final int  MAX_ELEMENT_DEPTH        = 50;
    private static final int  MAX_ATTRS_PER_ELEMENT    = 256;
    private static final int  MAX_ATTR_SIZE            = 256 * 1024;   // 256 KB
    private static final int  MAX_CHILDREN_PER_ELEMENT = 10_000;
    private static final int  MAX_TEXT_LENGTH          = 1_000_000;    // 1 MB single text node

    private SecureXml() {}

    /** XMLInputFactory with XXE disabled and per-stanza structural DoS limits applied. */
    public static XMLInputFactory hardenedFactory() {
        XMLInputFactory f = XMLInputFactory.newInstance();

        // XXE / entity protections (unchanged intent from the original factory)
        set(f, XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        set(f, XMLInputFactory.SUPPORT_DTD, false);
        set(f, XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);

        // JDK built-in StAX fallback (no-op on Woodstox)
        set(f, "jdk.xml.maxElementDepth", MAX_ELEMENT_DEPTH);

        // Woodstox per-element structural limits (active impl on this classpath)
        set(f, "com.ctc.wstx.maxElementDepth", MAX_ELEMENT_DEPTH);
        set(f, "com.ctc.wstx.maxAttributesPerElement", MAX_ATTRS_PER_ELEMENT);
        set(f, "com.ctc.wstx.maxAttributeSize", MAX_ATTR_SIZE);
        set(f, "com.ctc.wstx.maxChildrenPerElement", MAX_CHILDREN_PER_ELEMENT);
        set(f, "com.ctc.wstx.maxTextLength", MAX_TEXT_LENGTH);

        return f;
    }

    private static void set(XMLInputFactory f, String name, Object value) {
        try {
            f.setProperty(name, value);
        } catch (Exception ignored) {
            // Property unsupported by the active implementation; the others still apply.
            logger.finest("StAX property not supported: " + name);
        }
    }
}
