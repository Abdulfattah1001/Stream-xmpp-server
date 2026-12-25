package streammessenger.muc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

public final class GroupMutations {
    @FunctionalInterface public interface Mutation { void apply(Connection c) throws SQLException; }
    private static void run(Connection c, String sql, Object... a) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < a.length; i++) ps.setObject(i + 1, a[i]);
            ps.executeUpdate();
        }
    }
    public static Mutation add(String g, String u, Role r, long gseq) { return c -> {
        run(c, "INSERT INTO group_member(group_id,user_id,role,joined_gseq,acked_gseq) VALUES(?,?,?,?,?) "
             + "ON DUPLICATE KEY UPDATE role=VALUES(role),joined_gseq=VALUES(joined_gseq),acked_gseq=VALUES(acked_gseq),left_gseq=NULL",
            g, u, r.name().toLowerCase(), gseq, gseq - 1);
        run(c, "UPDATE group_info SET member_count=member_count+1, info_version=info_version+1 WHERE group_id=?", g); }; }
    public static Mutation remove(String g, String u, long gseq) { return c -> {
        run(c, "UPDATE group_member SET left_gseq=? WHERE group_id=? AND user_id=? AND left_gseq IS NULL", gseq, g, u);
        run(c, "UPDATE group_info SET member_count=member_count-1, epoch=epoch+1, info_version=info_version+1 WHERE group_id=?", g); }; }
    /** Deleted for everyone: nobody is in it any more, its links stop working, nobody waits to join. */
    public static Mutation delete(String g, long gseq) { return c -> {
        run(c, "UPDATE group_member SET left_gseq=? WHERE group_id=? AND left_gseq IS NULL", gseq, g);
        run(c, "UPDATE group_info SET member_count=0, epoch=epoch+1, info_version=info_version+1 WHERE group_id=?", g);
        run(c, "UPDATE group_link SET revoked_at=? WHERE group_id=? AND revoked_at IS NULL", System.currentTimeMillis(), g);
        run(c, "DELETE FROM group_join_request WHERE group_id=?", g); }; }
    public static Mutation role(String g, String u, Role r) { return c -> {
        run(c, "UPDATE group_member SET role=? WHERE group_id=? AND user_id=?", r.name().toLowerCase(), g, u);
        run(c, "UPDATE group_info SET info_version=info_version+1 WHERE group_id=?", g); }; }
    public static Mutation info(String g, String name, String desc, String avatar) { return c ->
        run(c, "UPDATE group_info SET name=?,description=?,avatar_ref=?,info_version=info_version+1 WHERE group_id=?", name, desc, avatar, g); }
    public static Mutation settings(String g, String send, String edit, String join) { return c ->
        run(c, "UPDATE group_info SET send_policy=?,edit_policy=?,join_policy=?,info_version=info_version+1 WHERE group_id=?", send, edit, join, g); }
}


