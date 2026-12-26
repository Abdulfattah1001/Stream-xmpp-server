package streammessenger.xep.sm;

/**
 * Represents a single outbound stanza that has been sent to the client
 * but not yet acknowledged via Stream Management (<a h='N'/>).
 * <p>
 * If the client disconnects before acknowledging, these stanzas
 * are retransmitted on session resumption.
 * <p>
 * seqNum: Server's outbound sequence number at the time of sending.
 *         Starts at 1 when SM is enabled, increments per stanza.
 * <p>
 * xml:    The complete XML of the stanza, stored so it can be
 *         retransmitted verbatim.
 * <p>
 * sentAt: Wall clock time when the stanza was sent.
 *         Can be used to expire old unacked stanzas if desired.
 */
//public record UnackedStanza(
//        long seqNum,
//        String xml,
//        long sentAt,
//        long dbSeq
//) {
//    /**
//     * Convenience constructor that sets sentAt to now.
//     */
//    public UnackedStanza(long seqNum, String xml) {
//        this(seqNum, xml, System.currentTimeMillis(), 0);
//    }
//}

public record UnackedStanza(long seqNum, String xml, long sentAt, long dbSeq, String groupId, long gseq) {
    public boolean durable() { return dbSeq > 0 || groupId != null; }

    /** What to send after a resume: a one-to-one message says when it was first sent, everything else is as it was. */
    public String resend(long now) {
        return dbSeq > 0 && groupId == null ? streammessenger.stanza.SentTime.stamp(xml, sentAt, now) : xml;
    }
}
