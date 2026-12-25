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
        try {
            switch (c.name) {
                case "create"   -> svc.create(s, id, c, ids -> { try { return db.allUsersExist(ids); } catch (
                        SQLException e) { return false; } });
                case "add", "remove", "leave", "role", "info", "settings", "delete" -> {
                    if (g == null) { iqError(s, id, "bad-request"); return; }
                    // add/remove/role need a subject; an added user must exist (any id was accepted and became a "member")
                    String subject = Ids.userId(c.attr("user"));
                    if (Set.of("add", "remove", "role").contains(c.name) && subject == null) { iqError(s, id, "bad-request"); return; }
                    if (c.name.equals("add") && !db.allUsersExist(List.of(subject))) { iqError(s, id, "item-not-found"); return; }
                    svc.submitSys(s, id, g, c.name, c, ok -> { if (ok && c.name.equals("add")) forget(g, subject); }); }
                case "join"          -> handleJoin(s, id, g, c);
                case "join-requests" -> {                                       // who waits, in all groups I'm an admin of
                    StringBuilder sb = new StringBuilder("<join-requests xmlns='urn:xmpp:group:0'>");
                    for (var q : repo.joinRequestsFor(s.getUid())) sb.append("<r group='").append(q.groupId()).append("' u='").append(q.userId()).append("' at='").append(q.at()).append("'/>");
                    iqResult(s, id, sb.append("</join-requests>").toString()); }
                case "join-refuse"   -> {
                    GroupState st = g == null ? null : svc.loadedStateOf(g);
                    if (st == null || !st.isAdmin(s.getUid())) { iqError(s, id, "forbidden"); return; }
                    forget(g, Ids.userId(c.attr("user"))); iqResult(s, id, ""); }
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
        // Different answers: "forbidden" tells a phone that it isn't in the group any more, and it acts on that
        if (st == null) { iqError(s, id, "item-not-found"); return; }
        if (!st.members.containsKey(s.getUid())) { iqError(s, id, "forbidden"); return; }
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

    /**
     * With an invite link: a signed self-add. If the link needs an admin's yes, the person is put on the list and gets
     * <pending/>; the admin lets them in with an ordinary add.
     */
    private void handleJoin(Session s, String id, String g, Tree c) throws SQLException {
        GroupState st = g == null ? null : svc.loadedStateOf(g);
        if (st != null && st.members.containsKey(s.getUid())) {
            // Sent again because the answer was lost: they're in (and a link for one person is used up by now)
            if ("1".equals(c.attr("r"))) iqResult(s, id, "<joined xmlns='urn:xmpp:group:0' group='" + g + "'/>");
            else iqError(s, id, "conflict");
            return;
        }
        String token = c.attr("token");
        GroupRepository.Link link = repo.linkOf(token);
        if (link == null || st == null || !link.groupId().equals(g)) { iqError(s, id, "item-not-found"); return; }
        if (link.approval()) {
            if (repo.addJoinRequest(g, s.getUid())) svc.tellAdmins(g, st, s.getUid());
            iqResult(s, id, "<pending xmlns='urn:xmpp:group:0' group='" + g + "'/>");
            return;
        }
        if (!repo.useLink(token)) { iqError(s, id, "item-not-found"); return; }
        svc.submitSys(s, id, g, "join", c, ok -> {
            if (ok) forget(g, s.getUid());
            else try { repo.unuseLink(token); } catch (SQLException e) { logger.warning("link use not given back: " + e.getMessage()); }
        });
    }

    private void forget(String g, String u) {
        try { repo.removeJoinRequest(g, u); } catch (SQLException e) { logger.warning("join request not removed: " + e.getMessage()); }
    }

    // <link group='G' reset='1'? ttl='seconds'? uses='n'? approval='0|1'?/>: the group's invite link (admins only).
    // reset revokes every old link first. The settings change the link there is; a new one takes over the last one's.
    private void handleLink(Session s, String id, String g, Tree c) throws SQLException {
        GroupState st = g == null ? null : svc.loadedStateOf(g);
        if (st == null || !st.isAdmin(s.getUid())) { iqError(s, id, "forbidden"); return; }
        boolean reset = "1".equals(c.attr("reset")) || "true".equals(c.attr("reset"));
        if (reset) repo.revokeLinks(g);
        GroupRepository.Link last = repo.lastLink(g), link = reset ? null : repo.activeLink(g);
        long ttl = clamp(c.attr("ttl"), last == null ? 0 : last.ttlSeconds(), 365L * 24 * 3600);
        int uses = (int) clamp(c.attr("uses"), last == null ? 0 : last.maxUses(), 1000);
        boolean approval = c.attr("approval") == null ? last != null && last.approval() : "1".equals(c.attr("approval"));
        if (link == null) link = repo.createLink(g, s.getUid(), ttl, uses, approval);
        else if (ttl != link.ttlSeconds() || uses != link.maxUses() || approval != link.approval()) {
            repo.updateLink(link.token(), ttl, uses, approval);
            link = repo.activeLink(g);
        }
        iqResult(s, id, "<link xmlns='urn:xmpp:group:0' group='" + g + "' token='" + Xml.esc(link.token()) + "' ttl='" + link.ttlSeconds() + "' expires='"
                + link.expiresAt() + "' uses='" + link.maxUses() + "' approval='" + (link.approval() ? 1 : 0) + "'/>");
    }

    private static long clamp(String v, long otherwise, long max) {
        if (v == null) return otherwise;
        try { return Math.max(0, Math.min(max, Long.parseLong(v))); } catch (NumberFormatException e) { return otherwise; }
    }

    // <link-preview token='T'/>: what the link opens, for the "Join group?" sheet. Anyone holding the token may ask.
    private void handleLinkPreview(Session s, String id, Tree c) throws SQLException {
        GroupRepository.Link link = repo.linkOf(c.attr("token"));
        String g = link == null ? null : link.groupId();
        GroupState st = g == null ? null : svc.loadedStateOf(g);
        if (st == null) { iqError(s, id, "item-not-found"); return; }
        iqResult(s, id, "<link-preview xmlns='urn:xmpp:group:0' group='" + g + "' name='" + Xml.esc(st.name)
                + "' description='" + Xml.esc(st.description == null ? "" : st.description)
                + "' avatar='" + Xml.esc(st.avatarRef == null ? "" : st.avatarRef) + "' count='" + st.memberCount
                + "' member='" + st.members.containsKey(s.getUid()) + "' approval='" + (link.approval() ? 1 : 0)
                + "' asked='" + (link.approval() && repo.hasJoinRequest(g, s.getUid()) ? 1 : 0) + "'/>");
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
