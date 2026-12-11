package streammessenger.roster;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Whether a viewer may see one of an owner's fields (profile_photo, about, groups, calls), the same rules as the web
 * API's privacy.service: a per-person exception (ALLOW / DENY) wins; else everyone, contacts (the viewer is in the
 * OWNER's contacts) or nobody. Nothing saved yet: everyone, the app's default.
 */
public final class PrivacyRules {
    private PrivacyRules() {}

    public static boolean allowed(Connection c, String owner, String viewer, String field) throws SQLException {
        if (owner.equals(viewer)) return true;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT type FROM privacy_exceptions WHERE owner_user_id = ? AND field = ? AND target_user_id = ?")) {
            ps.setString(1, owner); ps.setString(2, field); ps.setString(3, viewer);
            try (ResultSet rs = ps.executeQuery()) { if (rs.next()) return "ALLOW".equalsIgnoreCase(rs.getString(1)); }
        }
        String column = switch (field) {
            case "profile_photo" -> "photo_visibility";
            case "about" -> "about_visibility";
            case "groups" -> "groups_visibility";
            case "calls" -> "calls_visibility";
            case "last_seen" -> "last_seen_visibility";
            default -> throw new IllegalArgumentException(field);
        };
        String visibility = "everyone";
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM user_privacy WHERE user_id = ?")) {
            ps.setString(1, owner);
            try (ResultSet rs = ps.executeQuery()) {
                // groups_visibility/calls_visibility are added by the web API at its start; missing means everyone
                if (rs.next()) try { String v = rs.getString(column); if (v != null) visibility = v; } catch (SQLException noColumn) { /* everyone */ }
            }
        }
        return switch (visibility) {
            case "everyone" -> true;
            case "contacts" -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT 1 FROM contact_edges WHERE owner_user_id = ? AND contact_user_id = ?")) {
                    ps.setString(1, owner); ps.setString(2, viewer);
                    try (ResultSet rs = ps.executeQuery()) { yield rs.next(); }
                }
            }
            default -> false;
        };
    }
}
