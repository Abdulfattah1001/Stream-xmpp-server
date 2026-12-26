package streammessenger.stanza;

/** When a message was sent, on one that reaches its device later than that: {@code <delay stamp>}. */
public final class SentTime {
    private SentTime() {}

    /** A message delivered sooner than this was sent "now", and says nothing. */
    private static final long WAITED = 10_000;

    /**
     * The one-to-one message with the time it was sent; anything else as it is. In milliseconds since 1970, not
     * XEP-0203's date: that's what the app's library reads (it fails on a date).
     */
    public static String stamp(String xml, long sentAt, long now) {
        if (now - sentAt < WAITED || !xml.startsWith("<message") || !xml.contains("<encrypted ") || xml.contains("urn:xmpp:delay")) return xml;
        int end = xml.lastIndexOf("</message>");
        return end < 0 ? xml : xml.substring(0, end) + "<delay xmlns='urn:xmpp:delay' stamp='" + sentAt + "'/>" + xml.substring(end);
    }
}
