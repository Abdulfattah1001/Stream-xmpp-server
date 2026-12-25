package streammessenger.muc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import streammessenger.db.ConnectionPool;


public final class GroupRepository {
    private static final Logger logger = Logger.getLogger(GroupRepository.class.getName());
    public record LogRow(long gseq, String payload) {}
    /** {@code leftGseq}: the event that ended the membership, or Long.MAX_VALUE for a current member. */
    public record Membership(String groupId, long joinedGseq, long ackedGseq, long head, long floor, long leftGseq) {}
    /**
     * An invite link. {@code ttlSeconds} and {@code maxUses}: 0 = no limit. {@code approval}: an admin lets each person in.
     * {@code expiresAt}: ms, 0 = never.
     */
    public record Link(String token, String groupId, long ttlSeconds, long expiresAt, int maxUses, int uses, boolean approval) {}
    public record JoinRequest(String groupId, String userId, long at) {}
    public record SnapMember(String userId, String role, long joinedGseq, long profileVersion) {}
    public record CursorRow(String groupId, String userId, long acked, long read) {}
    private final ConnectionPool pool;
    public GroupRepository(ConnectionPool p) { this.pool = p; ensureTables(); }

    /** Those of [users] who don't let [actor] add them to groups (Settings > Privacy > Groups). */
    public java.util.List<String> refusingToBeAdded(String actor, java.util.Collection<String> users) {
        java.util.List<String> no = new java.util.ArrayList<>();
        try (Connection c = pool.getConnection()) {
            for (String u : users) if (!streammessenger.roster.PrivacyRules.allowed(c, u, actor, "groups")) no.add(u);
        } catch (SQLException e) {
            logger.warning("group privacy not checked: " + e.getMessage());   // a database hiccup doesn't stop groups
        }
        return no;
    }

    // ------------------------------------------------------------------ invite links
    // The old system's links (group_invite_links) belong to the old `groups` tables, so they never worked for these
    // groups: an admin here isn't one there, and joining by link never made you a member here.

    private void ensureTables() {
        try (Connection c = pool.getConnection(); var st = c.createStatement()) {
            // Without these, binding fails and the user is disconnected: nothing is delivered to them, chats included
            st.execute("CREATE TABLE IF NOT EXISTS group_info (group_id VARCHAR(40) NOT NULL PRIMARY KEY, name VARCHAR(100) NOT NULL, "
                    + "description VARCHAR(512) NULL, avatar_ref VARCHAR(200) NULL, "
                    + "send_policy ENUM('all','admins') NOT NULL DEFAULT 'all', edit_policy ENUM('all','admins') NOT NULL DEFAULT 'admins', "
                    + "join_policy VARCHAR(16) NOT NULL DEFAULT 'admins', info_version INT NOT NULL DEFAULT 1, "
                    + "epoch INT NOT NULL DEFAULT 1, head_gseq BIGINT NOT NULL DEFAULT 0, log_floor BIGINT NOT NULL DEFAULT 0, "
                    + "member_count SMALLINT NOT NULL DEFAULT 0)");
            st.execute("CREATE TABLE IF NOT EXISTS group_member (group_id VARCHAR(40) NOT NULL, user_id VARCHAR(32) NOT NULL, "
                    + "role ENUM('member','admin') NOT NULL DEFAULT 'member', joined_gseq BIGINT NOT NULL, left_gseq BIGINT NULL, "
                    + "acked_gseq BIGINT NOT NULL DEFAULT 0, read_gseq BIGINT NOT NULL DEFAULT 0, muted_until TIMESTAMP NULL, "
                    + "PRIMARY KEY (group_id, user_id), KEY idx_user (user_id, left_gseq))");
            st.execute("CREATE TABLE IF NOT EXISTS group_log (group_id VARCHAR(40) NOT NULL, gseq BIGINT NOT NULL, event_id VARCHAR(64) NOT NULL, "
                    + "sender_id VARCHAR(32) NOT NULL, kind ENUM('msg','system') NOT NULL, epoch INT NOT NULL, payload MEDIUMBLOB NOT NULL, "
                    + "created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), PRIMARY KEY (group_id, gseq), UNIQUE KEY uq_evt (group_id, event_id))");
            st.execute("CREATE TABLE IF NOT EXISTS group_link (token VARCHAR(64) NOT NULL PRIMARY KEY, group_id VARCHAR(64) NOT NULL, "
                    + "created_by VARCHAR(64) NOT NULL, created_at BIGINT NOT NULL, revoked_at BIGINT NULL, "
                    + "ttl_seconds BIGINT NOT NULL DEFAULT 0, expires_at BIGINT NOT NULL DEFAULT 0, max_uses INT NOT NULL DEFAULT 0, "
                    + "uses INT NOT NULL DEFAULT 0, approval TINYINT NOT NULL DEFAULT 0, KEY idx_group_link_group (group_id))");
            st.execute("CREATE TABLE IF NOT EXISTS group_join_request (group_id VARCHAR(40) NOT NULL, user_id VARCHAR(32) NOT NULL, "
                    + "created_at BIGINT NOT NULL, PRIMARY KEY (group_id, user_id))");
            // Tables made by an older version. The app sends 'all' and 'admins'; the old ENUM took neither, so changing
            // any permission of a group failed.
            if (columnType(c, "group_info", "join_policy").startsWith("enum"))
                st.execute("ALTER TABLE group_info MODIFY join_policy VARCHAR(16) NOT NULL DEFAULT 'admins'");
            for (String col : new String[]{"ttl_seconds BIGINT", "expires_at BIGINT", "max_uses INT", "uses INT", "approval TINYINT"})
                if (columnType(c, "group_link", col.substring(0, col.indexOf(' '))).isEmpty())
                    st.execute("ALTER TABLE group_link ADD COLUMN " + col + " NOT NULL DEFAULT 0");
            st.execute("CREATE TABLE IF NOT EXISTS group_device_cursor (group_id VARCHAR(64) NOT NULL, device_key VARCHAR(64) NOT NULL, "
                    + "acked_gseq BIGINT NOT NULL DEFAULT 0, PRIMARY KEY (device_key, group_id))");
        } catch (SQLException e) { logger.severe("group tables not created, users can't connect without them: " + e.getMessage()); }
    }

    /** The column's type in lower case, or "" if there's no such column. */
    private static String columnType(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT DATA_TYPE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND COLUMN_NAME=?")) {
            ps.setString(1, table); ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1).toLowerCase(java.util.Locale.ROOT) : ""; }
        }
    }

    private static final String LINK = "SELECT token,group_id,ttl_seconds,expires_at,max_uses,uses,approval FROM group_link ";
    private static final String LIVE = "revoked_at IS NULL AND (expires_at=0 OR expires_at>?) AND (max_uses=0 OR uses<max_uses)";

    private static Link link(ResultSet rs) throws SQLException {
        return new Link(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getInt(5), rs.getInt(6), rs.getBoolean(7));
    }

    /** The group's newest link, working or not: a new one takes over its settings. Null if it never had one. */
    public Link lastLink(String g) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(LINK + "WHERE group_id=? ORDER BY created_at DESC LIMIT 1")) {
            ps.setString(1, g);
            try (ResultSet rs = ps.executeQuery()) { Link l = rs.next() ? link(rs) : null; c.commit(); return l; }
        }
    }

    /** Changes a link's settings; its time and its uses count from now. */
    public void updateLink(String token, long ttl, int maxUses, boolean approval) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE group_link SET ttl_seconds=?, expires_at=?, max_uses=?, uses=0, approval=? WHERE token=?")) {
            ps.setLong(1, ttl); ps.setLong(2, ttl <= 0 ? 0 : System.currentTimeMillis() + ttl * 1000); ps.setInt(3, maxUses);
            ps.setBoolean(4, approval); ps.setString(5, token); ps.executeUpdate(); c.commit();
        }
    }

    /** Counts one use, if the link still has one: two people with a link for one person can't both get in. */
    public boolean useLink(String token) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement("UPDATE group_link SET uses=uses+1 WHERE token=? AND " + LIVE)) {
            ps.setString(1, token); ps.setLong(2, System.currentTimeMillis());
            int n = ps.executeUpdate(); c.commit(); return n == 1;
        }
    }

    /** Joining didn't work after all (group full, already in it). */
    public void unuseLink(String token) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement("UPDATE group_link SET uses=GREATEST(uses-1,0) WHERE token=?")) {
            ps.setString(1, token); ps.executeUpdate(); c.commit();
        }
    }

    // ------------------------------------------------------------------ asking to join

    /** False if they had already asked. */
    public boolean addJoinRequest(String g, String u) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT IGNORE INTO group_join_request(group_id,user_id,created_at) VALUES(?,?,?)")) {
            ps.setString(1, g); ps.setString(2, u); ps.setLong(3, System.currentTimeMillis());
            int n = ps.executeUpdate(); c.commit(); return n == 1;
        }
    }

    public boolean removeJoinRequest(String g, String u) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement("DELETE FROM group_join_request WHERE group_id=? AND user_id=?")) {
            ps.setString(1, g); ps.setString(2, u); int n = ps.executeUpdate(); c.commit(); return n == 1;
        }
    }

    public boolean hasJoinRequest(String g, String u) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT 1 FROM group_join_request WHERE group_id=? AND user_id=?")) {
            ps.setString(1, g); ps.setString(2, u);
            try (ResultSet rs = ps.executeQuery()) { boolean b = rs.next(); c.commit(); return b; }
        }
    }

    /** Who's waiting to join the groups that [admin] is an admin of. */
    public List<JoinRequest> joinRequestsFor(String admin) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT r.group_id,r.user_id,r.created_at FROM group_join_request r JOIN group_member m ON m.group_id=r.group_id "
              + "WHERE m.user_id=? AND m.role='admin' AND m.left_gseq IS NULL ORDER BY r.created_at LIMIT 500")) {
            ps.setString(1, admin); List<JoinRequest> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) out.add(new JoinRequest(rs.getString(1), rs.getString(2), rs.getLong(3))); }
            c.commit(); return out;
        }
    }

    /** The group's working link, or null. */
    public Link activeLink(String g) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(LINK + "WHERE group_id=? AND " + LIVE + " ORDER BY created_at DESC LIMIT 1")) {
            ps.setString(1, g); ps.setLong(2, System.currentTimeMillis());
            try (ResultSet rs = ps.executeQuery()) { Link l = rs.next() ? link(rs) : null; c.commit(); return l; }
        }
    }

    public Link createLink(String g, String by, long ttl, int maxUses, boolean approval) throws SQLException {
        long now = System.currentTimeMillis(), expires = ttl <= 0 ? 0 : now + ttl * 1000;
        byte[] b = new byte[16]; new java.security.SecureRandom().nextBytes(b);
        String token = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO group_link(token,group_id,created_by,created_at,ttl_seconds,expires_at,max_uses,approval) VALUES(?,?,?,?,?,?,?,?)")) {
            ps.setString(1, token); ps.setString(2, g); ps.setString(3, by); ps.setLong(4, now);
            ps.setLong(5, ttl); ps.setLong(6, expires); ps.setInt(7, maxUses); ps.setBoolean(8, approval);
            ps.executeUpdate();
            c.commit();          // the pool's connections don't autocommit: without this every link was rolled back
        }
        return new Link(token, g, ttl, expires, maxUses, 0, approval);
    }

    /** Every link of the group stops working. */
    public void revokeLinks(String g) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE group_link SET revoked_at=? WHERE group_id=? AND revoked_at IS NULL")) {
            ps.setLong(1, System.currentTimeMillis()); ps.setString(2, g); ps.executeUpdate();
            c.commit();
        }
    }

    /** The working link with this token, or null (unknown, revoked, expired or used up). */
    public Link linkOf(String token) throws SQLException {
        if (token == null || token.isEmpty() || token.length() > 64) return null;
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                LINK + "WHERE token=? AND " + LIVE)) {
            ps.setString(1, token); ps.setLong(2, System.currentTimeMillis());
            try (ResultSet rs = ps.executeQuery()) { Link l = rs.next() ? link(rs) : null; c.commit(); return l; }
        }
    }

    public GroupState loadState(String g) throws SQLException {
        try (Connection c = pool.getConnection()) {
            GroupState s = new GroupState(g);
            try (PreparedStatement ps = c.prepareStatement("SELECT name,description,avatar_ref,send_policy,edit_policy,join_policy,info_version,epoch,member_count FROM group_info WHERE group_id=?")) {
                ps.setString(1, g);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    s.name = rs.getString(1); s.description = rs.getString(2); s.avatarRef = rs.getString(3);
                    s.sendPolicy = rs.getString(4); s.editPolicy = rs.getString(5); s.joinPolicy = rs.getString(6);
                    s.infoVersion = rs.getInt(7); s.epoch = rs.getInt(8); s.memberCount = rs.getInt(9);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT user_id,role,joined_gseq,muted_until FROM group_member WHERE group_id=? AND left_gseq IS NULL")) {
                ps.setString(1, g);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) { Timestamp m = rs.getTimestamp(4);
                        s.members.put(rs.getString(1), new Member(rs.getString(1), "admin".equals(rs.getString(2)) ? Role.ADMIN : Role.MEMBER,
                                rs.getLong(3), m == null ? 0 : m.getTime())); }
                }
            }
            c.commit();
            return s;
        }
    }

    public long[] headAndFloor(String g) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT GREATEST(i.head_gseq, COALESCE((SELECT MAX(gseq) FROM group_log WHERE group_id=i.group_id),0)), i.log_floor FROM group_info i WHERE group_id=?")) {
            ps.setString(1, g);
            try (ResultSet rs = ps.executeQuery()) { c.commit(); return rs.next() ? new long[]{rs.getLong(1), rs.getLong(2)} : new long[]{0, 0}; }
        }
    }

    public void commitBatch(String g, List<Entry> es, long head) throws SQLException {
        try (Connection c = pool.getConnection()) {
            try {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO group_log(group_id,gseq,event_id,sender_id,kind,epoch,payload) VALUES(?,?,?,?,?,?,?)")) {
                    for (Entry e : es) { ps.setString(1, g); ps.setLong(2, e.gseq()); ps.setString(3, e.eventId()); ps.setString(4, e.sender());
                        ps.setString(5, e.kind()); ps.setInt(6, e.epoch()); ps.setString(7, e.payload()); ps.addBatch(); }
                    ps.executeBatch();
                }
                for (Entry e : es) if (e.mutation() != null) e.mutation().apply(c);
                try (PreparedStatement ps = c.prepareStatement("UPDATE group_info SET head_gseq=? WHERE group_id=? AND head_gseq<?")) {
                    ps.setLong(1, head); ps.setString(2, g); ps.setLong(3, head); ps.executeUpdate();
                }
                c.commit();
            } catch (SQLException | RuntimeException ex) { c.rollback(); throw ex; }
        }
    }

    public Long findGseq(String g, String eventId) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT gseq FROM group_log WHERE group_id=? AND event_id=?")) {
            ps.setString(1, g); ps.setString(2, eventId);
            try (ResultSet rs = ps.executeQuery()) { c.commit(); return rs.next() ? rs.getLong(1) : null; }
        }
    }

    public List<LogRow> readLog(String g, long after, long joined, long left, int limit) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT gseq,payload FROM group_log WHERE group_id=? AND gseq>? AND gseq>=? AND gseq<=? ORDER BY gseq LIMIT ?")) {
            ps.setString(1, g); ps.setLong(2, after); ps.setLong(3, joined); ps.setLong(4, left); ps.setInt(5, limit);
            List<LogRow> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) out.add(new LogRow(rs.getLong(1), rs.getString(2))); }
            c.commit(); return out;
        }
    }


    /**
     * Deletes group messages that everybody has (after a day, so a message sent again is still recognised) or that are
     * older than {@code ttlDays}. Someone removed, or a deleted group's members, count until they've heard of it.
     * It never deleted anything before: it asked for a column that doesn't exist.
     */
    public void pruneLogs(int ttlDays) throws SQLException {
        // 1. Find the safe deletion floor for each group
        String query = """
            SELECT l.group_id, GREATEST(
                COALESCE((SELECT MAX(gseq) FROM group_log WHERE group_id = l.group_id AND created_at < NOW(3) - INTERVAL ? DAY), 0),
                LEAST(
                    COALESCE((SELECT MAX(gseq) FROM group_log WHERE group_id = l.group_id AND created_at < NOW(3) - INTERVAL 1 DAY), 0),
                    COALESCE((SELECT MIN(acked_gseq) FROM group_member WHERE group_id = l.group_id AND (left_gseq IS NULL OR acked_gseq < left_gseq)), 0),
                    COALESCE((SELECT MIN(d.acked_gseq) FROM group_device_cursor d JOIN group_member m ON m.group_id = d.group_id
                              AND m.user_id = SUBSTRING_INDEX(d.device_key, '#', 1) AND m.left_gseq IS NULL WHERE d.group_id = l.group_id), 9223372036854775807)
                )
            ) as safe_floor
            FROM group_info l
        """;

        try (Connection c = pool.getConnection()) {
            Map<String, Long> floors = new LinkedHashMap<>();
            try (PreparedStatement ps = c.prepareStatement(query)) {
                ps.setInt(1, ttlDays);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long safeFloor = rs.getLong(2);
                        if (safeFloor > 0) floors.put(rs.getString("group_id"), safeFloor);
                    }
                }
            }

            if (floors.isEmpty()) return;

            // 2. Update the log_floor and delete the rows inside a transaction
            try (PreparedStatement updateInfo = c.prepareStatement(
                    "UPDATE group_info SET log_floor = GREATEST(log_floor, ? + 1) WHERE group_id = ?");
                 PreparedStatement deleteLog = c.prepareStatement(
                         "DELETE FROM group_log WHERE group_id = ? AND gseq <= ?")) {

                for (Map.Entry<String, Long> entry : floors.entrySet()) {
                    updateInfo.setLong(1, entry.getValue());
                    updateInfo.setString(2, entry.getKey());
                    updateInfo.addBatch();

                    deleteLog.setString(1, entry.getKey());
                    deleteLog.setLong(2, entry.getValue());
                    deleteLog.addBatch();
                }

                updateInfo.executeBatch();
                deleteLog.executeBatch();
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        }
    }

    /**
     * [u]'s groups, and those they left or were removed from: a phone that was offline then still has to hear of it.
     * (It never did, and kept showing the group as if nothing had happened.)
     */
    public List<Membership> membershipsOf(String u) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT m.group_id,m.joined_gseq,m.acked_gseq,i.head_gseq,i.log_floor,m.left_gseq FROM group_member m JOIN group_info i USING(group_id) "
              + "WHERE m.user_id=? AND (m.left_gseq IS NULL OR m.left_gseq >= i.log_floor)")) {
            ps.setString(1, u);
            List<Membership> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) out.add(new Membership(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                    rs.getObject(6) == null ? Long.MAX_VALUE : rs.getLong(6))); }
            c.commit(); return out;
        }
    }

    public List<SnapMember> snapshotPage(String g, String afterUser, int limit) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT m.user_id,m.role,m.joined_gseq,COALESCE(p.version,0) FROM group_member m LEFT JOIN users p ON p.user_id=m.user_id "
              + "WHERE m.group_id=? AND m.left_gseq IS NULL AND m.user_id>? ORDER BY m.user_id LIMIT ?")) {
            ps.setString(1, g); ps.setString(2, afterUser); ps.setInt(3, limit);
            List<SnapMember> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) out.add(new SnapMember(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4))); }
            c.commit(); return out;
        }
    }

    /** group -> acknowledged position of a linked device ("user#slot"). */
    public Map<String, Long> deviceCursors(String deviceKey) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT group_id,acked_gseq FROM group_device_cursor WHERE device_key=?")) {
            ps.setString(1, deviceKey); Map<String, Long> m = new HashMap<>();
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) m.put(rs.getString(1), rs.getLong(2)); }
            c.commit(); return m;
        }
    }

    public void flushCursors(Collection<CursorRow> all) throws SQLException {
        List<CursorRow> linked = all.stream().filter(r -> r.userId().contains("#")).toList();
        if (!linked.isEmpty()) {
            try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO group_device_cursor (group_id,device_key,acked_gseq) VALUES (?,?,?) "
                  + "ON DUPLICATE KEY UPDATE acked_gseq=GREATEST(acked_gseq,VALUES(acked_gseq))")) {
                for (CursorRow r : linked) { ps.setString(1, r.groupId()); ps.setString(2, r.userId()); ps.setLong(3, r.acked()); ps.addBatch(); }
                ps.executeBatch(); c.commit();
            }
        }
        List<CursorRow> rows = all.stream().filter(r -> !r.userId().contains("#")).toList();
        if (rows.isEmpty()) return;
        try (Connection c = pool.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("UPDATE group_member SET acked_gseq=GREATEST(acked_gseq,?),read_gseq=GREATEST(read_gseq,?) WHERE group_id=? AND user_id=?")) {
                for (CursorRow r : rows) { ps.setLong(1, r.acked()); ps.setLong(2, r.read()); ps.setString(3, r.groupId()); ps.setString(4, r.userId()); ps.addBatch(); }
                ps.executeBatch(); c.commit();
            } catch (SQLException e) { c.rollback(); throw e; }
        }
    }

    public Map<String, long[]> cursorsOf(String g) throws SQLException {    // user -> {acked, read}, active members
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT user_id,acked_gseq,read_gseq FROM group_member WHERE group_id=? AND left_gseq IS NULL")) {
            ps.setString(1, g); Map<String, long[]> m = new HashMap<>();
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) m.put(rs.getString(1), new long[]{rs.getLong(2), rs.getLong(3)}); }
            c.commit(); return m;
        }
    }

    public List<String> groupIdsOf(String u) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT group_id FROM group_member WHERE user_id=? AND left_gseq IS NULL")) {
            ps.setString(1, u); List<String> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) out.add(rs.getString(1)); }
            c.commit(); return out;
        }
    }

    /** Creates group + members + gseq=1 'created' log row in ONE transaction. */
    public void createGroup(String g, String name, String creator, Collection<String> members, String eventId, String payload) throws SQLException {
        try (Connection c = pool.getConnection()) {
            try {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO group_info(group_id,name,info_version,epoch,head_gseq,member_count) VALUES(?,?,1,1,1,?)")) {
                    ps.setString(1, g); ps.setString(2, name); ps.setInt(3, members.size() + 1); ps.executeUpdate(); }
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO group_member(group_id,user_id,role,joined_gseq,acked_gseq) VALUES(?,?,?,1,0)")) {
                    ps.setString(1, g); ps.setString(2, creator); ps.setString(3, "admin"); ps.addBatch();
                    for (String m : members) { ps.setString(2, m); ps.setString(3, "member"); ps.addBatch(); }
                    ps.executeBatch(); }
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO group_log(group_id,gseq,event_id,sender_id,kind,epoch,payload) VALUES(?,1,?,?,'system',1,?)")) {
                    ps.setString(1, g); ps.setString(2, eventId); ps.setString(3, creator); ps.setString(4, payload); ps.executeUpdate(); }
                c.commit();
            } catch (SQLException e) { e.printStackTrace(); c.rollback(); throw e; }
        }
    }
}