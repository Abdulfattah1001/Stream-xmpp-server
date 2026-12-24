package streammessenger.stanza;

import javax.xml.namespace.QName;
import javax.xml.stream.XMLEventReader;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.events.Attribute;
import javax.xml.stream.events.StartElement;
import javax.xml.stream.events.XMLEvent;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import streammessenger.db.DatabaseManager;
import streammessenger.metrics.ServerMetrics;
import streammessenger.push.PushNotificationService;
import streammessenger.security.DeliveryService;
import streammessenger.session.Session;
import streammessenger.session.SessionRegistry;

/**
 * Handles <message> stanzas with full E2E encryption support.
 * <p>
 * The server is a BLIND ROUTER for encrypted messages.
 * It reads only the routing attributes (from, to, id, type)
 * and stores/forwards the ciphertext without decrypting.
 * <p>
 * Supported message types:
 *   text     → encrypted body text
 *   image    → encrypted image key + media storage reference
 *   video    → encrypted video key + media storage reference
 *   audio    → encrypted audio key + media storage reference
 *   file     → encrypted file key + media storage reference
 *   location → encrypted coordinates
 *   contact  → encrypted contact vCard
 * <p>
 * Custom namespace: urn:xmpp:e2ee:0
 * <p>
 * Example stanza (text message):
 *   <message id='m1' to='u_abc123@domain.com' type='chat'>
 *     <encrypted xmlns='urn:xmpp:e2ee:0'
 *                msg_type='text'
 *                iv='BASE64_IV'>
 *       BASE64_CIPHERTEXT
 *     </encrypted>
 *   </message>
 * <p>
 * Example stanza (image message):
 *   <message id='m2' to='u_abc123@domain.com' type='chat'>
 *     <encrypted xmlns='urn:xmpp:e2ee:0'
 *                msg_type='image'
 *                iv='BASE64_IV'
 *                storage_key='media/abc123.enc'
 *                mime='image/jpeg'
 *                size='204800'>
 *       BASE64_ENCRYPTED_MEDIA_KEY
 *     </encrypted>
 *     <reply-to xmlns='urn:xmpp:e2ee:0' id='m0'/>
 *   </message>
 * <p>
 * Delivery receipts (sent back to sender):
 *   <message id='receipt-uuid' to='sender@domain.com'>
 *     <received xmlns='urn:xmpp:receipts' id='m1'/>
 *   </message>
 * <p>
 * Read receipts:
 *   <message id='read-uuid' to='sender@domain.com'>
 *     <displayed xmlns='urn:xmpp:receipts' id='m1'/>
 *   </message>
 *
 *   <p>
 * Destructive messages types
 *      <message id='read-uuid' to='sender@domain.com'>
 *         <descructive>message content</descructive>
 *      </message>
 * <p>
 * Last message correct
 *      <message id='read-uuid' to='sender@domain.com'>
 *          <encrypted>
 *              <body></body>
 *          </encrypted>
 *          <replace id='prev-read-uuid' xmlns='urn:xmpp:message-correct:0'/>
 *      </message>
 *  Reply to a message
 *      <message id='read-uuid' to='sender@domain.com'>
 *           <encrypted>
 *               <body></body>
 *               <reply to='@sender@domain.com' id='read-uuid' xmlns='urn:xmpp:reply:0'/>
 *           </encrypted>
 *      </message>
 *   <p>
 *   <b>Support for ADVANCE MESSAGE PROCESSING XEP 0079</b>
 *   <i>A protocol that enables an end-to-end entity to specify additional
 *   semantics for XMPP <message/> stanza. This protocol is typically used by client to inform
 *   the receiving server or client how to deliver or render s particular stanza,
 *   such as providing an expiration time or resource-matching strategy
 *   </i>
 * @{@link <a href="https://xmpp.org/extensions/xep-0079.html">Advanced Message Processing</a>}
 * <p>
 * <b>XEP-0482  Call Invites</b>
 * <p>
 * <message from='sender@domain.com' to='receiver@domain.com' id='read-uuid' type='chat'>
 *     <invite video='true' xmlns='urn:xmpp:call-invites:0'>
 *         <jingle sid='sids'/>
 *     </invite>
 * </message>
 *  <p>
 * <message to='mara@example.com' type='chat'>
 *   <retract id='id1' xmlns='urn:xmpp:call-invites:0' />
 * </message>
 * <p>
 * <message to='mara@example.com' type='chat'>
 *   <accept id='id1' xmlns='urn:xmpp:call-invites:0'>
 *     <jingle sid='sid1' jid='mixer@example.com/uuid' />
 *   </accept>
 * </message>
 *
 * <p>
 * <message to='mara@example.com' type='chat'>
 *   <reject id='id1' xmlns='urn:xmpp:call-invites:0' />
 * </message>
 * <p>
 * <message to='mara@example.com' type='chat'>
 *   <left id='id1' xmlns='urn:xmpp:call-invites:0' />
 * </message>
 */
public final class EncryptedMessageHandler implements StanzaHandler {

    private static final Logger logger = Logger.getLogger(EncryptedMessageHandler.class.getName());

    private static final String E2EE_NS     = "urn:xmpp:e2ee:0";
    private static final String REACTIONS_NS = "urn:xmpp:reactions:0";
    private static final String RECEIPTS_NS = "urn:xmpp:receipts";
    private static final String SERVER_RECEIPT_NS = "urn:xmpp:server:receipts";
    private static final String CHAT_NS     = "http://jabber.org/protocol/chatstates";
    private static final String MESSAGE_CORRECTION = "urn:xmpp:message-correct:0";
    private static final String REPLY_NS = "urn:xmpp:reply:0";
    private static final String CALL_NS = "urn:xmpp:call-invites:0";

    private final SessionRegistry registry;
    private final DatabaseManager db;
    private final ServerMetrics metrics;
    private final ReactionHandler reactionHandler;
    private final CRDTNoteHandler crdtNoteHandler;
    private final DeliveryService delivery;
    private final ConcurrentHashMap<String, CallState> activeCalls =
            new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "call-scheduler");
                t.setDaemon(true);
                return t;
            });
    private final ConcurrentHashMap<String, ScheduledFuture<?>> ringTimeout =
            new ConcurrentHashMap<>();

    public EncryptedMessageHandler(SessionRegistry registry,
                          DatabaseManager db,
                          ServerMetrics metrics, ReactionHandler reactionHandler, CRDTNoteHandler crdtNoteHandler,
                                   DeliveryService deliveryService) {
        this.registry = registry; this.db       = db;
        this.metrics  = metrics;
        this.delivery = deliveryService;
        this.reactionHandler = reactionHandler;
        this.crdtNoteHandler = crdtNoteHandler;
        scheduler.scheduleAtFixedRate(() -> { try { sweepCalls(); } catch (Exception e) { logger.warning("call sweep: " + e); } },
                1, 1, TimeUnit.MINUTES);
    }

    @Override
    public void handle(StartElement element,
                       XMLEventReader reader,
                       Session session) {
        if (!session.isAuthenticated()) {
            consumeElement(reader);
            return;
        }

        String id   = getAttr(element, "id");
        String to   = getAttr(element, "to");
        String type = getAttr(element, "type");

        if (id == null) id = UUID.randomUUID().toString();

        if (to == null || to.isBlank()) {
            consumeElement(reader);
            return;
        }

        try{
            // TODO: Reactions needs to be moved to message handler, consolidate them together
            XMLEvent event = reader.peek();
            if(event.isStartElement()){
                StartElement sE = event.asStartElement();
                String name = sE.getName().getLocalPart();
                if(name.equals("reactions")) {
                    // Consumes the whole <message>: stop here (going on would parse the NEXT stanza)
                    final String rid = id;
                    final boolean blocked = db.isBlocked(bareJid(to), session.getUid()); // accepted silently, never delivered
                    reactionHandler.handleQueued(reader, session, rid,
                            (toUid, xml) -> blocked || delivery.enqueue(toUid, session.getUid(), "react:" + rid, "reaction", xml),
                            () -> sendServerReceipt(session, rid));
                    return;
                }
                if(name.equals("crdt-op")) crdtNoteHandler.handle(sE, reader, session);
            }
        } catch (XMLStreamException e) {
            logger.info("Error peeking <message> stanza: "+e.getMessage());
        }

        // Strip resource - route to bare JID
        String toContactId = bareJid(to);
        // Parse the message content
        ParsedMessage parsed = parseMessageContent(reader, id);

        // Update the last seen status of the sender
        session.touchActivity();

        if (parsed.isReceiptOnly()) {
            routeReceipt(parsed, session, toContactId, id);
            return;
        }

        if (parsed.isChatStateOnly()) {
            routeChatState(parsed, session, toContactId, type);
            return;
        }

        if (parsed.isDeleted()) {
            routeDeletedMessage(parsed, session, toContactId, id);
            return;
        }

        if(parsed.isCallType()) {
            handelCalls(parsed, id, session, toContactId);
            return;
        }

        if(parsed.isRetry()) {
            handleRetryMessage(parsed, session, toContactId, id);
            return;
        }

        if (parsed.encryptedContent() == null && parsed.mediaUrl == null) {
            sendNotAcceptableError(session, id);
            consumeElement(reader);
            return;
        }

        // Route or store the encrypted message
        routeOrStoreMessage(parsed, session, toContactId, type, id);
    }

    // =========================================================================
    // Calls (Twilio rooms; this only signals). One state machine per call id (sid):
    //   invite -> ringing -> accept -> ended
    // Every call ends through finish(), which tells whoever still needs telling and stores a
    // call-log summary (urn:xmpp:call:1) for BOTH people through the durable queue.
    // =========================================================================

    /** How long a call rings before it's a missed call. */
    private static final long RING_TIMEOUT_MS = 45_000;
    private static final String INVITES_NS = "urn:xmpp:call-invites:0";
    private final ConcurrentHashMap<String, Long> answeredAt = new ConcurrentHashMap<>();

    private void handelCalls(ParsedMessage parsed, String id, Session from, String toContactId) {
        String action = parsed.callAction();
        if (action == null || parsed.callId() == null || parsed.callId().isBlank()) {
            logger.info("Call stanza without action or sid; ignored");
            return;
        }
        switch (action) {
            case "invite"  -> handleCanInvite(parsed, id, from, toContactId);
            case "ringing" -> handleRinging(parsed, id, from, toContactId);
            case "accept"  -> handleCallAccept(parsed, id, from, toContactId);
            case "reject"  -> handleReject(parsed, from);
            case "retract" -> handleEnded(parsed, id, from, toContactId);
            case "ended", "left" -> handleEnded(parsed, id, from, toContactId);
            default -> logger.info("Unknown call action " + action);
        }
    }

    /** Signals one participant over the live connection (ringing UI only; the summary is durable). */
    private void signal(String toUid, String fromUid, String element, String sid, String reason) {
        String xml = String.format("""
                <message type='chat' from='%s' id='%s'>
                    <%s xmlns='%s'%s>
                        <sid>%s</sid>
                    </%s>
                </message>
                """, escapeXml(fromUid), UUID.randomUUID(), element, INVITES_NS,
                reason == null ? "" : " reason='" + escapeXml(reason) + "'", escapeXml(sid), element);
        for (Session s : registry.readySessions(toUid)) s.writeXML(xml);
    }

    private void handleCanInvite(ParsedMessage parsed, String messageId, Session callerSession, String toContactId) {
        String callerId = callerSession.getUid();
        String calleeId = bareJid(toContactId);
        String sid = parsed.callId();
        if (activeCalls.containsKey(sid)) return; // retransmitted invite

        if (isInActiveCall(callerId)) {
            signal(callerId, calleeId, "reject", sid, "self-busy");
            return;
        }
        if (db.isBlocked(calleeId, callerId)) {
            // Don't reveal the block: it just never rings
            logger.info("Call to a user who blocked the caller: not rung");
            return;
        }
        CallState state = new CallState(sid, callerId, callerSession.getContactId(), calleeId, "", mediaOf(parsed.roomName()), System.currentTimeMillis());
        if (isInActiveCall(calleeId)) {
            activeCalls.put(sid, state);
            signal(callerId, calleeId, "reject", sid, "busy");
            finish(sid, "MISSED", "busy");
            return;
        }
        activeCalls.put(sid, state);

        for (Session s : registry.readySessions(calleeId)) {
            String key = callKey(parsed, calleeId, s.getSlot(), callerSession.getSlot());
            s.writeXML(String.format("""
                <message type='chat' from='%s' id='%s'>
                    <invite xmlns='%s'>
                        <room-name>%s</room-name>
                        <sid>%s</sid>%s
                    </invite>
                </message>
                """, escapeXml(callerId), escapeXml(messageId), INVITES_NS, escapeXml(parsed.roomName()), escapeXml(sid),
                    key == null ? "" : "<key>" + escapeXml(key) + "</key>"));
        }

        // The app rings from the push (it shows the full-screen incoming call)
        PushNotificationService push = PushNotificationService.getInstance();
        if (push != null) push.sendPushCallNotification(calleeId, parsed.roomName(), state.callType(), sid, callerId,
                callKey(parsed, calleeId, 1, callerSession.getSlot()));

        ScheduledFuture<?> timeout = scheduler.schedule(() -> {
            CallState cs = activeCalls.get(sid);
            if (cs != null && "ringing".equals(cs.state())) {
                logger.info("Call missed (no answer): " + sid);
                signal(cs.callerId(), cs.calleeId(), "reject", sid, "no-answer"); // caller stops dialing
                cancelRinging(cs, "timeout");                                     // callee stops ringing
                finish(sid, "MISSED", "no-answer");
            }
        }, RING_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        ringTimeout.put(sid, timeout);
        logger.info("Call initiated: SID: " + sid);
    }

    /**
     * The call's media key, encrypted by the caller for one of the callee's devices; null if there is none for it.
     * The server can't read it. Marked with the caller's device when that isn't their main phone, as in messages.
     */
    private static String callKey(ParsedMessage parsed, String calleeId, int slot, int callerSlot) {
        String key = slot == 1 ? parsed.callKey() : parsed.copies().stream()
                .filter(c -> c.slot() == slot && c.user().equals(calleeId)).map(DeviceCopy::content).findFirst().orElse(null);
        if (key == null || key.isBlank() || key.length() > MAX_CALL_KEY) return null;
        return callerSlot == 1 ? key : callerSlot + "~" + key;
    }
    /** It must fit in a push. */
    private static final int MAX_CALL_KEY = 2_000;

    /** Stops the callee's incoming-call screen: live signal, and a push for a screen opened from a push. */
    private void cancelRinging(CallState cs, String reason) {
        signal(cs.calleeId(), cs.callerId(), "retract", cs.callId(), reason);
        PushNotificationService push = PushNotificationService.getInstance();
        if (push != null) push.sendCallCancelled(cs.calleeId(), cs.callId(), reason);
    }

    private void handleRinging(ParsedMessage parsed, String messageId, Session calleeSession, String toContactId) {
        CallState cs = activeCalls.get(parsed.callId());
        if (cs == null || !cs.calleeId().equals(calleeSession.getUid())) return; // only the callee rings
        signal(cs.callerId(), cs.calleeId(), "ringing", cs.callId(), null);
    }

    private void handleCallAccept(ParsedMessage parsed, String messageId, Session calleeSession, String toContactId) {
        String sid = parsed.callId();
        CallState state = activeCalls.get(sid);
        if (state == null) {
            // Too late (timed out or cancelled): tell the callee so its screen closes
            signal(calleeSession.getUid(), calleeSession.getUid(), "retract", sid, "gone");
            return;
        }
        if (!state.calleeId().equals(calleeSession.getUid()) || !"ringing".equals(state.state())) return;

        ScheduledFuture<?> timeout = ringTimeout.remove(sid);
        if (timeout != null) timeout.cancel(false);
        activeCalls.put(sid, state.withState("active"));
        answeredAt.put(sid, System.currentTimeMillis());
        signal(state.callerId(), state.calleeId(), "accept", sid, parsed.callReason());   // "e2ee": it has the call's key
        // Answered here: the callee's other devices stop ringing
        for (Session s : registry.readySessions(calleeSession.getUid())) {
            if (s != calleeSession) s.writeXML("<message type='chat' from='" + escapeXml(state.callerId()) + "' id='" + UUID.randomUUID()
                    + "'><retract xmlns='" + INVITES_NS + "' reason='answered'><sid>" + escapeXml(sid) + "</sid></retract></message>");
        }
        logger.info("Call accepted: " + sid);
    }

    private void handleReject(ParsedMessage parsed, Session calleeSession) {
        CallState cs = activeCalls.get(parsed.callId());
        if (cs == null || !cs.calleeId().equals(calleeSession.getUid())) return;
        if ("unavailable".equals(parsed.callReason())) {
            // The phone can't ring (its notifications are off). Another device of theirs may still be ringing: let it.
            // By device, not session: a phone whose app was killed still has its old session here for a while
            if (!"ringing".equals(cs.state())
                    || registry.readySessions(cs.calleeId()).stream().anyMatch(s -> s.getSlot() != calleeSession.getSlot())) return;
            signal(cs.callerId(), cs.calleeId(), "reject", cs.callId(), "unavailable");
            finish(cs.callId(), "MISSED", "unavailable");
            return;
        }
        signal(cs.callerId(), cs.calleeId(), "reject", cs.callId(), "declined");
        finish(cs.callId(), "REJECTED", "declined");
    }

    /** Hang-up by either side. Before an answer: the caller cancelled, or the callee declined. */
    private void handleEnded(ParsedMessage parsed, String messageId, Session who, String toContactId) {
        CallState cs = activeCalls.get(parsed.callId());
        if (cs == null) return; // already finished (both hung up, or timed out)
        String uid = who.getUid();
        boolean isCaller = cs.callerId().equals(uid);
        if (!isCaller && !cs.calleeId().equals(uid)) return; // not a participant

        if ("ringing".equals(cs.state())) {
            if (isCaller) { cancelRinging(cs, "cancelled"); finish(cs.callId(), "MISSED", "cancelled"); }
            else { signal(cs.callerId(), cs.calleeId(), "reject", cs.callId(), "declined"); finish(cs.callId(), "REJECTED", "declined"); }
            return;
        }
        String other = isCaller ? cs.calleeId() : cs.callerId();
        signal(other, uid, "ended", cs.callId(), null);
        // A voice call that had video at some point is a video call in the log
        if (parsed.hadVideo()) activeCalls.computeIfPresent(cs.callId(), (k, v) -> v.withMedia("video"));
        finish(cs.callId(), "COMPLETED", null);
    }

    /** The kind of call, from its room's name: "a-…" is a voice call. */
    static String mediaOf(String roomName) {
        return roomName != null && roomName.startsWith("a-") ? "audio" : "video";
    }

    /**
     * Ends a call once: forgets it and queues the call-log summary for both people.
     * duration is in SECONDS from the answer; started-at is the answer time (ring start if unanswered).
     */
    private void finish(String sid, String status, String reason) {
        CallState cs = activeCalls.remove(sid);
        if (cs == null) return;
        ScheduledFuture<?> t = ringTimeout.remove(sid);
        if (t != null) t.cancel(false);
        Long answered = answeredAt.remove(sid);
        long started = answered != null ? answered : cs.startedAt();
        long durationSec = answered != null ? Math.max(0, (System.currentTimeMillis() - answered) / 1000) : 0;

        String summaryId = "call-" + sid; // same id for both people: one call-log row each, retries are idempotent
        String stanza = String.format("""
                <message type='chat' from='%s' to='%s' id='%s'>
                    <call xmlns='urn:xmpp:call:1' calleeId='%s' callerId='%s' sid='%s' action='ended' media='%s' duration='%d' started-at='%d' status='%s'%s/>
                </message>
                """,
                escapeXml(cs.callerId()), escapeXml(cs.calleeId()), escapeXml(summaryId),
                escapeXml(cs.calleeId()), escapeXml(cs.callerId()), escapeXml(sid),
                escapeXml(cs.callType()), durationSec, started, status,
                reason == null ? "" : " reason='" + escapeXml(reason) + "'");
        if (!delivery.enqueue(cs.callerId(), cs.calleeId(), summaryId, "chat", stanza))
            logger.warning("Couldn't queue call summary for " + cs.callerId());
        if (!delivery.enqueue(cs.calleeId(), cs.callerId(), summaryId, "chat", stanza))
            logger.warning("Couldn't queue call summary for " + cs.calleeId());
        logger.info("Call " + sid + " finished: " + status + ", " + durationSec + " s");
    }

    /**
     * Calls whose participants vanished without hanging up (app killed, phone off): end them, so
     * those people aren't "already in a call" forever. Runs every minute.
     */
    private void sweepCalls() {
        long now = System.currentTimeMillis();
        for (CallState cs : activeCalls.values()) {
            if (!"active".equals(cs.state())) continue; // ringing calls have their own timeout
            Long answered = answeredAt.get(cs.callId());
            boolean tooLong = answered != null && now - answered > 4L * 3600_000;
            boolean bothGone = registry.getByUserId(cs.callerId()).filter(Session::isAuthenticated).isEmpty()
                    && registry.getByUserId(cs.calleeId()).filter(Session::isAuthenticated).isEmpty();
            // Gone on two sweeps in a row (a quick reconnect doesn't end the call)
            if (tooLong || (bothGone && !goneOnce.add(cs.callId()))) { goneOnce.remove(cs.callId()); finish(cs.callId(), "COMPLETED", null); }
            else if (!bothGone) goneOnce.remove(cs.callId());
        }
    }

    private final java.util.Set<String> goneOnce = ConcurrentHashMap.newKeySet();

    // =========================================================================
    // Routing
    // =========================================================================

    /**
     * Attempts to deliver the message to the recipient.
     * If offline: stores in database for later delivery.
     * Either way: sends delivery receipt back to sender.
     */
    private void routeOrStoreMessage(ParsedMessage parsed, Session sender, String toRaw, String type, String messageId) {
        /*String to   = Ids.userId(toRaw);                 // "u_x@domain/res" or "u_x" -> "u_x"
        String from = sender.getUserId();*/

        if (db.isBlocked(toRaw, sender.getUid())) {
            sendServerReceipt(sender, messageId);
            return;
        }  // silently accepted


        for (DeviceCopy copy : parsed.copies()) {
            if (OWN_DEVICES.equals(parsed.msgType()) && !copy.user().equals(sender.getUid())) continue;
            boolean theirs = copy.user().equals(bareUid(toRaw)), mine = copy.user().equals(sender.getUid());
            if (!theirs && !mine) continue;
            if (copy.slot() == 1 ? !mine || sender.getSlot() == 1 : !delivery.linkedSlots(copy.user()).contains(copy.slot())) continue;
            if (mine && copy.slot() == sender.getSlot()) continue;
            delivery.enqueueTo(copy.user(), copy.slot(), sender.getUid(), messageId, "chat",
                    buildEncryptedStanza(messageId, sender.getUid(), sender.getSlot(), toRaw, type, parsed, copy.content()));
        }
        // Only for the sender's own other devices, which the copies above were for
        if (OWN_DEVICES.equals(parsed.msgType())) { sendServerReceipt(sender, messageId); return; }

        // Nothing for the recipient's main phone: a note to self from my main phone, or a resend to one linked device ("-")
        boolean toSelf = bareUid(toRaw).equals(sender.getUid());
        if (toSelf && sender.getSlot() == 1 || parsed.encryptedContent() != null && "-".equals(parsed.encryptedContent().strip())) {
            sendServerReceipt(sender, parsed.isDeleted() ? parsed.deletedMessageId() : parsed.replaceId() != null ? parsed.replaceId() : messageId);
            return;
        }

        String stanza = buildEncryptedStanza(messageId, sender.getUid(), sender.getSlot(), toRaw, type, parsed, parsed.encryptedContent());       // include iv + <delay stamp=now>

        if (!delivery.enqueueTo(toRaw, 1, sender.getUid(), messageId, "chat", stanza)) {
            //TODO: sendTemporaryError(sender, messageId);       // NO server-received: the client keeps it 'queued' and retries
            logger.info("TO BE RETRIED");
            return;
        }

        metrics.messageSent();
        // idempotent; if lost, client retries same id and gets it again
        if(parsed.isDeleted()) {
            // Deleted message stanza
            sendServerReceipt(sender,parsed.deletedMessageId());
        } else if(parsed.replaceId() != null) {
            // Edited message stanza
            sendServerReceipt(sender, parsed.replaceId());
        } else {
            // Normal message stanza
            sendServerReceipt(sender, messageId);
            if (!toSelf) notifyIfAway(toRaw, sender.getUid(), sender.getSlot(), messageId, parsed);
        }
    }

    /** What one of the sender's devices tells the others (settings, read chats, statuses...). Never goes to anybody else. */
    private static final String OWN_DEVICES = "device_sync";

    /** Hidden 1:1 types: handled silently by the app, never worth waking a phone for. */
    private static final java.util.Set<String> SILENT_TYPES = java.util.Set.of("status_key", "status_key_request", "poll_vote", "status_like", "note_sync", "live_location", "screen_policy", OWN_DEVICES);

    /**
     * Push for a new 1:1 message when the recipient can't get it live: no ready session, or a session
     * that hasn't acknowledged it within 15 s (a phone that lost its network without closing the
     * socket still looks connected until the keep-alive notices).
     */
    private void notifyIfAway(String toRaw, String fromUid, int fromSlot, String messageId, ParsedMessage parsed) {
        if (parsed.msgType() != null && SILENT_TYPES.contains(parsed.msgType())) return;
        PushNotificationService push = PushNotificationService.getInstance();
        if (push == null) return;
        String to = bareJid(toRaw);
        // "7041~…": encrypted by the sender's linked device 7041, not their main phone
        String content = fromSlot == 1 || parsed.encryptedContent() == null ? parsed.encryptedContent() : fromSlot + "~" + parsed.encryptedContent();
        if (!delivery.isReachable(to)) {
            push.sendMessageNotification(to, messageId, fromUid, parsed.msgType(), content);
            return;
        }
        scheduler.schedule(() -> {
            if (delivery.isQueued(to, messageId, "chat")) {
                logger.info("Message " + messageId + " not acknowledged by " + to + " after 15 s: pushing");
                push.sendMessageNotification(to, messageId, fromUid, parsed.msgType(), content);
            }
        }, 15, TimeUnit.SECONDS);
    }

    private void routeDeletedMessage(ParsedMessage p, Session sender, String toContactId, String messageId) {
        String stanza = String.format(
                "<message from='%s' to='%s' type='chat' id='%s'>" +
                        "<delete xmlns='urn:xmpp:delete:0' id='%s'/>" +
                        "</message>",
                escapeXml(sender.getContactId()),
                escapeXml(toContactId),
                messageId,
                p.deletedMessageId()
        );

        if(!delivery.enqueue(toContactId, sender.getUid(), messageId, "chat", stanza)) {
            logger.info("Deleted message to be retried");
            return;
        }
        delivery.enqueueOwn(sender.getUid(), sender.getSlot(), messageId, "chat", stanza);

        metrics.messageSent();
        sendServerReceipt(sender, messageId);
    }

    private void handleRetryMessage(ParsedMessage p, Session sender, String toContactId, String messageId) {
        // Only the device that encrypted it can send it again, and only the one asking needs it
        String xml = String.format("""
                    <message id='%s' from='%s' to='%s'>
                        <retry xmlns='urn:xmpp:e2ee:0' id='%s' dev='%d'/>
                    </message>
                    """, escapeXml(messageId), sender.getUid(), escapeXml(toContactId), escapeXml(p.retry()), sender.getSlot());
        int dev = p.retryDevice();
        if (dev > 1) {
            if (!delivery.linkedSlots(bareUid(toContactId)).contains(dev)) return;   // unlinked since
            delivery.enqueueTo(toContactId, dev, sender.getUid(), messageId, "chat", xml);
            return;
        }
        if (dev == 1) {
            delivery.enqueueTo(toContactId, 1, sender.getUid(), messageId, "chat", xml);
            return;
        }
        // An older app, which doesn't say
        if(!delivery.enqueue(toContactId, sender.getUid(), messageId, "chat", xml)) {
            logger.info("Retry message to be retried");
            return;
        }
        metrics.messageSent();
    }

    /**
     * Routes a delivery/read receipt back to the original sender.
     * Receipts should be stored in the database also
     */
    private void routeReceipt(ParsedMessage p, Session sender, String toRaw, String stanzaId) {
        if (p.receiptId() == null || p.receiptId().isBlank()) return;
        if (bareUid(toRaw).equals(sender.getUid())) {            // a note to self needs no receipt
            if (stanzaId != null && !stanzaId.isBlank()) sendServerReceipt(sender, stanzaId);
            return;
        }
        // To every device of the message's sender: each shows the same ticks, whichever of them sent it.
        String queueId = "rcpt:" + p.receiptType() + ":" + p.receiptId();
        // Deterministic ids: a resent receipt replaces the queued one, and the recipient sees the same id
        String xml = "<message id='" + escapeXml("rcpt-" + p.receiptType() + "-" + p.receiptId()) + "' from='" + escapeXml(sender.getUid())
                + "' to='" + escapeXml(toRaw) + "'><" + p.receiptType() + " xmlns='urn:xmpp:receipts' id='"
                + escapeXml(p.receiptId()) + "'/></message>";

        // Acknowledge only once it's durably queued: the client keeps the receipt in its outbox until
        // it gets server-received for its stanza id, and resends it after reconnecting otherwise.
        if (delivery.enqueue(toRaw, sender.getUid(), queueId, "receipt", xml)) {
            if (stanzaId != null && !stanzaId.isBlank()) sendServerReceipt(sender, stanzaId);
        } else {
            logger.warning("Couldn't queue " + p.receiptType() + " receipt; the client will resend it");
        }
    }

    /**
     * Routes a chat state notification (typing indicator).
     * Never stored - purely ephemeral.
     */
    private void routeChatState(ParsedMessage parsed,
                                Session sender,
                                String toContactId,
                                String type) {
        String stanza = String.format(
                "<message from='%s' to='%s' type='%s'>" +
                        "<%s xmlns='%s'/>" +
                    "</message>",
                escapeXml(sender.getContactId()),
                escapeXml(toContactId),
                escapeXml(type != null ? type : "chat"),
                parsed.chatState(),
                CHAT_NS
        );

        String to = bareUid(toContactId);
        if (to.equals(sender.getUid())) return;                  // a note to self: nobody is waiting to see it typed
        // Every device they're using. (Before: the most recent one, twice.)
        for (Session s : registry.readySessions(to)) if (s.isAuthenticated()) s.writeXML(stanza);
    }

    // =========================================================================
    // Stanza building
    // =========================================================================

    /**
     * Builds the full encrypted message stanza for routing/storage.
     * The server constructs this to add the 'from' attribute
     * (client only sets 'to', server adds 'from' for security).
     */
    private String buildEncryptedStanza(String messageId,
                                        String fromJid,
                                        int fromSlot,
                                        String toJid,
                                        String type,
                                        ParsedMessage parsed,
                                        String content) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(
                "<message id='%s' from='%s' to='%s' type='%s'>",
                escapeXml(messageId),
                escapeXml(fromJid),
                escapeXml(toJid),
                escapeXml(type != null ? type : "chat")
        ));

        // Encrypted payload
        sb.append(String.format(
                "<encrypted xmlns='%s' msg_type='%s' ",
                E2EE_NS,
                escapeXml(parsed.msgType())
        ));

        // Which of the sender's devices encrypted this. Absent means their main phone.
        if (fromSlot != 1) sb.append(" dev='").append(fromSlot).append("'");
        if (parsed.mimeType() != null) {
            sb.append(String.format(
                    " mime='%s'", escapeXml(parsed.mimeType())));
        }

        sb.append(">");
        sb.append(content);
        sb.append("</encrypted>");

        // Edited reference
        if(parsed.isEdited()) {
            sb.append(String.format("<replace xmlns='%s' id='%s'/>", MESSAGE_CORRECTION, parsed.replaceId()));
        }

        // Deleted reference
        if(parsed.isDeleted()) {
            sb.append(String.format("<delete xmlns='urn:xmpp:delete:0' id='%s'/>", parsed.deletedMessageId()));
        }
        // Reply reference
        if (parsed.replyToId() != null) {
            sb.append(String.format(
                    "<reply-to xmlns='%s' id='%s'/>",
                    E2EE_NS, escapeXml(parsed.replyToId())
            ));
        }

        // Request delivery receipt
        sb.append(String.format(
                "<request xmlns='%s'/>", RECEIPTS_NS));
        sb.append("</message>");
        return sb.toString();
    }

    // =========================================================================
    // Parsing
    // =========================================================================

    /**
     * Parses all relevant child elements from the <message> stanza.
     * <p>
     * The server reads ONLY routing/metadata attributes.
     * The encrypted ciphertext is read as an opaque string.
     */
    @SuppressWarnings("unused")
    private ParsedMessage parseMessageContent(XMLEventReader reader,
                                              String messageId) {
        String encryptedContent  = null;
        String iv                = null;
        String msgType           = "text";
        String mediaStorageKey   = null;
        String identityKey       = null;
        String mediaUrl          = null;
        String encryptedMetadata = null;
        String metaIv            = null;
        String mimeType          = null;
        long   fileSizeBytes     = 0;
        String replyToId         = null;
        String receiptType       = null;
        String receiptId         = null;
        String chatState         = null;
        String replaceId         = null;
        String deletedId         = null;
        boolean isCall           = false;
        String callAction        = null;
        String callReason        = null; // why a call is rejected
        String callKey           = null; // the media key, encrypted
        boolean hadVideo         = false; // a call that ends had video, maybe not from the start
        String roomName          = null;
        String callId            = null;
        long callDuration        = 0L;
        long startedAt           = 0L;
        String retry             = null;
        int retryDevice          = 0;       // which of the sender's devices encrypted it; 0 = not said
        java.util.List<DeviceCopy> copies = new java.util.ArrayList<>();

        try {
            int depth = 1;
            while (reader.hasNext() && depth > 0) {
                XMLEvent event = reader.nextEvent();

                if (event.isStartElement()) {
                    depth++;
                    StartElement child = event.asStartElement();
                    String name = child.getName().getLocalPart();
                    String ns   = child.getName().getNamespaceURI();
                    if (ns == null) ns = "";

                    // E2EE encrypted payload
                    if ("encrypted".equals(name) && E2EE_NS.equals(ns)) {
                        msgType         = getAttr(child, "msg_type");
                        mediaUrl        = getAttr(child, "media_url");
                        mimeType        = getAttr(child, "mime");
                        String size     = getAttr(child, "size");
                        identityKey     = getAttr(child, "identity_key");

                        encryptedContent = readText(reader);
                        depth--; // readText consumed the end element
                    }

                    // The same message for other devices
                    else if ("d".equals(name) && DEVICES_NS.equals(ns)) {
                        String u = getAttr(child, "u"), sl = getAttr(child, "s");
                        String text = readText(reader);
                        depth--; // readText consumed the end element
                        try { if (u != null && copies.size() < MAX_COPIES) copies.add(new DeviceCopy(u, Integer.parseInt(sl), text)); }
                        catch (NumberFormatException ignored) {}
                    }
                    // Encrypted metadata
                    else if ("meta".equals(name) && E2EE_NS.equals(ns)) {
                        metaIv           = getAttr(child, "iv");
                        encryptedMetadata = readText(reader);
                        depth--;
                    }

                    // Reply reference
                    else if ("reply-to".equals(name) && E2EE_NS.equals(ns)) {
                        replyToId = getAttr(child, "id");
                    }

                    // Delivery receipt
                    else if ("received".equals(name) && RECEIPTS_NS.equals(ns)) {
                        receiptType = "received";
                        receiptId   = getAttr(child, "id");
                    }

                    // Edited stanza
                    else if("replace".equals(name) && MESSAGE_CORRECTION.equals(ns)){
                        replaceId = getAttr(child, "id");
                    }

                    // Read receipt
                    else if ("displayed".equals(name) && RECEIPTS_NS.equals(ns)) {
                        receiptType = "displayed";
                        receiptId   = getAttr(child, "id");
                    }

                    // Deleted message
                    else if("delete".equals(name) && "urn:xmpp:delete:0".equals(ns)) {
                        deletedId = getAttr(child, "id");
                    }

                    // Chat state notifications
                    else if (CHAT_NS.equals(ns)) {
                        chatState = name; // composing|paused|active|inactive|gone
                    }

                    else if("invite".equals(name) && CALL_NS.equals(ns)) {
                        logger.info("Call namespace encountered: invite");
                        // The jingle child is empty here, the server populates it later on
                        callAction = "invite";
                        isCall = true;
                    }

                    else if("room-name".equals(name) && CALL_NS.equals(ns)) {
                        logger.info("Reading room-name");
                        roomName = readText(reader);
                        depth--;
                    }
                    else if("key".equals(name) && CALL_NS.equals(ns)) {
                        callKey = readText(reader);
                        depth--;
                    }
                    else if("call".equals(name)){
                        isCall = true;
                        callAction = getAttr(child, "action");
                        hadVideo = "true".equals(getAttr(child, "had-video"));   // not its media: apps have always sent "video" there
                        callId =getAttr(child, "sid");
                        // Informational only (the server times calls itself); never fail on them
                        try { callDuration = Long.parseLong(getAttr(child, "duration")); } catch (Exception ignored) {}
                        try { startedAt = Long.parseLong(getAttr(child, "started-at")); } catch (Exception ignored) {}
                    }

                    else if("sid".equals(name) && CALL_NS.equals(ns)) {
                        logger.info("Call namespace encountered: sid");
                        // The jingle child is empty here, the server populates it later on
                        callId = readText(reader);
                        depth--;
                    }

                    else if("accept".equals(name) && CALL_NS.equals(ns)) {
                        logger.info("Accept namespace encountered");
                        // The jingle child is empty here, the server populates it later on
                        callAction = "accept";
                        isCall = true;
                        if ("true".equals(getAttr(child, "e2ee"))) callReason = "e2ee";
                        if (getAttr(child, "sid") != null) callId = getAttr(child, "sid");
                    }

                    else if("reject".equals(name) && CALL_NS.equals(ns)) {
                        logger.info("Reject namespace encountered");
                        // The jingle child is empty here, the server populates it later on
                        callAction = "reject";
                        isCall = true;
                        callReason = getAttr(child, "reason");
                        if (getAttr(child, "sid") != null) callId = getAttr(child, "sid");
                    }

                    else if("ringing".equals(name) && CALL_NS.equals(ns)) {
                        logger.info("Ringing call namespace encountered");
                        // The jingle child is empty here, the server populates it later on
                        callAction = "ringing";
                        isCall = true;
                        if (getAttr(child, "sid") != null) callId = getAttr(child, "sid");
                    }
                    else if(("retract".equals(name) || "ended".equals(name)) && CALL_NS.equals(ns)) {
                        callAction = name;
                        isCall = true;
                        if (getAttr(child, "sid") != null) callId = getAttr(child, "sid");
                    }
                    else if("left".equals(name) && CALL_NS.equals(ns)) {
                        logger.info("Left call namespace encountered");
                        // The jingle child is empty here, the server populates it later on
                        callAction = "left";
                        isCall = true;
                        if (getAttr(child, "sid") != null) callId = getAttr(child, "sid");
                    } else if("retry".equals(name)) {
                        logger.info("KEY CHANGE OR MIM ATTACK");
                        retry = getAttr(child, "id");
                        try { retryDevice = Integer.parseInt(getAttr(child, "to_dev")); } catch (NumberFormatException ignored) {}
                    }
                }

                if (event.isEndElement()) {
                    depth--;
                }
            }
        } catch (XMLStreamException e) {
            logger.warning("Error parsing message: " + e.getMessage());
        }

        return new ParsedMessage(
                encryptedContent,  msgType,
                identityKey, mediaUrl,
                mimeType, replyToId,
                receiptType, receiptId, chatState,
                replaceId, deletedId, isCall, callAction,  roomName,
                callId, callDuration, startedAt, retry, retryDevice, copies, callReason, hadVideo, callKey
        );
    }

    // =========================================================================
    // Error responses
    // =========================================================================

    /**
     * Server receipt - confirms server received the message.
     * Sent even for offline  messages (confirms storage). when the receiver is offline
     */
    private void sendServerReceipt(Session sender, String messageId) {
        boolean sent = sender.writeXML(String.format(
                "<message id='%s' to='%s'>" +
                        "<server-received xmlns='%s' id='%s'/>" +
                    "</message>",
                UUID.randomUUID(),
                escapeXml(sender.getContactId()),
                SERVER_RECEIPT_NS,
                escapeXml(messageId)
        ));

        if(!sent){
            db.storeReceipt("server", sender.getContactId(), messageId, "server-received");
        }
    }


    @SuppressWarnings("unused")
    private void sendItemNotFoundError(Session sender,
                                       String messageId,
                                       String to) {
        sender.writeXML(String.format(
                "<message id='%s' type='error'>" +
                        "<error type='cancel'>" +
                        "<item-not-found " +
                        "xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/>" +
                        "</error></message>",
                escapeXml(messageId)
        ));
    }

    private void sendNotAcceptableError(Session sender, String messageId) {
        sender.writeXML(String.format(
                "<message id='%s' type='error'>" +
                        "<error type='modify'>" +
                        "<not-acceptable " +
                        "xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/>" +
                        "<text xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'>" +
                        "Messages must be end-to-end encrypted" +
                        "</text>" +
                        "</error></message>",
                escapeXml(messageId)
        ));
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private String readText(XMLEventReader reader) {
        StringBuilder sb = new StringBuilder();
        try {
            while (reader.hasNext()) {
                XMLEvent event = reader.peek();
                if (event.isCharacters()) {
                    reader.nextEvent();
                    sb.append(event.asCharacters().getData());
                } else break;
            }
            // Consume end element
            if (reader.hasNext() && reader.peek().isEndElement()) {
                reader.nextEvent();
            }
        } catch (XMLStreamException ignored) {}
        return sb.toString().trim();
    }

    private String bareJid(String jid) {
        if (jid == null) return null;
        int slash = jid.indexOf('/');
        return slash == -1 ? jid : jid.substring(0, slash);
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
        return s.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("'", "&apos;");
    }

    private boolean isInActiveCall(String userId) {
        return activeCalls.values().stream().anyMatch(state ->
                state.callerId().equals(userId)
                        || state.calleeId().equals(userId));
    }

    // =========================================================================
    // Inner type
    // =========================================================================

    /** The message encrypted for one more device: a linked one of the recipient's, or another of the sender's. */
    private record DeviceCopy(String user, int slot, String content) {}
    private static final String DEVICES_NS = "urn:omnyrex:devices:0";
    private static final int MAX_COPIES = 16;

    private record ParsedMessage(
            String encryptedContent,
            String msgType,
            String identityKey,
            String mediaUrl,
            String mimeType,
            String replyToId,
            String receiptType,
            String receiptId,
            String chatState,
            String replaceId,
            String deletedMessageId,
            boolean isCallType,
            String callAction,
            String roomName,
            String callId,
            long callDuration,
            long startedAt,
            String retry,
            int retryDevice,
            java.util.List<DeviceCopy> copies,
            String callReason,
            boolean hadVideo,
            String callKey
    ) {
        boolean isReceiptOnly() {
            return receiptType != null
                    && encryptedContent == null
                    && chatState == null;
        }

        boolean isChatStateOnly() {
            return chatState != null
                    && encryptedContent == null
                    && receiptType == null;
        }

        boolean isRetry(){
            return retry != null && encryptedContent == null && receiptType == null;
        }

        boolean isEdited() {
            return replaceId != null && chatState == null;
        }

        boolean isDeleted()     { return deletedMessageId != null && chatState == null; }
    }


    private record CallState(
            String callId,
            String callerId,
            String callerJid,
            String calleeId,
            String calleeJid,
            String callType,
            long startedAt,
            String state
    ) {
        CallState(String callId, String callerId, String callerJid,
                  String calleeId, String calleeJid,
                  String callType, long startedAt) {
            this(callId, callerId, callerJid, calleeId, calleeJid,
                    callType, startedAt, "ringing");
        }
        CallState withMedia(String media) {
            return new CallState(callId, callerId, callerJid,
                    calleeId, calleeJid, media, startedAt, state);
        }
        CallState withState(String newState) {
            return new CallState(callId, callerId, callerJid,
                    calleeId, calleeJid, callType, startedAt, newState);
        }
    }

    private static String bareUid(String jid) { int at = jid.indexOf('@'); return at < 0 ? jid : jid.substring(0, at); }
}
