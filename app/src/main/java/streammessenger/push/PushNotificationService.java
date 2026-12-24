package streammessenger.push;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;

import java.io.IOException;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.logging.Logger;

import streammessenger.config.ServerConfig;
import streammessenger.db.DatabaseManager;

/**
 * Push notifications via FCM (Android) and APNs (iOS).
 *
 * <p>FCM goes through the Firebase Admin SDK, which handles OAuth, JSON and error codes. (The earlier
 * hand-written client sent invalid JSON for call/group/status pushes, and read the OAuth token with
 * its quotes attached, so every push failed with 400 or 401.)
 *
 * <p>Message pushes carry only what the app needs to show the notification itself: the Signal
 * ciphertext (end-to-end encrypted; Google can't read it), never plaintext. A ciphertext too big for
 * FCM's 4 KB data limit is left out; the push then only wakes the app, which fetches over XMPP.
 */
public final class PushNotificationService {

    private static final Logger logger = Logger.getLogger(PushNotificationService.class.getName());

    // APNs endpoints
    private static final String APNS_URL = "https://api.push.apple.com/3/device/%s";
    private static final String APNS_SANDBOX_URL = "https://api.sandbox.push.apple.com/3/device/%s";

    /** FCM's data payload limit is 4096 bytes in total; leave room for the other keys. */
    private static final int MAX_CONTENT_CHARS = 3000;
    /** A call push that arrives late must not ring. */
    private static final long CALL_TTL_MS = 30_000;
    private static final long MESSAGE_TTL_MS = 28L * 24 * 3600 * 1000;

    private final String apnsBundleId;
    private final boolean isDev;
    private final DatabaseManager db;
    private final FirebaseMessaging fcm; // null if credentials are missing

    private final ExecutorService executor = new ThreadPoolExecutor(
            2, 20, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(5000),
            new ThreadPoolExecutor.DiscardOldestPolicy() // never block a stream thread on push
    );

    private static volatile PushNotificationService instance = null;

    public PushNotificationService(String fcmProjectId, String apnsBundleId, boolean isDev,
                                   DatabaseManager db, ServerConfig config) {
        this.apnsBundleId = apnsBundleId;
        this.isDev = isDev;
        this.db = db;
        this.fcm = initFcm(fcmProjectId, config.getClientEmail(), System.getenv("PRIVATE_KEY"));
        instance = this;
    }

    public static PushNotificationService getInstance() { return instance; }

    /**
     * FCM login. Preferred: the whole service account JSON, so its email, key and key id always belong together:
     * FIREBASE_CREDENTIALS (a file path) or FIREBASE_SERVICE_ACCOUNT_B64 (the JSON, base64, as the web API takes it).
     * Fallback: client_email from the properties file with PRIVATE_KEY from the environment, which breaks with
     * "Invalid JWT Signature" if the two don't belong to the same key.
     * Checked at start: a key Google refuses is reported here, not on the first push.
     */
    private static FirebaseMessaging initFcm(String projectId, String clientEmail, String privateKeyPem) {
        if (projectId == null) { logger.severe("Push disabled: FCM project id is missing"); return null; }
        try {
            GoogleCredentials credentials = serviceAccount();
            if (credentials == null) {
                if (clientEmail == null || privateKeyPem == null || privateKeyPem.isBlank()) {
                    logger.severe("Push disabled: set FIREBASE_CREDENTIALS (service account JSON file) or FIREBASE_SERVICE_ACCOUNT_B64");
                    return null;
                }
                // Env vars often hold the PEM with literal "\n"
                credentials = ServiceAccountCredentials.fromPkcs8(null, clientEmail, privateKeyPem.replace("\\n", "\n"), null, List.of());
                logger.warning("FCM login from client_email + PRIVATE_KEY; prefer FIREBASE_CREDENTIALS so they can't mismatch");
            }
            credentials = credentials.createScoped(List.of("https://www.googleapis.com/auth/firebase.messaging"));
            String email = credentials instanceof ServiceAccountCredentials sa ? sa.getClientEmail() : "?";
            try {
                credentials.refreshIfExpired();
            } catch (IOException e) {
                // Most often "invalid_grant: Invalid JWT Signature": the key was deleted in Google Cloud, or isn't this account's
                logger.severe("FCM login refused for " + email + ": " + e.getMessage()
                        + " -> make a new key (Firebase console > Project settings > Service accounts) and set FIREBASE_CREDENTIALS");
            }
            FirebaseOptions options = FirebaseOptions.builder()
                    .setCredentials(credentials)
                    .setProjectId(projectId)
                    .build();
            FirebaseApp app = FirebaseApp.getApps().stream()
                    .filter(a -> a.getName().equals("push")).findFirst()
                    .orElseGet(() -> FirebaseApp.initializeApp(options, "push"));
            logger.info("Push enabled (FCM project " + projectId + ", " + email + ")");
            return FirebaseMessaging.getInstance(app);
        } catch (IOException | RuntimeException e) {
            logger.severe("Push disabled: bad FCM credentials: " + e);
            return null;
        }
    }

    /** The service account JSON from FIREBASE_CREDENTIALS (path) or FIREBASE_SERVICE_ACCOUNT_B64; null if neither is set. */
    private static GoogleCredentials serviceAccount() throws IOException {
        String path = System.getenv("FIREBASE_CREDENTIALS");
        if (path != null && !path.isBlank()) {
            try (var in = new java.io.FileInputStream(path.trim())) { return ServiceAccountCredentials.fromStream(in); }
        }
        String b64 = System.getenv("FIREBASE_SERVICE_ACCOUNT_B64");
        if (b64 != null && !b64.isBlank()) {
            byte[] json = java.util.Base64.getDecoder().decode(b64.trim());
            return ServiceAccountCredentials.fromStream(new java.io.ByteArrayInputStream(json));
        }
        return null;
    }

    // =========================================================================
    // Public API
    // =========================================================================

    /**
     * A 1:1 message for someone who isn't connected. Carries the ciphertext so the app can decrypt
     * and show it without connecting first (left out if too big for FCM).
     */
    public void sendMessageNotification(String toUserId, String messageId, String senderId,
                                        String messageType, String content) {
        executor.execute(() -> {
            Map<String, String> data = new HashMap<>();
            data.put("type", "chat");
            data.put("sender_id", senderId);
            data.put("msg_type", messageType == null ? "text" : messageType);
            data.put("msg_id", messageId);
            data.put("timestamp", String.valueOf(Clock.systemUTC().instant().getEpochSecond()));
            if (content != null && content.length() <= MAX_CONTENT_CHARS) data.put("content", content);
            deliver(toUserId, data, MESSAGE_TTL_MS, null, null);
        });
    }

    /** Wakes the app so it connects and syncs (group messages and anything else queued). No content. */
    public void sendWake(String toUserId, String reason) {
        executor.execute(() -> {
            Map<String, String> data = new HashMap<>();
            data.put("type", "wake");
            data.put("reason", reason == null ? "" : reason);
            deliver(toUserId, data, MESSAGE_TTL_MS, null, null);
        });
    }

    /**
     * Incoming call. [roomName] is the Twilio room the app joins; [fromId] the caller's uid.
     * Short TTL: a call push delivered after the call is over must not ring.
     */
    public void sendPushCallNotification(String toUserId, String roomName, String callType, String callId, String fromId) {
        sendPushCallNotification(toUserId, roomName, callType, callId, fromId, null);
    }

    /** {@code key}: the call's media key, encrypted for that phone; may be null. */
    public void sendPushCallNotification(String toUserId, String roomName, String callType, String callId, String fromId, String key) {
        executor.execute(() -> {
            Map<String, String> data = new HashMap<>();
            data.put("type", "video");
            data.put("call_type", callType == null ? "video" : callType);
            data.put("sender_id", fromId == null ? "" : fromId);
            data.put("name", roomName == null ? "" : roomName);
            data.put("sessionId", callId == null ? "" : callId);
            if (key != null) data.put("key", key);   // only the phone called can read it
            String emoji = "video".equals(callType) ? "📹" : "📞";
            deliver(toUserId, data, CALL_TTL_MS, emoji + " Incoming " + callType + " call", fromId);
        });
    }

    /** Tells the callee's phone to stop ringing (caller hung up, call answered elsewhere, timed out). */
    public void sendCallCancelled(String toUserId, String callId, String reason) {
        executor.execute(() -> {
            Map<String, String> data = new HashMap<>();
            data.put("type", "call_cancel");
            data.put("sessionId", callId == null ? "" : callId);
            data.put("reason", reason == null ? "" : reason);
            deliver(toUserId, data, CALL_TTL_MS, null, null);
        });
    }

    public void sendGroupMessageNotification(String toUserId, String groupName, String senderName, String messageType) {
        sendWake(toUserId, "group");
    }

    // =========================================================================
    // Core delivery
    // =========================================================================

    private void deliver(String toUserId, Map<String, String> data, long ttlMs, String apnsTitle, String apnsBody) {
        DatabaseManager.PushTarget target = db.getPushTarget(toUserId);
        if (target == null || target.pushToken() == null) {
            logger.fine("No push token for " + toUserId);
            return;
        }
        if ("ios".equalsIgnoreCase(target.platform())) {
            try {
                sendAPNs(target.pushToken(), apnsTitle != null ? apnsTitle : "New message",
                        apnsBody != null ? apnsBody : "", data.get("type"), data.getOrDefault("msg_id", data.get("sessionId")));
            } catch (Exception e) {
                logger.warning("APNs push failed for " + toUserId + ": " + e.getMessage());
            }
            return;
        }
        if (fcm == null) return;
        Message message = Message.builder()
                .setToken(target.pushToken())
                .putAllData(data)
                .setAndroidConfig(AndroidConfig.builder()
                        .setPriority(AndroidConfig.Priority.HIGH)
                        .setTtl(ttlMs)
                        .build())
                .build();
        try {
            fcm.send(message);
            logger.fine("Push " + data.get("type") + " sent to " + toUserId);
        } catch (FirebaseMessagingException e) {
            MessagingErrorCode code = e.getMessagingErrorCode();
            logger.warning("FCM push failed for " + toUserId + " (" + code + "): " + e.getMessage());
            if (code == MessagingErrorCode.UNREGISTERED || code == MessagingErrorCode.SENDER_ID_MISMATCH) {
                db.clearPushToken(toUserId, target.pushToken()); // dead token: stop using it
            }
        } catch (RuntimeException e) {
            logger.warning("FCM push failed for " + toUserId + ": " + e);
        }
    }

    // =========================================================================
    // APNs (iOS) - unchanged; still needs the .p8 key (getAPNsToken)
    // =========================================================================

    private boolean sendAPNs(String deviceToken,
                               String title,
                               String body,
                               String type,
                               String referenceId) throws IOException {

        String url = String.format(
                isDev ? APNS_SANDBOX_URL : APNS_URL, deviceToken);

        String payload = String.format("""
            {
              "aps": {
                "alert": {
                  "title": "%s",
                  "body": "%s"
                },
                "sound": "default",
                "badge": 1,
                "mutable-content": 1
              },
              "type": "%s",
              "reference_id": "%s"
            }
            """,
                escapeJson(title),
                escapeJson(body),
                type,
                referenceId != null ? referenceId : ""
        );

        // APNs uses HTTP/2 with JWT authentication
        // Requires the APNs auth key (.p8 file) from Apple Developer
        // In production: use a proper HTTP/2 client
        // Java 11+ HttpClient supports HTTP/2

        java.net.http.HttpClient client =
                java.net.http.HttpClient.newHttpClient();

        java.net.http.HttpRequest request =
                java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(url))
                .header("apns-topic", apnsBundleId)
                .header("apns-push-type", "alert")
                .header("apns-priority", "10")
                .header("authorization", "bearer " + getAPNsToken())
                .header("content-type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers
                        .ofString(payload))
                .build();

        try {
            java.net.http.HttpResponse<String> response =
                    client.send(request,
                            java.net.http.HttpResponse.BodyHandlers
                                    .ofString());

            int status = response.statusCode();
            if (status == 200) return true;

            logger.warning("APNs error " + status + ": " + response.body());
            return false;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private String getAPNsToken() {
        // Build JWT signed with APNs auth key (.p8)
        // In production: implement with the auth key from Apple
        throw new UnsupportedOperationException(
            "Implement APNs JWT with .p8 auth key");
    }

    private String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    public void shutdown() {
        executor.shutdown();
    }
}
