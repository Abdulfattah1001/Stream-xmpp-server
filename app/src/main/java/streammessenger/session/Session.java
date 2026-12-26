package streammessenger.session;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.logging.Logger;

import streammessenger.exception.StreamException;
import streammessenger.muc.GroupState;
import streammessenger.muc.SessionGroupState;
import streammessenger.xep.sm.AckResult;
import streammessenger.xep.sm.StreamManagementState;
import streammessenger.xep.sm.UnackedStanza;


/*
 * @author abdulfattah
 * For the context such as not to forget, @abdulfattah too dey forget,
 * the uid -> session_id and not user_id
 * contactId is unique among users but can be change so, it
 * is not used for a mode of permanent identifier, instead
 * a server generated is used for that job
 *
 * Fields and what they mean:
 * ┌──────────────────────────────────────────────────────--┐
 * │ uid         │ "a3f2b1c4..." - random, from connection  │
 * │             │  time. Never changes. Used as map key.   │
 * ├──────────────────────────────────────────────────────--┤
 * │ contactId   │ "alice@domain.com" - set AFTER auth  │
 * │             │  This is the user's identity             │
 * ├──────────────────────────────────────────────────────--┤
 * │ resource    │ "mobile" or "desktop" - set after bind   │
 * │             │  One user can have multiple resources    │
 * ├──────────────────────────────────────────────────────--┤
 * │ jid         │ "alice@domain.com/mobile"            │
 * │             │  Full JID = contactId + "/" + resource   │
 * ├──────────────────────────────────────────────────────--┤
 * │ state       │ INITIAL → STREAM_OPENED →                │
 * │             │ STARTTLS_NEGOTIATED → AUTHENTICATING →   │
 * │             │ AUTHENTICATED → CLOSED                   │
 * ├──────────────────────────────────────────────────────--┤
 * │ lastActivity│ System.currentTimeMillis() - updated     │
 * │             │  every time client sends anything        │
 * │             │  Reaper uses this to detect idle         │
 * └──────────────────────────────────────────────────────--┘
 */

/**
 * @author abdulfattah
 * <p>
 * <p>
 * Represents a single client connection and ALL its associated state.
 * <p>
 * Thread safety model:
 *  - AtomicReference for session state (frequent reads, rare writes)
 *  - AtomicLong for lastActivity (written on every stanza, read by reaper)
 *  - ReentrantLock (writeLock) for socket output (prevent XML interleaving)
 *  - volatile for sslSocket, contactId, resource, jid (written once after init)
 *  - StreamManagementState has its own internal locking
 */
public class Session {

    private static final Logger logger = Logger.getLogger(Session.class.getName());

    private volatile String userId, tokenHash;
    private volatile boolean gracefulClose, asyncWriter;
    private volatile long writeStartedAt;                       // 0 = idle
    private volatile Map<String, Long> resumedGroupFloor = Map.of();
    private volatile boolean clientActive = true;               // CHANGED: true until <inactive/>
    private static final long WRITE_STALL_MS = 10_000;
    private static final int  OUTBOX_CAP = 4000;
    private record Outbound(String xml, boolean track, long dbSeq, String groupId, long gseq) {}
    private static final Outbound CLOSE = new Outbound(null, false, 0, null, 0);
    private final BlockingQueue<Outbound> outbox = new LinkedBlockingQueue<>(OUTBOX_CAP);

    private volatile boolean ready;                    // bound + SM enabled/resumed
    private volatile boolean everAuthenticated;
    private final AtomicBoolean activated = new AtomicBoolean();
    private volatile List<UnackedStanza> pendingRetransmit = List.of();
    private volatile Consumer<Session> activationHook = s -> {};
    private volatile long awaitingAckSince = 0;        // 0 = not waiting
    private static final long ACK_TIMEOUT_MS = 20_000;

    private volatile ConcurrentHashMap<String, SessionGroupState> groupStates = new ConcurrentHashMap<>();
    // -------------------------------------------------------------------------
    // Immutable identity - set at construction, never change
    // -------------------------------------------------------------------------
    private final String sessionId;
    private final Socket socket;

    // -------------------------------------------------------------------------
    // Mutable connection state
    // -------------------------------------------------------------------------
    private final AtomicReference<SessionState> state =
            new AtomicReference<>(SessionState.INITIAL);

    private final AtomicLong lastActivity =
            new AtomicLong(System.currentTimeMillis());

    // Written once during TLS upgrade, read many times after
    private volatile SSLSocket sslSocket;

    private boolean isProxyTls = false;

    // Written once during authentication, read many times after
    private volatile String contactId; // user@domain
    private volatile String resource;
    private volatile String jid; // full JID: user@domain/resource


    // Device ID (from device registry) - set after resource binding
    private volatile String deviceId;
    private final ScheduledExecutorService scheduler;
    private ScheduledFuture<?> ackTaskHandle;

    private volatile boolean indexed = true;
    private volatile Set<String> indexedContacts = Set.of();

    // -------------------------------------------------------------------------
    // Stream Management (XEP-0198) state - null if SM not enabled
    // -------------------------------------------------------------------------
    private volatile StreamManagementState smState;

    // -------------------------------------------------------------------------
    // Write serialization
    // Ensures XML stanzas are never interleaved on the wire
    // -------------------------------------------------------------------------
    private final ReentrantLock writeLock = new ReentrantLock();

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    public Session(Socket socket, String sessionId, ScheduledExecutorService scheduledExecutorService) {
        if (socket == null) throw new IllegalArgumentException("Socket cannot be null");
        if (sessionId == null || sessionId.isBlank()) throw new IllegalArgumentException("sessionId cannot be null/empty");
        this.socket = socket;
        this.sessionId = sessionId;
        this.scheduler = scheduledExecutorService;
    }


    public String getDeviceId() { return deviceId; }

    /** The Signal device this connection belongs to: 1 = the main phone, anything else a linked device. */
    private volatile int slot = 1;
    /** Hash of the login token, to notice when the login is revoked. */
    public int getSlot() { return slot; }
    public String getTokenHash() { return tokenHash; }
    public void setLogin(String tokenHash, int slot) { this.tokenHash = tokenHash; this.slot = slot; }


    /**
     * Gets the user uid in the format [u_61bid] from the jid
     * @return the uid of the user
     */
    public String getUid() {
        return this.getJid().split("@")[0];
    }

    public void setDeviceId(String deviceId) {
        this.deviceId = deviceId;
    }

    public boolean isReady() { return ready && state.get() == SessionState.AUTHENTICATED; }

    public void setSessionState(SessionState ns) {
        SessionState old = state.getAndSet(ns);
        if (ns == SessionState.AUTHENTICATED) everAuthenticated = true;
        logger.fine("Session uid=" + sessionId + " state: " + old + " → " + ns);
    }

    // =========================================================================
    // XML Write Operations
    // ALL output to the client goes through writeXML()
    // =========================================================================

    public void setClientActive(boolean active) { this.clientActive = active; }
    public boolean isClientActive() { return clientActive; }

    /**
     * Contacts were told this session is online. A phone woken by a push connects with <inactive/> first (app not on
     * screen): it fetches messages without ever showing as online, and its coming and going doesn't move last seen.
     */
    private volatile boolean announced;
    public boolean isAnnounced() { return announced; }
    public void setAnnounced(boolean a) { this.announced = a; }

    /** Identifies traffic that can be safely dropped while the client is backgrounded */
    private static boolean deferrable(String xml) {
        return xml.startsWith("<presence")
                || xml.contains("http://jabber.org/protocol/chatstates");
    }


    public void setReady(boolean r) {
        this.ready = r;
        if (r) startWriter();
    }
    private synchronized void startWriter() {
        if (asyncWriter) return;
        asyncWriter = true;                       // all writes after this point are queued
        Thread.ofVirtual().name("writer-" + sessionId).start(this::writerLoop);
    }


    /** durable stanza: tracked in SM with its DB seq. */

    public boolean writeDurable(String xml, long dbSeq)        { return enqueue(xml, true, dbSeq, null, 0); }
    /**
     * Writes raw XML to the client.
     * <p>
     * Chooses SSL socket if TLS has been negotiated, plain socket otherwise.
     * Acquires the write lock to prevent concurrent writes from interleaving XML.
     * <p>
     * If Stream Management is enabled, the stanza is added to the unacked queue
     * before being sent so it can be retransmitted on session resumption.
     *
     * @param xml The complete XML string to send
     * @return true if written successfully, false if the socket is broken
     */
    public boolean writeXML(String xml)                        { return enqueue(xml, true, 0, null, 0); }
    public boolean writeRaw(String xml)                        { return enqueue(xml, false, 0, null, 0); }
    public boolean writeGroup(String xml, String groupId, long gseq) { return enqueue(xml, true, 0, groupId, gseq); }


    public void setUid(String uid) {
        jid = uid;
    }

    /** Tracking happens here, under the lock, at dequeue time: wire order == SM seq order. */
    private boolean writeNow(Outbound o, boolean flush) {
        writeLock.lock();
        try {
            OutputStream os = resolveOutputStream();
            if (os == null) return false;
            if (o.track() && smState != null && smState.isEnabled() && isStanza(o.xml())
                    && !smState.trackOutbound(o.xml(), o.dbSeq(), o.groupId(), o.gseq())) {
                return false;                                  // durable overflow: SM state tainted, drop the session
            }
            os.write(o.xml().getBytes(StandardCharsets.UTF_8));
            if (flush) os.flush();
            return true;
        } catch (IOException e) {
            return false;
        } finally { writeLock.unlock(); }
    }

    private void writerLoop() {
        try {
            while (!isClosed()) {
                Outbound o = outbox.poll(1, TimeUnit.SECONDS);
                if (o == null) continue;
                if (o == CLOSE) { closeQuietly(); return; }
                writeStartedAt = System.nanoTime();
                boolean ok = writeNow(o, outbox.isEmpty());    // flush only when the burst ends
                writeStartedAt = 0;
                if (!ok) { closeQuietly(); return; }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            closeQuietly();
        }
    }

    public int  outboxDepth()   { return outbox.size(); }
    public int  unackedCount()  { return smState == null ? 0 : smState.getUnackedCount(); }
    public int  inFlightDurable() { return smState == null ? 0 : smState.getDurableUnackedCount(); }

    /**
     * Processes a client acknowledgment (<a h='N'/>).
     * Removes all stanzas up to sequence number N from the unacked queue.
     *
     * @param h The number of stanzas the client has processed
     */
    public AckResult processAck(long h) { return smState == null ? AckResult.EMPTY : smState.processClientAck(h); }

    private boolean enqueue(String xml, boolean track, long dbSeq, String groupId, long gseq) {
        if (isClosed()) return false;
        if (track && dbSeq == 0 && groupId == null && !clientActive && deferrable(xml)) return true;
        Outbound o = new Outbound(xml, track, dbSeq, groupId, gseq);
        if (!asyncWriter) {                                    // pre-READY (STARTTLS, SASL, <enabled/>): must be synchronous
            boolean ok = writeNow(o, true);
            if (!ok) closeQuietly();
            return ok;
        }
        if (outbox.offer(o)) return true;
        logger.warning("outbox full, dropping session " + sessionId);
        closeQuietly();                                        // durable state is in the DB; reconnect re-syncs
        return false;
    }

    /** Any inbound element proves the peer is alive. */
    public void markInbound() { awaitingAckSince = 0; lastActivity.set(System.currentTimeMillis()); }

    /** Called on every inbound element after READY. Retransmit first (keeps seq numbering), then pump. */
    public void onClientActive() {
        if (!ready || !activated.compareAndSet(false, true)) return;
        // Written to a connection that was already dead: they arrive only now, and say when they were sent
        long now = System.currentTimeMillis();
        for (UnackedStanza u : pendingRetransmit) writeRaw(u.resend(now));
        pendingRetransmit = List.of();
        activationHook.accept(this);
    }


    public void setActivationHook(Consumer<Session> activationHook) {
        this.activationHook = activationHook;
    }


    public void setPendingRetransmit(List<UnackedStanza> list) {
        this.pendingRetransmit = list;
        Map<String, Long> floor = new HashMap<>();
        for (UnackedStanza u : list) if (u.groupId() != null) floor.merge(u.groupId(), u.gseq(), Math::max);
        this.resumedGroupFloor = floor;                        // group pump must not resend what retransmit already covers
    }
    public Map<String, Long> resumedGroupFloor() { return resumedGroupFloor; }

    /**
     * Writes a well-formed XMPP stream error element.
     * RFC 6120 §4.9
     */
    public boolean writeStreamError(StreamException.Condition condition, String text) {
        String xml = buildStreamError(condition, text);
        return writeXML(xml);
    }

    public void invalidate(String uid, long version, long seq) {
        writeXML(String.format(
                """
                <message id='%s'>
                  <profile-invalidate xmlns="urn:xmpp:profile-sync:1">
                    <item user='%s' version="%d" seq='%d'/>
                  </profile-invalidate>
                </message>""", UUID.randomUUID().toString(), uid, version, seq
        ));
    }

    /**
     * Closes the stream gracefully - sends closing tag first so client knows
     * this is an intentional disconnect, not a crash.
     */
    public void closeGracefully() {
        boolean transitioned =
                state.compareAndSet(SessionState.AUTHENTICATED, SessionState.CLOSING) ||
                        state.compareAndSet(SessionState.STREAM_OPENED, SessionState.CLOSING) ||
                        state.compareAndSet(SessionState.STARTTLS_NEGOTIATED, SessionState.CLOSING);

        if (transitioned) {
            logger.info("Closing gracefully");
            writeXML("</stream:stream>");
        }
        closeQuietly();
    }

    /**
     * Closes all sockets without sending any XML.
     * Safe to call multiple times - idempotent.
     * Used in error paths and as the final step of closeGracefully().
     */
    public void closeQuietly() {
        if (ackTaskHandle != null) {
            ackTaskHandle.cancel(false);
        }
        state.set(SessionState.CLOSED);
        closeSilently(sslSocket);
        closeSilently(socket);
    }

    // ---------- group state ----------
    public SessionGroupState groupState(String g)                        { return groupStates.get(g); }
    public SessionGroupState putGroupStateIfAbsent(String g, SessionGroupState s) { return groupStates.putIfAbsent(g, s); }
    public void dropGroupState(String g)                                 { groupStates.remove(g); }
    public Collection<String> groupIds() { return groupStates.keySet(); }

    // =========================================================================
    // Stream Management (XEP-0198)
    // =========================================================================

    /**
     * Enables Stream Management for this session.
     * <p>
     * Called by StreamManagementHandler after the client sends <enable/>.
     * Creates a new StreamManagementState and attaches it to this session.
     *
     * @param smId      The SM session ID (for resumption)
     * @param resumable Whether this session supports resumption after disconnect
     */
    public void enableStreamManagement(String smId, boolean resumable) {
        this.smState = new StreamManagementState(smId, resumable);
        startStreamManagement();
        logger.info("Stream management enabled sessionId=" + sessionId
                + " smId=" + smId + " resumable=" + resumable);
    }

    /**
     * Returns true if Stream Management has been enabled for this session.
     */
    public boolean hasStreamManagement() {
        return smState != null && smState.isEnabled();
    }

    /**
     * Returns the Stream Management state, or null if SM is not enabled.
     */
    public StreamManagementState getSmState() {
        return smState;
    }


    /**
     * Records that the server has received one more stanza from the client.
     * Used to build the h value in <a/> responses.
     */
    public void incrementInboundCount() {
        if (smState != null) {
            smState.incrementInbound();
        }
    }

    private void startStreamManagement() {
        this.ackTaskHandle = scheduler.scheduleAtFixedRate(
                this::checkAckRequirement,
                30, 30, TimeUnit.SECONDS
        );
    }

    public void setIndexedContacts(Set<String> ids) {
        this.indexed = true;
        this.indexedContacts = ids;
    }

    public boolean isIndexed() { return indexed; }
    /*private void checkAckRequirement() {
        long current = System.currentTimeMillis();
        // Only send <r/> if they've been idle AND we actually have stanzas to ack
        /*if ((current - lastActivity.get() >= 15000) && smState.getUnackedCount() > 0) {
            writeXML("<r xmlns='urn:xmpp:sm:3'/>");
            logger.info("Sent <r/>");
        }
        writeXML("<r xmlns='urn:xmpp:sm:3'/>");
        logger.info("sent <r/>");
    }*/

    /** Replaces old checkAckRequirement – this is the half-open-socket detector. */
//    private void checkAckRequirement() {
//        if (isClosed()) return;
//        long now = System.currentTimeMillis();
//        if (awaitingAckSince != 0) {
//            if (now - awaitingAckSince > ACK_TIMEOUT_MS) {
//                logger.warning("No reply to <r/> for " + (now - awaitingAckSince) + "ms, dropping " + sessionId);
//                closeQuietly();                       // -> cleanup -> SM limbo / requeue
//            }
//            return;
//        }
//        if (write("<r xmlns='urn:xmpp:sm:3'/>", false, 0)) {
//            logger.info("<r> sent ....");
//            awaitingAckSince = now;
//        } else {
//            closeQuietly();
//        }
//    }


    private void checkAckRequirement() {
        if (isClosed()) return;
        long now = System.currentTimeMillis();
        long ws = writeStartedAt;
        if (ws != 0 && System.nanoTime() - ws > WRITE_STALL_MS * 1_000_000L) {
            logger.warning("write stalled, dropping " + sessionId); closeQuietly(); return;
        }
        if (awaitingAckSince != 0) {
            if (now - awaitingAckSince > ACK_TIMEOUT_MS) { logger.warning("no reply to <r/>, dropping " + sessionId); closeQuietly(); }
            return;
        }
        if (enqueue("<r xmlns='urn:xmpp:sm:3'/>", false, 0, null, 0)) awaitingAckSince = now;
    }
    /**
     * Returns the number of stanzas received from the client since SM was enabled.
     * Sent back to client in <a h='N'/> responses.
     */
    public long getInboundCount() {
        return smState != null ? smState.getInboundCount() : 0;
    }

    // =========================================================================
    // State management
    // =========================================================================

    public SessionState getSessionState() {
        return state.get();
    }



    /**
     * Atomic compare-and-set for state transitions.
     * Use this when the transition should only happen from a specific state
     * to prevent race conditions.
     */
    public boolean compareAndSetState(SessionState expected, SessionState update) {
        return state.compareAndSet(expected, update);
    }

    public boolean isAuthenticated() {
        return state.get() == SessionState.AUTHENTICATED;
    }

    public boolean isClosed() {
        return state.get() == SessionState.CLOSED;
    }

    // =========================================================================
    // Activity tracking
    // =========================================================================

    /**
     * Updates the last activity timestamp to now.
     * Called on every inbound stanza and every successful write.
     * The session reaper uses this to detect idle sessions.
     */
    public void touchActivity() {
        lastActivity.set(System.currentTimeMillis());
    }

    public long getLastActivity() {
        return lastActivity.get();
    }

    // =========================================================================
    // Getters and setters
    // =========================================================================

    public String getSessionId() { return sessionId; }

    public Socket getSocket() { return socket; }

    // Real client IP. Behind a TLS-terminating reverse proxy the socket peer is the
    // proxy (loopback), so the true client address is supplied out-of-band via the
    // PROXY protocol header and stored here. Null until resolved.
    private volatile String realRemoteIp;

    public void setRemoteIp(String ip) { this.realRemoteIp = ip; }

    /**
     * The address to use for rate limiting, lockout, blocklisting and logging:
     * the PROXY-protocol client IP when known, otherwise the socket peer.
     */
    public String clientIp() {
        String ip = realRemoteIp;
        if (ip != null && !ip.isBlank()) return ip;
        return socket != null && socket.getInetAddress() != null
                ? socket.getInetAddress().getHostAddress()
                : "unknown";
    }

    public SSLSocket getSSLSocket() { return sslSocket; }

    public void setProxyTls(boolean proxyTls) {
        this.isProxyTls = proxyTls;
    }

    /**
     * Returns true if TLS is active either via local SSLSocket or upstream Nginx Proxy.
     */
    public boolean isSecure() {
        return isProxyTls || (sslSocket != null && !sslSocket.isClosed());
    }

    public void setSSlSocket(SSLSocket sslSocket) {
        this.sslSocket = sslSocket;
    }

    /**
     * Gets the user contactId
     * @return The user contactId in the format uid@domain
     */
    public String getContactId() { return contactId; }

    public void setContactId(String contactId) {
        this.contactId = contactId;
    }

    public String getResource() { return resource; }

    /**
     * Sets the resource and rebuilds the full JID.
     * Called during resource binding (after authentication).
     */
    public void setResource(String resource) {
        this.resource = resource;
        if (contactId != null) {
            this.jid = contactId + (resource != null ? "/" + resource : "");
        }
    }

    public String getJid() {
        return jid != null ? jid : contactId;
    }

    // =========================================================================
    // Private helpers
    // =========================================================================

    /**
     * Returns the correct OutputStream based on TLS state.
     * After STARTTLS: SSLSocket output.
     * Before STARTTLS: plain socket output.
     */
    private OutputStream resolveOutputStream() {
        try {
            if (sslSocket != null && !sslSocket.isClosed()) {
                return sslSocket.getOutputStream();
            }
            if (socket != null && !socket.isClosed()) {
                return socket.getOutputStream();
            }
        } catch (IOException e) {
            logger.warning("Cannot resolve OutputStream sessionId=" + sessionId + ": " + e.getMessage());
        }
        return null;
    }

    private String buildStreamError(StreamException.Condition condition, String text) {
        StringBuilder sb = new StringBuilder();
        sb.append("<stream:error>");
        sb.append("<").append(condition.getXmlValue())
                .append(" xmlns='urn:ietf:params:xml:ns:xmpp-streams'/>");
        if (text != null && !text.isBlank()) {
            sb.append("<text xmlns='urn:ietf:params:xml:ns:xmpp-streams'>")
                    .append(escapeXml(text))
                    .append("</text>");
        }
        sb.append("</stream:error>");
        return sb.toString();
    }

    /**
     * Determines if an XML string represents a stanza (message/presence/iq)
     * vs a stream-level control frame (sm ack, features, etc.)
     * Only stanzas are tracked by Stream Management.
     */
    private boolean isStanza(String xml) {
        String trimmed = xml.stripLeading();
        return trimmed.startsWith("<message") ||
                trimmed.startsWith("<presence") ||
                trimmed.startsWith("<iq");
    }

    private String escapeXml(String input) {
        if (input == null) return "";
        return input.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("'", "&apos;")
                .replace("\"", "&quot;");
    }

    private void closeSilently(java.io.Closeable resource) {
        if (resource != null) {
            try { resource.close(); } catch (IOException ignored) {}
        }
    }

    @Override
    public String toString() {
        return String.format("Session{sessionId=%s, jid=%s, state=%s, sm=%s}",
                sessionId, jid, state.get(), smState != null ? "enabled" : "disabled");
    }


    /**
     * Restores a previously saved SM state during session resumption.
     * <p>
     * Unlike enableStreamManagement() which creates a NEW state,
     * this method CONTINUES an existing state - preserving the
     * sequence numbers, unacked queue, and inbound count.
     * <p>
     * The critical difference:
     *   enableStreamManagement()           → new state, seq starts at 0
     *   enableStreamManagementWithState()  → existing state, seq continues
     *<p>
     * This is what makes resumption work:
     *   Old session: outboundSeq=10, inboundCount=7, unacked=[8,9,10]
     *   Client disconnects having received up to seq=7
     *   Client reconnects: sends <resume h='7'/>
     *   Server: processClientAck(7) → removes seqNums ≤ 7
     *           unacked now = [8, 9, 10]
     *   enableStreamManagementWithState(existingState)
     *   Retransmits 8, 9, 10 → client receives what it missed
     *
     * @param existingState The SM state retrieved from smStateStore
     */
    public void enableStreamManagementWithState(
            StreamManagementState existingState) {
        this.smState = existingState;
        logger.info(String.format(
                "SM state restored: sessionId=%s smId=%s " +
                        "outSeq=%d inCount=%d unacked=%d",
                sessionId,
                existingState.getSmId(),
                existingState.getOutboundSeq(),
                existingState.getInboundCount(),
                existingState.getUnackedCount()
        ));

        startStreamManagement();
    }
}