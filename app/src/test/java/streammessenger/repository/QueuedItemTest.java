package streammessenger.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import streammessenger.repository.MessageQueueRepository.QueuedItem;

class QueuedItemTest {
    private static final String MSG = "<message id='m1' from='u_a' to='u_b' type='chat'><encrypted xmlns='urn:xmpp:e2ee:0' msg_type='text' >QUJD</encrypted><request xmlns='urn:xmpp:receipts'/></message>";

    @Test
    void aMessageThatWaitedSaysWhenItWasSent() {
        assertEquals(MSG.replace("</message>", "<delay xmlns='urn:xmpp:delay' stamp='1000000'/></message>"),
                new QueuedItem(1, "m1", "chat", MSG, 3_600_000).stanza(4_600_000));
    }

    @Test
    void othersAreLeftAlone() {
        String receipt = "<message id='r1' from='u_a' to='u_b'><received xmlns='urn:xmpp:receipts' id='m1'/></message>";
        String deleted = "<message from='u_a' to='u_b' type='chat' id='d1'><delete xmlns='urn:xmpp:delete:0' id='m1'/></message>";
        assertEquals(MSG, new QueuedItem(1, "m1", "chat", MSG, 900).stanza(4_600_000));
        assertEquals(receipt, new QueuedItem(2, "r1", "receipt", receipt, 3_600_000).stanza(4_600_000));
        assertEquals(deleted, new QueuedItem(3, "d1", "chat", deleted, 3_600_000).stanza(4_600_000));
    }

    /** Written to a connection that was already dead, then sent again when the phone resumes its session. */
    @Test
    void aMessageSentAgainAfterAResumeSaysWhenItWasSent() {
        String stamped = MSG.replace("</message>", "<delay xmlns='urn:xmpp:delay' stamp='1000000'/></message>");
        assertEquals(stamped, new streammessenger.xep.sm.UnackedStanza(5, MSG, 1_000_000, 42, null, 0).resend(1_120_000));
        // One that had its time already keeps that one
        assertEquals(stamped, new streammessenger.xep.sm.UnackedStanza(5, stamped, 1_060_000, 42, null, 0).resend(1_120_000));
        assertEquals(MSG, new streammessenger.xep.sm.UnackedStanza(5, MSG, 1_000_000, 42, null, 0).resend(1_002_000));
        assertEquals(MSG, new streammessenger.xep.sm.UnackedStanza(5, MSG, 1_000_000, 0, "g1", 7).resend(1_120_000));
    }
}
