package streammessenger.repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import streammessenger.db.ConnectionPool;
import streammessenger.db.Jdbc;

public final class MessageQueueRepository {
    /** [waitedMs]: how long it has been in the queue. */
    public record QueuedItem(long seq, String messageId, String kind, String payload, long waitedMs) {

        /** A message that waited longer than this says when it was sent; one that didn't was sent "now". */
        private static final long WAITED = 10_000;

        /**
         * The stanza to send: a message that waited gets the time it was sent, {@code <delay stamp>}. In milliseconds
         * since 1970, not XEP-0203's date: that's what the app's library reads (it fails on a date).
         */
        public String stanza(long now) {
            if (!"chat".equals(kind) || waitedMs < WAITED) return payload;
            int end = payload.lastIndexOf("</message>");
            if (end < 0 || !payload.contains("<encrypted ") || payload.contains("urn:xmpp:delay")) return payload;
            return payload.substring(0, end) + "<delay xmlns='urn:xmpp:delay' stamp='" + (now - waitedMs) + "'/>" + payload.substring(end);
        }
    }

    private final ConnectionPool pool;
    public MessageQueueRepository(ConnectionPool pool) { this.pool = pool; ensureKindColumn(); perDevice = ensureDeviceColumn(); }

    /** False if message_queue has no to_device column and it couldn't be added: linked devices then get nothing. */
    private final boolean perDevice;

    private boolean ensureDeviceColumn() {
        try (Connection c = pool.getConnection()) {
            boolean there;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                  + "AND TABLE_NAME = 'message_queue' AND COLUMN_NAME = 'to_device'");
                 ResultSet rs = ps.executeQuery()) { there = rs.next(); }
            if (!there) {
                try (Statement st = c.createStatement()) {
                    st.execute("ALTER TABLE message_queue ADD COLUMN to_device INT NOT NULL DEFAULT 1");
                }
            }
            c.commit();
            return true;
        } catch (SQLException e) {
            LOG.warning("message_queue.to_device not added, linked devices won't get messages: " + e.getMessage());
            return false;
        }
    }

    /** The unique key is (message, user, kind): a linked device's copy needs an id of its own. */
    private static String rowId(String messageId, int slot) { return slot == 1 ? messageId : messageId + "~" + slot; }

    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(MessageQueueRepository.class.getName());

    /**
     * message_queue.kind was created as a short/ENUM column on the live database, so kinds added later ("reaction")
     * failed with "Data truncated for column 'kind'": every reaction was refused and resent forever. Widen it to
     * VARCHAR(32) once (values and default are kept).
     */
    private void ensureKindColumn() {
        try (Connection c = pool.getConnection()) {
            String type = null, def = null; boolean nullable = false;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COLUMN_TYPE, COLUMN_DEFAULT, IS_NULLABLE FROM information_schema.COLUMNS "
                  + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'message_queue' AND COLUMN_NAME = 'kind'");
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) { type = rs.getString(1); def = rs.getString(2); nullable = "YES".equals(rs.getString(3)); }
            }
            c.commit();
            if (type == null) return;                                       // no table yet: whoever creates it decides
            String t = type.toLowerCase();
            boolean narrow = t.startsWith("enum") || (t.matches("(var)?char\\((\\d+)\\)")
                    && Integer.parseInt(t.replaceAll("\\D", "")) < 16);
            if (!narrow) return;
            String sql = "ALTER TABLE message_queue MODIFY kind VARCHAR(32) " + (nullable ? "NULL" : "NOT NULL")
                    + (def != null ? " DEFAULT '" + def.replace("'", "''") + "'" : "");
            try (Statement st = c.createStatement()) { st.execute(sql); }
            c.commit();
            LOG.info("message_queue.kind widened from " + type + " to VARCHAR(32)");
        } catch (SQLException e) {
            LOG.warning("message_queue.kind not checked/widened: " + e.getMessage());
        }
    }

    /** Idempotent: same (to, slot, id, kind) returns the existing seq. */
    public long enqueue(String to, int slot, String from, String messageId, String kind,
                        String payload, long ttlSeconds) throws SQLException {
        String sql = """
            INSERT INTO message_queue (message_id,to_user_id,from_user_id,kind,payload,expires_at)
            VALUES (?,?,?,?,?, DATE_ADD(NOW(), INTERVAL ? SECOND))
            ON DUPLICATE KEY UPDATE seq = LAST_INSERT_ID(seq)
            """;
        if (slot != 1) {
            if (!perDevice) throw new SQLException("no to_device column");
            sql = sql.replace("expires_at)", "expires_at,to_device)").replace("SECOND))", "SECOND)," + slot + ")");
        }
        try (Connection c = pool.getConnection();
             PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, rowId(messageId, slot)); ps.setString(2, to); ps.setString(3, from);
            ps.setString(4, kind);      ps.setString(5, payload); ps.setLong(6, ttlSeconds);
            ps.executeUpdate();
            c.commit();
            try (ResultSet k = ps.getGeneratedKeys()) { k.next(); return k.getLong(1); }
        }
    }

    /** True while (to, id, kind) is still queued, i.e. the device hasn't acknowledged it. */
    public boolean isQueued(String to, String messageId, String kind) throws SQLException {
        try (Connection c = pool.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT 1 FROM message_queue WHERE to_user_id=? AND message_id=? AND kind=? LIMIT 1")) {
            ps.setString(1, to); ps.setString(2, messageId); ps.setString(3, kind);
            try (ResultSet r = ps.executeQuery()) { return r.next(); }
        }
    }

    public record Row(String to, int slot, String from, String messageId, String kind, String payload) {}
    public void enqueueBatch(List<Row> rows, long ttlSeconds) throws SQLException {
        String sql = "INSERT INTO message_queue (message_id,to_user_id,from_user_id,kind,payload,expires_at" + (perDevice ? ",to_device" : "") + ") "
                + "VALUES (?,?,?,?,?,DATE_ADD(NOW(), INTERVAL ? SECOND)" + (perDevice ? ",?" : "") + ") ON DUPLICATE KEY UPDATE seq = LAST_INSERT_ID(seq)";
        try (Connection c = pool.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (Row r : rows) {
                    if (perDevice) ps.setInt(7, r.slot()); else if (r.slot() != 1) continue;
                    ps.setString(1, rowId(r.messageId(), r.slot())); ps.setString(2, r.to()); ps.setString(3, r.from());
                    ps.setString(4, r.kind()); ps.setString(5, r.payload()); ps.setLong(6, ttlSeconds);
                    ps.addBatch();
                }
                ps.executeBatch(); c.commit();
            } catch (SQLException e) { c.rollback(); throw e; }
        }
    }

    /** Atomically claims up to `limit` pending rows for this session (safe with multi-session / multi-node). */
    public List<QueuedItem> claimBatch(String userId, int slot, String sessionId, int limit) throws SQLException {
        if (slot != 1 && !perDevice) return List.of();
        try (Connection c = pool.getConnection()) {
            List<QueuedItem> items = new ArrayList<>();
            try (PreparedStatement sel = c.prepareStatement("""
                SELECT seq,message_id,kind,payload,TIMESTAMPDIFF(MICROSECOND,created_at,NOW(3)) DIV 1000 FROM message_queue
                WHERE to_user_id=? AND status='pending' AND expires_at>NOW()
                %s ORDER BY seq LIMIT ? FOR UPDATE SKIP LOCKED""".formatted(perDevice ? "AND to_device=" + slot : ""))) {
                sel.setString(1, userId); sel.setInt(2, limit);
                try (ResultSet rs = sel.executeQuery()) {
                    while (rs.next()) items.add(new QueuedItem(rs.getLong(1), rs.getString(2),
                                                               rs.getString(3), rs.getString(4), rs.getLong(5)));
                }
            }
            if (items.isEmpty()) { c.rollback(); return items; }
            try (PreparedStatement up = c.prepareStatement(
                    "UPDATE message_queue SET status='sent', sent_session_id=?, attempts=attempts+1 WHERE seq=?")) {
                for (QueuedItem i : items) { up.setString(1, sessionId); up.setLong(2, i.seq()); up.addBatch(); }
                up.executeBatch();
            }
            c.commit();
            return items;
        }
    }

    /** Client confirmed receipt -> remove (regardless of current status). */
    public int ack(String userId, Collection<Long> seqs) throws SQLException {
        if (seqs.isEmpty()) return 0;
        String sql = "DELETE FROM message_queue WHERE to_user_id=? AND seq IN (" + Jdbc.placeholders(seqs.size()) + ")";
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, userId);
            int i = 2; for (long s : seqs) ps.setLong(i++, s);
            int n = ps.executeUpdate(); c.commit(); return n;
        }
    }

    public int requeueSession(String sessionId) throws SQLException {
        return exec("UPDATE message_queue SET status='pending', sent_session_id=NULL WHERE sent_session_id=? AND status='sent'", sessionId);
    }
    
    public int reassignSession(String oldId, String newId) throws SQLException {
        return exec("UPDATE message_queue SET sent_session_id=? WHERE sent_session_id=? AND status='sent'", newId, oldId);
    }


    public int requeueSeqs(Collection<Long> seqs) throws SQLException {
        if (seqs.isEmpty()) return 0;
        String sql = "UPDATE message_queue SET status='pending', sent_session_id=NULL WHERE seq IN (" + Jdbc.placeholders(seqs.size()) + ")";
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            for (long s : seqs) ps.setLong(i++, s);
            int n = ps.executeUpdate();
            c.commit();
            return n;
        }
    }
    
    public int requeueAllSentOnBoot() throws SQLException {
        return exec("UPDATE message_queue SET status='pending', sent_session_id=NULL WHERE status='sent'");
    }
    
    public int purgeExpired() throws SQLException { 
        return exec("DELETE FROM message_queue WHERE expires_at < NOW() LIMIT 5000"); 
    }

    private int exec(String sql, String... args) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            int n = ps.executeUpdate(); c.commit(); return n;
        }
    }
}