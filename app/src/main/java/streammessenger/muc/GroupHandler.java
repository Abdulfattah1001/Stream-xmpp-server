package streammessenger.muc;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import javax.xml.stream.XMLEventReader;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.events.StartElement;
import javax.xml.stream.events.XMLEvent;

import streammessenger.db.DatabaseManager;
import streammessenger.security.DeliveryService;
import streammessenger.session.Session;
import streammessenger.stanza.StanzaHandler;
import streammessenger.util.Ids;
import streammessenger.util.Xml;

public final class GroupHandler implements StanzaHandler {
    private static final String TAG = "GroupHandler";
    private static final Logger logger = Logger.getLogger(GroupHandler.class.getName());
    private final GroupService svc; private final GroupRepository repo; private final GroupReceipts receipts;
    private final DatabaseManager db; private final DeliveryService delivery; private final String groupsDomain;
    private static final int SNAP_PAGE = 256;

    public GroupHandler(GroupService sv, GroupRepository repo, GroupReceipts r,
                        DatabaseManager db, DeliveryService delivery, String domain){
        this.svc = sv; this.repo = repo; this.receipts = r;
        this.db = db; this.delivery = delivery; this.groupsDomain = domain;
    }

    @Override
    public void handle(StartElement element, XMLEventReader reader, Session session) {
        if (!session.isAuthenticated()) {
            consumeElement(reader);
            return;
        }

        try{
            String localName = element.getName().getLocalPart();
            switch (localName){
                case "message" -> handleMessage(session, element,  reader);
                case "iq" -> handleIq(session, element, reader);
            }
        }catch (XMLStreamException e){
            e.printStackTrace();
            logger.info("ERROR IN GROUP HANDLER: "+e.getMessage());
        }
    }

    /** XMPPStreamProcessor: <message type='groupchat'> */
    public void handleMessage(Session s, StartElement se, XMLEventReader r) throws XMLStreamException {
        svc.submitMessage(s, Tree.read(se, r));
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

    /** XMPPStreamProcessor: any <iq to='groups.<domain>'> (cheap routing key, no need to peek the reader) */
    public void handleIq(Session s, StartElement se, XMLEventReader r) throws XMLStreamException {
        Tree iq = Tree.read(se, r);
        String id = iq.attr("id");
        if (id == null || iq.kids.isEmpty()) return;
        Tree c = iq.kids.get(0);
        String g = Ids.userId(c.attr("group")) == null ? Ids.userId(c.attr("group_id")) : Ids.userId(c.attr("group"));
        logger.info("THE XML IS: "+c.xml());
        try {
            switch (c.name) {
                case "create"   -> svc.create(s, id, c, ids -> { try { return db.allUsersExist(ids); } catch (
                        SQLException e) { return false; } });
                case "add", "remove", "leave", "role", "info", "settings" -> {
                    if (g == null) { iqError(s, id, "bad-request"); return; }
                    // TODO: Validate the actor against the DB, never trust the authorization of the client lib
                    // add/remove/role need a subject; an added user must exist (any id was accepted and became a "member")
                    String subject = Ids.userId(c.attr("user"));
                    if (Set.of("add", "remove", "role").contains(c.name) && subject == null) { iqError(s, id, "bad-request"); return; }
                    if (c.name.equals("add") && !db.allUsersExist(List.of(subject))) { iqError(s, id, "item-not-found"); return; }
                    svc.submitSys(s, id, g, c.name, c); }
                case "join"         -> {                                        // with an invite link: a signed self-add
                    String linked = repo.groupOfLink(c.attr("token"));
                    if (g == null || !g.equals(linked)) { iqError(s, id, "item-not-found"); return; }
                    svc.submitSys(s, id, g, "join", c); }
                case "link"         -> handleLink(s, id, g, c);
                case "link-preview" -> handleLinkPreview(s, id, c);
                case "skdm-batch"   -> svc.submitSkdm(s, id, g, c);
                case "skdm-request" -> handleSkdmRequest(s, id, g, c);
                case "snapshot"     -> handleSnapshot(s, id, g, c);
                case "read"         -> { receipts.onRead(s, g, Long.parseLong(c.attr("upto"))); iqResult(s, id, ""); }
                case "sync"         -> { SessionGroupState st = s.groupState(g); if (st != null) { synchronized (st) { st.setLive(false); } delivery.request(s); } iqResult(s, id, ""); }
                default             -> iqError(s, id, "feature-not-implemented");
            }
        } catch (SQLException | RuntimeException e) { iqError(s, id, "internal-server-error"); }
    }

    // ------- THE JOIN SNAPSHOT -------------------------------------------------------------
    // <iq type='get'><snapshot group='G' after='' /></iq>   (client pages with after=<last user in previous page>)
    private void handleSnapshot(Session s, String id, String g, Tree c) throws SQLException {
        GroupState st = svc.loadedStateOf(g);
        if (st == null || !st.members.containsKey(s.getUid())) { logger.info("ERROR REQUESTING FOR SNAPSHOT FORBIDEND "+s.getUid()); iqError(s, id, "forbidden"); return; }
        String after = c.attr("after") == null ? "" : c.attr("after");
        List<GroupRepository.SnapMember> page = repo.snapshotPage(g, after, SNAP_PAGE + 1);
        boolean more = page.size() > SNAP_PAGE;
        if (more) page = page.subList(0, SNAP_PAGE);
        StringBuilder sb = new StringBuilder("<snapshot xmlns='urn:xmpp:group:0' group='").append(g)
            .append("' as_of='").append(svc.committedHead(g)).append("' info_version='").append(st.infoVersion)
            .append("' epoch='").append(st.epoch).append("' name='").append(Xml.esc(st.name))
            .append("' description='").append(Xml.esc(st.description == null ? "" : st.description))
            .append("' avatar='").append(Xml.esc(st.avatarRef == null ? "" : st.avatarRef))
            .append("' send_policy='").append(st.sendPolicy).append("' edit_policy='").append(st.editPolicy)
            .append("' join_policy='").append(st.joinPolicy).append("' count='").append(st.memberCount)
            .append("' more='").append(more).append("'>");
        for (var m : page) {
            sb.append("<m u='").append(m.userId()).append("' r='").append(m.role()).append("' j='").append(m.joinedGseq())
                    .append("' pv='").append(m.profileVersion()).append("'/>");
        }
        sb.append("</snapshot>");
        iqResult(s, id, sb.toString());
    }

    // <link group='G' reset='1'?/>: the group's invite link (admins only). reset revokes every old link first.
    private void handleLink(Session s, String id, String g, Tree c) throws SQLException {
        GroupState st = g == null ? null : svc.loadedStateOf(g);
        if (st == null || !st.isAdmin(s.getUid())) { iqError(s, id, "forbidden"); return; }
        boolean reset = "1".equals(c.attr("reset")) || "true".equals(c.attr("reset"));
        if (reset) repo.revokeLinks(g);
        String token = reset ? null : repo.activeLink(g);
        if (token == null) token = repo.createLink(g, s.getUid());
        iqResult(s, id, "<link xmlns='urn:xmpp:group:0' group='" + g + "' token='" + Xml.esc(token) + "'/>");
    }

    // <link-preview token='T'/>: what the link opens, for the "Join group?" sheet. Anyone holding the token may ask.
    private void handleLinkPreview(Session s, String id, Tree c) throws SQLException {
        String g = repo.groupOfLink(c.attr("token"));
        GroupState st = g == null ? null : svc.loadedStateOf(g);
        if (st == null) { iqError(s, id, "item-not-found"); return; }
        iqResult(s, id, "<link-preview xmlns='urn:xmpp:group:0' group='" + g + "' name='" + Xml.esc(st.name)
                + "' description='" + Xml.esc(st.description == null ? "" : st.description)
                + "' avatar='" + Xml.esc(st.avatarRef == null ? "" : st.avatarRef) + "' count='" + st.memberCount
                + "' member='" + st.members.containsKey(s.getUid()) + "'/>");
    }

    // 1:1 request "please send me your current sender key for G" (durable, no push)
    private void handleSkdmRequest(Session s, String id, String g, Tree c) throws SQLException {
        String target = Ids.userId(c.attr("to")); GroupState st = svc.loadedStateOf(g);
        if (st == null || !st.members.containsKey(s.getUid()) || !st.members.containsKey(target)) { iqError(s, id, "forbidden"); return; }
        int toSlot = 1;
        try { if (c.attr("to_device") != null) toSlot = Integer.parseInt(c.attr("to_device")); } catch (NumberFormatException ignored) {}
        String mid = "skdmreq:" + g + ":" + s.getUid() + "." + s.getSlot() + ">" + target + "." + c.attr("to_device");
        String xml = "<message id='" + Xml.esc(mid) + "' from='" + s.getUid() + "' to='" + target + "' type='chat'><skdm-request xmlns='urn:xmpp:e2ee:group:0' group='"
                + g + "' from_device='" + s.getSlot() + "' to_device='" + Xml.esc(c.attr("to_device")) + "'/></message>";
        delivery.enqueueTo(target, toSlot, s.getUid(), mid, "skdm", xml);
        iqResult(s, id, "");
    }

    static void iqResult(Session s, String id, String inner) {
        s.writeXML(inner.isEmpty() ? "<iq type='result' id='" + Xml.esc(id) + "'/>" : "<iq type='result' id='" + Xml.esc(id) + "'>" + inner + "</iq>");
    }
    static void iqError(Session s, String id, String cond) {
        s.writeXML("<iq type='error' id='" + Xml.esc(id) + "'><error type='cancel'><" + (cond.equals("epoch-mismatch") ? "not-acceptable" : cond)
                + " xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>");
    }
}
