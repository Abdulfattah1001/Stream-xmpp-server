package streammessenger.connection;


import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLEventReader;
import javax.xml.stream.XMLStreamException;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.logging.Logger;

import streammessenger.exception.StartTLSException;
import streammessenger.exception.StreamException;
import streammessenger.metrics.ServerMetrics;
import streammessenger.session.Session;
import streammessenger.session.SessionRegistry;
import streammessenger.session.SessionState;
import streammessenger.stream.XMPPStreamProcessor;

/**
 * Manages the full lifecycle of one client connection.
 * <p>
 * Flow:
 *  1. Plain TCP socket accepted
 *  2. Plain XMPP stream opened, STARTTLS feature advertised
 *  3. Client requests STARTTLS -> send <proceed/> -> upgrade socket to TLS
 *  4. Client reopens XMPP stream over TLS
 *  5. Server advertises SASL PLAIN
 *  6. Client authenticates
 *  7. Stanza exchange until disconnect or timeout
 * <p>
 * One instance per connection. Not shared across threads.
 */
public final class ConnectionHandler implements Runnable {

    private static final Logger logger = Logger.getLogger(ConnectionHandler.class.getName());

    private final Socket socket;
    private final String sessionId;
    private final TLSUpgrader tlsUpgrader;
    private final XMPPStreamProcessor streamProcessor;
    private final SessionRegistry registry;
    private final ServerMetrics metrics;
    private final ScheduledExecutorService scheduler;
    private final streammessenger.security.hardening.ConnectionGuard connectionGuard;
    private final boolean proxyProtocolEnabled;
    private final streammessenger.security.hardening.CidrMatcher trustedProxies;

    public ConnectionHandler(
            Socket socket,
            String sessionId,
            TLSUpgrader tlsUpgrader,
            XMPPStreamProcessor streamProcessor,
            SessionRegistry registry,
            ServerMetrics metrics, ScheduledExecutorService scheduledExecutorService,
            streammessenger.security.hardening.ConnectionGuard connectionGuard,
            boolean proxyProtocolEnabled,
            streammessenger.security.hardening.CidrMatcher trustedProxies) {
        this.socket = socket;
        this.sessionId = sessionId;
        this.tlsUpgrader = tlsUpgrader;
        this.streamProcessor = streamProcessor;
        this.registry = registry;
        this.metrics = metrics;
        this.scheduler = scheduledExecutorService;
        this.connectionGuard = connectionGuard;
        this.proxyProtocolEnabled = proxyProtocolEnabled;
        this.trustedProxies = trustedProxies;
    }

    @Override
    public void run() {
        Session session = new Session(socket, sessionId, scheduler);
        registry.register(session);
        metrics.connectionAccepted();

        logger.info("Connection accepted sessionId=" + session
                + " from=" + socket.getInetAddress().getHostAddress());

        try {
            runConnectionLifecycle(session);
        } catch (Exception e) {
            // Top-level safety net - should never reach here in normal operation
            logger.warning("Unhandled exception in connection sessionId=" + sessionId
                    + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            cleanup(session);
        }
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    /**
     * Drives the full connection state machine.
     */
    private void runConnectionLifecycle(Session session) {
        // A connection is "proxied" (TLS already terminated upstream) when its peer is a
        // trusted proxy. The trust list defaults to loopback but is configurable, so the
        // proxy may live on another host (FINDINGS #4).
        boolean isProxyTls = trustedProxies != null
                && trustedProxies.matches(socket.getInetAddress());

        if (isProxyTls) {
            // The real client IP is NOT the proxy's. If PROXY protocol is enabled, read
            // it from the front of the connection (trusted source only) and record it for
            // rate limiting, lockout, blocklisting and logging. Fail closed on a bad or
            // missing header, since we required it.
            if (proxyProtocolEnabled) {
                try {
                    ProxyProtocolHeader hdr = ProxyProtocolHeader.read(resolveInputStream(session));
                    if (hdr.clientIp() != null) {
                        session.setRemoteIp(hdr.clientIp());
                    }
                    logger.info("PROXY header parsed sessionId=" + sessionId
                            + " clientIp=" + session.clientIp());
                } catch (Exception e) {
                    logger.warning("Rejecting proxied connection without valid PROXY header sessionId="
                            + sessionId + ": " + e.getMessage());
                    metrics.connectionRejected();
                    return; // finally{} in run() cleans up
                }
            }

            // Option A: Nginx already terminated TLS at the edge!
            // Move directly to STARTTLS_NEGOTIATED so SASL features are advertised immediately.
            session.setSessionState(SessionState.STARTTLS_NEGOTIATED);
            session.setProxyTls(true);
            try {
                processStream(session);
            } catch (StartTLSException nested) {
                logger.warning("Unexpected STARTTLS from proxy connection sessionId=" + sessionId);
                session.writeStreamError(
                        StreamException.Condition.POLICY_VIOLATION,
                        "TLS already terminated by proxy"
                );
            }
        } else {
            // Fallback: Direct connection on 5222 requires standard in-band STARTTLS
            try {
                // Phase 1: Plain stream - expect STARTTLS
                session.setSessionState(SessionState.STREAM_OPENED);
                processStream(session);

            } catch (StartTLSException e) {
                // Phase 2: TLS upgrade
                SSLSocket sslSocket = performTLSUpgrade(session);
                if (sslSocket == null) return;

                // Phase 3: TLS stream - expect SASL auth then stanza exchange
                try {
                    processStream(session);
                } catch (StartTLSException nested) {
                    logger.warning("Nested STARTTLS attempt sessionId=" + sessionId);
                    session.writeStreamError(
                            StreamException.Condition.POLICY_VIOLATION,
                            "STARTTLS already negotiated"
                    );
                }
            }
        }
    }

    /**
     * Runs one complete XML stream from open to close.
     * Returns normally on clean close, throws StartTLSException on STARTTLS request.
     */
    private void processStream(Session session) throws StartTLSException {
        InputStream inputStream = resolveInputStream(session);
        if (inputStream == null) return;

        XMLInputFactory factory = buildSecureXMLFactory();
        XMLEventReader reader = null;

        try {
            reader = factory.createXMLEventReader(inputStream);
            streamProcessor.process(reader, session);

        } catch (StartTLSException e) {
            throw e; // Propagate intentionally to be handled outside with the custom STARTTLSException handler

        } catch (SocketTimeoutException e) {
            logger.info("Socket timeout for sessionId=" + sessionId + " (client idle). Closing.");
            session.writeStreamError(
                StreamException.Condition.CONNECTION_TIMEOUT, "Idle timeout"
            );

        } catch (XMLStreamException e) {

            Throwable cause = e.getCause();

            // 1. Detect Woodstox IO Wrappers and actual Socket Timeouts
            if (cause instanceof java.net.SocketTimeoutException ||
                    cause instanceof java.io.IOException ||
                    e.getClass().getSimpleName().equals("WstxIOException") ||
                    (e.getMessage() != null && e.getMessage().contains("Read timed out"))) {

                logger.info("Socket timeout/IO failure for sessionId=" + sessionId
                        + " state=" + session.getSessionState()
                        + " (client idle or dropped). Closing gracefully. cause="
                        + (cause != null ? cause : e));
                // Do NOT write a stream error. The network connection is dead or dying.
                // Just let the finally block clean up the session.

            } else {
                // 2. This is a true XML syntax error (e.g., actual malformed tags)
                logger.warning("XML parse error sessionId=" + sessionId + ": " + e.getMessage());
                session.writeStreamError(
                        StreamException.Condition.NOT_WELL_FORMED,
                        "XML parse error"
                );
            }

        } catch (IOException e) {
            // Client disconnected - not an error, just clean up
            logger.info("Client disconnected sessionId=" + sessionId + ": " + e.getMessage());

        } catch (Exception e) {
            logger.warning("Stream processing error sessionId=" + sessionId
                    + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
            session.writeStreamError(
                StreamException.Condition.INTERNAL_SERVER_ERROR,
                null
            );
        } finally {
            closeReader(reader);
        }
    }

    /**
     * Performs the TLS upgrade after <proceed/> has been sent.
     *
     * @return The new SSLSocket, or null if upgrade failed
     */
    private SSLSocket performTLSUpgrade(Session session) {
        try {
            SSLSocket sslSocket = tlsUpgrader.upgrade(socket);
            session.setSSlSocket(sslSocket);
            session.setSessionState(SessionState.STARTTLS_NEGOTIATED);
            metrics.tlsSuccess();
            logger.info("TLS upgrade successful sessionID=" + sessionId);
            return sslSocket;

        } catch (SSLHandshakeException e) {
            metrics.tlsFailure();
            logger.warning("TLS handshake failed sessionId=" + sessionId + ": " + e.getMessage());
            return null;

        } catch (IOException e) {
            metrics.tlsFailure();
            logger.warning("TLS upgrade I/O error sessionId=" + sessionId + ": " + e.getMessage());
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /**
     * Returns the appropriate InputStream for the current session state.
     * - If upgraded in-band locally: read from SSLSocket.
     * - If proxied via Nginx or plain TCP: read from plain Socket.
     */
    private InputStream resolveInputStream(Session session) {
        try {
            // 1. In-band STARTTLS mode: read from the upgraded SSLSocket if present
            SSLSocket ssl = session.getSSLSocket();
            if (ssl != null && !ssl.isClosed()) {
                // Required for direct STARTTLS connections (port 5222, debug builds): after the
                // upgrade the raw socket only carries encrypted TLS records. Proxied (Nginx)
                // connections never have an SSLSocket, so they still use the plain socket below.
                return ssl.getInputStream();
            }

            // 2. Proxy TLS mode (Nginx) OR initial plain TCP stream: read from underlying socket
            if (!socket.isClosed()) {
                return socket.getInputStream();
            }
        } catch (IOException e) {
            logger.warning("Cannot get InputStream for session=" + sessionId + ": " + e.getMessage());
        }
        return null;
    }
    /**
     * Creates an XMLInputFactory with external entity processing disabled (XXE) AND
     * per-stanza structural limits (element depth, attribute size/count, child count,
     * text length) to prevent single-stanza memory-exhaustion DoS.
     *
     * @see streammessenger.security.hardening.SecureXml
     */
    private XMLInputFactory buildSecureXMLFactory() {
        return streammessenger.security.hardening.SecureXml.hardenedFactory();
    }

    private void closeReader(XMLEventReader reader) {
        if (reader != null) {
            try { reader.close(); } catch (XMLStreamException ignored) {}
        }
    }

    /**
     * Always called when a connection handler exits - regardless of how.
     * Ensures the session is removed from the registry and metrics decremented.
     */
    private void cleanup(Session session) {
        if (connectionGuard != null && socket != null) {
            connectionGuard.release(socket.getInetAddress());
        }
        try {
            streamProcessor.onSessionDisconnect(session);
        } catch (RuntimeException e) {
            // Never let disconnect bookkeeping skip the cleanup below (that leaked
            // sessions and metrics until the reaper swept them).
            logger.warning("onSessionDisconnect failed sessionId=" + sessionId + ": " + e);
        }
        registry.remove(session);

        if (session.isAuthenticated()) {
            metrics.sessionDeAuthenticated();
        }

        session.closeQuietly();
        metrics.connectionClosed();

        logger.info("Connection closed sessionId=" + sessionId
                + " contactId=" + session.getContactId());
    }
}