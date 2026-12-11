package streammessenger.stanza;

import javax.xml.namespace.QName;
import javax.xml.stream.XMLEventReader;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.events.Attribute;
import javax.xml.stream.events.StartElement;
import javax.xml.stream.events.XMLEvent;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import streammessenger.db.DatabaseManager;
import streammessenger.session.Session;
import streammessenger.session.SessionRegistry;

/**
 * End-to-end encrypted status ("stories"), namespace {@code urn:xmpp:status:0}.
 *
 * <p>The server never sees status content. The poster's phone encrypts each status ONCE with
 * its Signal sender key ("status:&lt;uid&gt;") and sends the ciphertext plus the audience its
 * privacy settings allow. The sender key itself reaches each viewer as an ordinary 1:1 Signal
 * message (msg_type {@code status_key}), so this server cannot read it either.
 *
 * <p>The server's job is delivery and filtering: the audience is narrowed to the poster's own
 * contacts, each viewer only gets statuses they are in the audience of, statuses expire after
 * 24 hours, and only the poster can see who viewed.
 *
 * <pre>
 * Publish (client chooses status_id, a UUID that is also bound inside the ciphertext):
 *   &lt;iq type='set' id='1'&gt;&lt;status xmlns='urn:xmpp:status:0' action='publish' status_id='UUID'&gt;
 *     &lt;payload&gt;BASE64&lt;/payload&gt;
 *     &lt;audience&gt;&lt;to&gt;u_abc&lt;/to&gt;&lt;to&gt;u_def&lt;/to&gt;&lt;/audience&gt;
 *   &lt;/status&gt;&lt;/iq&gt;
 *   → &lt;status action='published' status_id='UUID' expires_at='ms'&gt;&lt;audience&gt;&lt;to&gt;u_abc&lt;/to&gt;&lt;/audience&gt;&lt;/status&gt;
 *     (the accepted audience: the phone sends the key only to them)
 *
 * Fetch:   &lt;status action='fetch'/&gt;
 *   → &lt;status action='fetch'&gt;&lt;item status_id='' from='jid' created_at='ms' expires_at='ms' viewed='false'&gt;
 *        &lt;payload&gt;BASE64&lt;/payload&gt;&lt;/item&gt;...&lt;/status&gt;
 * Delete:  &lt;status action='delete' status_id='UUID'/&gt;   (owner only; audience is told)
 * Viewed:  &lt;status action='viewed' status_id='UUID'/&gt;   (viewer in the audience only)
 * Views:   &lt;status action='views' status_id='UUID'/&gt;    (owner only)
 *   → &lt;status action='views'&gt;&lt;viewer uid='u_abc' at='ms'/&gt;...&lt;/status&gt;
 *
 * Push to online audience members:
 *   &lt;message type='headline'&gt;&lt;status-notification xmlns='urn:xmpp:status:0' event='published|deleted'&gt;
 *     &lt;from&gt;jid&lt;/from&gt;&lt;status_id&gt;UUID&lt;/status_id&gt;&lt;/status-notification&gt;&lt;/message&gt;
 * </pre>
 */
public final class StatusHandler implements StanzaHandler {

    private static final Logger logger = Logger.getLogger(StatusHandler.class.getName());

    private static final String STATUS_NS = "urn:xmpp:status:0";
    private static final long TTL_MS = 24L * 60 * 60 * 1000;
    /** Base64 of the SenderKeyMessage. The plaintext is small JSON (text, or a media URL + key). */
    private static final int MAX_PAYLOAD_CHARS = 128 * 1024;
    private static final int MAX_AUDIENCE = 5000;
    private static final long PURGE_EVERY_MS = 60L * 60 * 1000;

    private final DatabaseManager db;
    private final SessionRegistry registry;
    private volatile long lastPurge = 0;

    public StatusHandler(DatabaseManager db, SessionRegistry registry) {
        this.db = db;
        this.registry = registry;
    }

    @Override
    public void handle(StartElement element, XMLEventReader reader, Session session) {
        String iqId = getAttr(element, "id");
        if (!session.isAuthenticated()) {
            consumeElement(reader);
            sendError(session, iqId, "not-authorized");
            return;
        }
        session.touchActivity();

        Request req = parse(reader);
        if (req == null || req.action == null) {
            sendError(session, iqId, "bad-request");
            return;
        }
        String me = extractUserId(session.getContactId());
        switch (req.action) {
            case "publish" -> publish(req, iqId, session, me);
            case "fetch"   -> fetch(iqId, session, me);
            case "delete"  -> delete(req, iqId, session, me);
            case "viewed"  -> viewed(req, iqId, session, me);
            case "views"   -> views(req, iqId, session, me);
            default        -> sendError(session, iqId, "feature-not-implemented");
        }
    }

    // =========================================================================

    private void publish(Request req, String iqId, Session session, String me) {
        if (!isUuid(req.statusId) || req.payload == null || req.payload.isEmpty()) {
            sendError(session, iqId, "bad-request");
            return;
        }
        if (req.payload.length() > MAX_PAYLOAD_CHARS || req.audience.size() > MAX_AUDIENCE) {
            sendError(session, iqId, "policy-violation");
            return;
        }
        try {
            Base64.getDecoder().decode(req.payload); // opaque, but must at least be base64
        } catch (IllegalArgumentException e) {
            sendError(session, iqId, "bad-request");
            return;
        }

        List<String> accepted = db.insertEncryptedStatus(req.statusId, me, req.payload, req.audience, TTL_MS);
        if (accepted == null) {
            sendError(session, iqId, "conflict"); // duplicate status_id or DB failure
            return;
        }

        StringBuilder xml = new StringBuilder();
        xml.append("<iq type='result' id='").append(escapeXml(iqId)).append("'>")
           .append("<status xmlns='").append(STATUS_NS).append("' action='published' status_id='")
           .append(escapeXml(req.statusId)).append("' expires_at='").append(System.currentTimeMillis() + TTL_MS)
           .append("'><audience>");
        for (String u : accepted) xml.append("<to>").append(escapeXml(u)).append("</to>");
        xml.append("</audience></status></iq>");
        session.writeXML(xml.toString());

        notifyAudience(session.getContactId(), req.statusId, "published", db.statusAudienceJids(req.statusId));
        logger.info("Encrypted status published owner=" + me + " audience=" + accepted.size()
                + " requested=" + req.audience.size());
    }

    private void fetch(String iqId, Session session, String me) {
        maybePurge();
        List<DatabaseManager.EncryptedStatus> items = db.fetchStatusesFor(me);
        StringBuilder xml = new StringBuilder();
        xml.append("<iq type='result' id='").append(escapeXml(iqId)).append("'>")
           .append("<status xmlns='").append(STATUS_NS).append("' action='fetch'>");
        for (DatabaseManager.EncryptedStatus s : items) {
            xml.append("<item status_id='").append(escapeXml(s.statusId()))
               .append("' from='").append(escapeXml(s.ownerJid()))
               .append("' created_at='").append(s.createdAtMs())
               .append("' expires_at='").append(s.expiresAtMs())
               .append("' viewed='").append(s.viewed()).append("'>")
               .append("<payload>").append(escapeXml(s.ciphertext())).append("</payload></item>");
        }
        xml.append("</status></iq>");
        session.writeXML(xml.toString());
    }

    private void delete(Request req, String iqId, Session session, String me) {
        if (!isUuid(req.statusId)) { sendError(session, iqId, "bad-request"); return; }
        List<String> audience = db.statusAudienceJids(req.statusId);
        if (!db.deleteOwnStatus(req.statusId, me)) { sendError(session, iqId, "item-not-found"); return; }
        session.writeXML("<iq type='result' id='" + escapeXml(iqId) + "'/>");
        notifyAudience(session.getContactId(), req.statusId, "deleted", audience);
    }

    private void viewed(Request req, String iqId, Session session, String me) {
        if (!isUuid(req.statusId)) { sendError(session, iqId, "bad-request"); return; }
        db.markStatusViewed(req.statusId, me);
        session.writeXML("<iq type='result' id='" + escapeXml(iqId) + "'/>");
    }

    private void views(Request req, String iqId, Session session, String me) {
        if (!isUuid(req.statusId)) { sendError(session, iqId, "bad-request"); return; }
        Map<String, Long> viewers = db.statusViewers(req.statusId, me);
        StringBuilder xml = new StringBuilder();
        xml.append("<iq type='result' id='").append(escapeXml(iqId)).append("'>")
           .append("<status xmlns='").append(STATUS_NS).append("' action='views' status_id='")
           .append(escapeXml(req.statusId)).append("'>");
        viewers.forEach((uid, at) -> xml.append("<viewer uid='").append(escapeXml(uid)).append("' at='").append(at).append("'/>"));
        xml.append("</status></iq>");
        session.writeXML(xml.toString());
    }

    /** Light "go fetch" signal to online audience members; offline ones fetch when they connect. */
    private void notifyAudience(String ownerJid, String statusId, String event, List<String> jids) {
        String note = "<message type='headline'><status-notification xmlns='" + STATUS_NS + "' event='" + event + "'>"
                + "<from>" + escapeXml(ownerJid) + "</from><status_id>" + escapeXml(statusId) + "</status_id>"
                + "</status-notification></message>";
        for (String jid : jids) {
            for (Session s : registry.getSessionsByContactId(jid)) s.writeXML(note);      // all of their devices
        }
    }

    private void maybePurge() {
        long now = System.currentTimeMillis();
        if (now - lastPurge < PURGE_EVERY_MS) return;
        lastPurge = now;
        int n = db.purgeExpiredStatuses();
        if (n > 0) logger.info("Purged " + n + " expired statuses");
    }

    // =========================================================================
    // Parsing. The reader is positioned just inside <iq>; read until its end tag.
    // (The old parser lost track of depth when a child's text was read, and could
    // run past the end of the stanza.)
    // =========================================================================

    private static final class Request {
        String action;
        String statusId;
        String payload;
        final List<String> audience = new ArrayList<>();
    }

    private Request parse(XMLEventReader reader) {
        Request req = new Request();
        StringBuilder text = null;
        String current = null;
        boolean inAudience = false;
        try {
            int depth = 1; // inside <iq>
            while (reader.hasNext() && depth > 0) {
                XMLEvent event = reader.nextEvent();
                if (event.isStartElement()) {
                    depth++;
                    StartElement se = event.asStartElement();
                    String name = se.getName().getLocalPart();
                    if ("status".equals(name) && STATUS_NS.equals(se.getName().getNamespaceURI())) {
                        req.action = getAttr(se, "action");
                        req.statusId = getAttr(se, "status_id");
                    } else if ("audience".equals(name)) {
                        inAudience = true;
                    } else if ("payload".equals(name) || "status_id".equals(name) || (inAudience && "to".equals(name))) {
                        current = name;
                        text = new StringBuilder();
                    }
                } else if (event.isCharacters() && text != null) {
                    if (text.length() <= MAX_PAYLOAD_CHARS) text.append(event.asCharacters().getData());
                } else if (event.isEndElement()) {
                    depth--;
                    String name = event.asEndElement().getName().getLocalPart();
                    if ("audience".equals(name)) inAudience = false;
                    if (current != null && current.equals(name) && text != null) {
                        String value = text.toString().trim();
                        switch (current) {
                            case "payload" -> req.payload = value;
                            case "status_id" -> { if (req.statusId == null) req.statusId = value; }
                            case "to" -> { if (!value.isEmpty() && req.audience.size() <= MAX_AUDIENCE) req.audience.add(extractUserId(value)); }
                            default -> { }
                        }
                        current = null;
                        text = null;
                    }
                }
            }
        } catch (XMLStreamException e) {
            logger.warning("Error parsing status element: " + e.getMessage());
            return null;
        }
        return req;
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static boolean isUuid(String s) {
        if (s == null || s.length() != 36) return false;
        try { UUID.fromString(s); return true; } catch (IllegalArgumentException e) { return false; }
    }

    private String extractUserId(String jid) {
        // "u_7f3a9b2c@domain.com/mobile" → "u_7f3a9b2c"
        if (jid == null) return null;
        int at = jid.indexOf('@');
        return at == -1 ? jid : jid.substring(0, at);
    }

    private void sendError(Session session, String iqId, String condition) {
        session.writeXML(String.format(
            "<iq type='error'%s><error type='cancel'><%s xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>",
            iqId != null ? " id='" + escapeXml(iqId) + "'" : "", condition));
    }

    private String getAttr(StartElement element, String name) {
        Attribute attr = element.getAttributeByName(new QName(name));
        return attr != null ? attr.getValue() : null;
    }

    private void consumeElement(XMLEventReader reader) {
        try {
            int depth = 1;
            while (reader.hasNext() && depth > 0) {
                XMLEvent e = reader.nextEvent();
                if (e.isStartElement()) depth++;
                if (e.isEndElement()) depth--;
            }
        } catch (XMLStreamException ignored) {}
    }

    private String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("'", "&apos;").replace("\"", "&quot;");
    }
}
