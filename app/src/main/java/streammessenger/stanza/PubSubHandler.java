package streammessenger.stanza;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Logger;

import javax.xml.namespace.QName;
import javax.xml.stream.XMLEventReader;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.events.Attribute;
import javax.xml.stream.events.StartElement;
import javax.xml.stream.events.XMLEvent;

import streammessenger.db.ConnectionPool;
import streammessenger.db.DatabaseManager;
import streammessenger.profile.Profile;
import streammessenger.profile.ProfileMutation;
import streammessenger.profile.UpdateService;
import streammessenger.roster.ProfileVersion;
import streammessenger.session.Session;
import streammessenger.session.SessionRegistry;
import streammessenger.sync.SyncNode;
import streammessenger.sync.Version;

public class PubSubHandler implements StanzaHandler {
    public static final String PROFILE_SYNC_NS = "urn:xmpp:profile-sync:1";
    private static final Logger logger = Logger.getLogger(PubSubHandler.class.getName());
    private final DatabaseManager db;
    private final SessionRegistry registry;
    private final ConnectionPool pool;
    private final SyncNode syncNode;

    public PubSubHandler(ConnectionPool pool, DatabaseManager db, SessionRegistry registry, SyncNode syncNode){
        this.db = db; this.pool = pool;
        this.registry = registry; this.syncNode = syncNode;
    }

    @Override
    public void handle(StartElement element, XMLEventReader reader, Session session) {

        String iqId = getAttr(element, "id");

        if (!session.isAuthenticated()) {
            sendError(session, null, "not-authorized");
            consumeElement(reader);
            return;
        }

        ParsedProfileMetadata p = parsedProfileMetadata(reader);

        if(p == null){
            sendError(session, iqId, "bad-request");
            return;
        }

        UpdateService service = syncNode.getProfileUpdateService();
        try {
            if (p.displayStatus() != null) service.update(session.getUid(), null, ProfileMutation.statusText(p.displayStatus()));
            if (p.displayName() != null) service.update(session.getUid(), null, ProfileMutation.displayName(p.displayName()));
            if (p.avatarUrl() != null) service.update(session.getUid(), null, ProfileMutation.avatarUrl(p.avatarUrl()));
            session.writeXML("<iq type='result' id='" + escapeXml(iqId) + "'/>");
        } catch (SQLException | RuntimeException e) {
            logger.warning("profile not updated: " + e);
            sendError(session, iqId, "internal-server-error");
        }
    }

    public void handleGet(StartElement element, XMLEventReader reader, Session session) throws XMLStreamException {
        String id = getAttr(element, "id");

        while(reader.hasNext()) {
            XMLEvent event = reader.nextEvent();
            try{
                if(event.isStartElement()){
                    StartElement se = event.asStartElement();
                    String name = se.getName().getLocalPart();

                    if("profile-get".equals(name)) {
                        String uid = getAttr(se, "user");
                        Profile profile = uid == null ? null : syncNode.getProfileUpdateService().fetchProfile(uid);
                        session.writeXML("<iq type='result' id='" + escapeXml(id) + "'>"
                                + (profile == null ? "" : "<profiles xmlns='" + PROFILE_SYNC_NS + "'>" + profileXml(profile) + "</profiles>")
                                + "</iq>");
                    }

                    // After connecting: whose profile changed while this device was away
                    if("profile-sync".equals(name)) {
                        long since = number(getAttr(se, "since"));
                        long now = syncNode.changeLog().maxSeq();
                        Set<String> people = new java.util.HashSet<>(db.getContactEdges(session.getUid()));
                        people.add(session.getUid());
                        for (Version v : syncNode.changeLog().latestSince(since, people)) session.invalidate(v.userId(), v.version(), now);
                        session.writeXML("<iq type='result' id='" + escapeXml(id) + "'/>");
                    }
                }
            }catch(SQLException exception){
                logger.info("Exception occurred: handleGet "+exception.getMessage());
            }

            if(event.isEndElement() && event.asEndElement().getName().getLocalPart().equals("iq")) {
                break;
            }
        }
    }

    /** An empty element means the field was cleared. */
    private String profileXml(Profile p) {
        return "<profile user='" + escapeXml(p.userId()) + "' version='" + p.version() + "' updated='" + System.currentTimeMillis() + "'>"
                + "<display-status>" + escapeXml(p.statusText()) + "</display-status>"
                + "<display-name>" + escapeXml(p.displayName()) + "</display-name>"
                + "<username>" + escapeXml(p.username()) + "</username>"
                + "<avatar-url>" + escapeXml(p.avatarUrl()) + "</avatar-url></profile>";
    }

    private static long number(String s) {
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return 0; }
    }

    private ParsedProfileMetadata parsedProfileMetadata(XMLEventReader reader){
        String displayName      = null;
        String displayStatus    = null;
        String avatarUrl        = null;
        String bio              = null;

        try{
            int depth = 1;
            while(reader.hasNext() && depth > 0){
                XMLEvent event = reader.nextEvent();
                if(event.isStartElement()){
                    depth++;
                    StartElement se = event.asStartElement();
                    String name     = se.getName().getLocalPart();
                    String ns =     se.getName().getNamespaceURI();

                    if("avatar_url".equals(name)){ avatarUrl = readText(reader); depth--; }

                    if("display_name".equals(name)) { displayName = readText(reader); depth--; }

                    if("display_status".equals(name)) { displayStatus = readText(reader); depth--; }

                    if("bio".equals(name)) { bio = readText(reader); depth--; }
                }

                if(event.isEndElement()) depth--;
            }
        }catch(XMLStreamException e){
            logger.warning("parsedProfileMetadata error: "+e.getMessage());
            return null;
        }

        return new ParsedProfileMetadata(displayName, displayStatus, avatarUrl, bio);
    }

    private String readText(XMLEventReader reader) {
        StringBuilder sb = new StringBuilder();
        try {
            while (reader.hasNext()) {
                XMLEvent e = reader.peek();
                if (e.isCharacters()) {
                    reader.nextEvent();
                    sb.append(e.asCharacters().getData());
                } else break;
            }
            if (reader.hasNext() && reader.peek().isEndElement()) {
                reader.nextEvent();
            }
        } catch (XMLStreamException ignored) {}
        return sb.toString().trim();
    }

    private String getAttr(StartElement el, String name) {
        Attribute attr = el.getAttributeByName(new QName(name));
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

    private void sendError(Session s, String iqId, String cond) {
        s.writeXML(String.format(
                "<iq type='error'%s>" +
                        "<error type='cancel'>" +
                        "<%s xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/>" +
                        "</error></iq>",
                iqId != null ? " id='" + escapeXml(iqId) + "'" : "",
                cond
        ));
    }

    private String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("'", "&apos;");
    }

    public record ParsedProfileMetadata(
            String displayName,
            String displayStatus,
            String avatarUrl,
            String bio
    ){}
}