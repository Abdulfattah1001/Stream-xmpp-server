package streammessenger.stanza;

import java.sql.Timestamp;

import javax.xml.namespace.QName;
import javax.xml.stream.XMLEventReader;
import javax.xml.stream.events.StartElement;

import streammessenger.db.DatabaseManager;
import streammessenger.service.PresenceService;
import streammessenger.session.Session;
import streammessenger.session.SessionRegistry;

public class LastActivityHandler implements StanzaHandler {
    private final SessionRegistry registry;
    private final DatabaseManager db;
    private final PresenceService presence;

    public LastActivityHandler(SessionRegistry s, DatabaseManager db, PresenceService presence) {
        this.registry = s; this.db = db; this.presence = presence;
    }
    @Override
    public void handle(StartElement element, XMLEventReader reader, Session session) {
        // Defensive guards (FINDINGS #3): callable paths must not assume authentication
        // or well-formed attributes. Missing identity/attributes => ignore, never NPE.
        if (!session.isAuthenticated() || session.getUid() == null) {
            return;
        }
        var toAttr = element.getAttributeByName(new QName("to"));
        var idAttr = element.getAttributeByName(new QName("id"));
        if (toAttr == null || idAttr == null) {
            return;
        }
        String toJid = toAttr.getValue();
        String iqId = idAttr.getValue();


        String targetUid =  toJid.contains("@") ? toJid.substring(0, toJid.indexOf('@')) : toJid;

        // Privacy GATE: Is the requester allowed to see the target's last seen?
        if(!presence.canSeeLastSeen(targetUid, session.getUid())) {
            session.writeXML(buildError(iqId, toJid, "forbidden"));
            return;
        }


        // Memory check: Are they currently online?
        if(!registry.readySessions(targetUid).isEmpty()) {
            // They are online right now. XEP-0012 dictates returning 0 seconds
            session.writeXML(String.format(
                    "<iq type='result' id='%s' from='%s'><query xmlns='jabber:iq:last' seconds='0'/></iq>",
                    iqId, toJid
            ));
            return;
        }

        // Database Check: Fetch the timestamp
        Timestamp ts = db.getLastSeen(targetUid);
        if(ts == null) {
            session.writeXML(buildError(iqId, toJid, "item-not-found"));
            return;
        }

        // Calculate the elapsed seconds
        long secondsAgo = (System.currentTimeMillis() - ts.getTime()) / 1000;
        session.writeXML(String.format(
                "<iq type='result' id='%s' from='%s'><query xmlns='jabber:iq:last' seconds='%d'/></iq>",
                iqId, toJid, secondsAgo
        ));
    }

    private String buildError(String iqId, String toJid, String condition) {
        return String.format(
                "<iq type='error' id='%s' from='%s'><error type='cancel'><%s xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>",
                iqId, toJid, condition
        );
    }
}
