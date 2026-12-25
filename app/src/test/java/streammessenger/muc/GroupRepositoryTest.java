package streammessenger.muc;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import streammessenger.db.ConnectionPool;

import static org.junit.jupiter.api.Assertions.*;

/** Needs a throwaway database: TEST_DB_URL, TEST_DB_USER, TEST_DB_PASSWORD. */
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class GroupRepositoryTest {
    private static final String URL = System.getenv("TEST_DB_URL"), USER = System.getenv("TEST_DB_USER"), PASSWORD = System.getenv("TEST_DB_PASSWORD");
    private static ConnectionPool pool;
    private static GroupRepository repo;

    @BeforeAll
    static void open() throws Exception {
        // Tables as an older version made them
        sql("DROP TABLE IF EXISTS group_info", "DROP TABLE IF EXISTS group_link",
            "CREATE TABLE group_info (group_id VARCHAR(40) NOT NULL PRIMARY KEY, name VARCHAR(100) NOT NULL, description VARCHAR(512) NULL, avatar_ref VARCHAR(200) NULL, "
            + "send_policy ENUM('all','admins') NOT NULL DEFAULT 'all', edit_policy ENUM('all','admins') NOT NULL DEFAULT 'admins', "
            + "join_policy ENUM('invite','link','approval') NOT NULL DEFAULT 'invite', info_version INT NOT NULL DEFAULT 1, epoch INT NOT NULL DEFAULT 1, "
            + "head_gseq BIGINT NOT NULL DEFAULT 0, log_floor BIGINT NOT NULL DEFAULT 0, member_count SMALLINT NOT NULL DEFAULT 0)",
            "CREATE TABLE group_link (token VARCHAR(64) NOT NULL PRIMARY KEY, group_id VARCHAR(64) NOT NULL, created_by VARCHAR(64) NOT NULL, created_at BIGINT NOT NULL, revoked_at BIGINT NULL)");
        pool = new ConnectionPool(URL, USER, PASSWORD, 1, 4, 5_000);
        repo = new GroupRepository(pool);
    }

    @AfterAll static void close() { pool.shutdown(); }

    private static void sql(String... all) throws SQLException {
        try (var c = DriverManager.getConnection(URL, USER, PASSWORD); var st = c.createStatement()) { for (String s : all) st.execute(s); }
    }

    private static long count(String q) throws SQLException {
        try (var c = DriverManager.getConnection(URL, USER, PASSWORD); var st = c.createStatement(); var rs = st.executeQuery(q)) { rs.next(); return rs.getLong(1); }
    }

    private static String group(String... members) throws SQLException {
        String g = "g_" + UUID.randomUUID().toString().substring(0, 12);
        repo.createGroup(g, "Test", "boss", List.of(members), "sys:" + g + ":created", "<message/>");
        return g;
    }

    private static void apply(GroupMutations.Mutation m) throws SQLException {
        try (var c = pool.getConnection()) { m.apply(c); c.commit(); }
    }

    private static GroupRepository.Membership of(String user, String g) throws SQLException {
        return repo.membershipsOf(user).stream().filter(m -> m.groupId().equals(g)).findFirst().orElse(null);
    }

    private static void log(String g, long gseq, int daysOld) throws SQLException {
        sql("INSERT INTO group_log(group_id,gseq,event_id,sender_id,kind,epoch,payload,created_at) VALUES('" + g + "'," + gseq + ",'e" + gseq + "','boss','msg',1,'x',NOW(3) - INTERVAL " + daysOld + " DAY)",
            "UPDATE group_info SET head_gseq=" + gseq + " WHERE group_id='" + g + "'");
    }

    @Test void permissionsTheAppSendsAreStored() throws Exception {
        String g = group("ann");
        apply(GroupMutations.settings(g, "admins", "all", "all"));
        assertEquals("all", repo.loadState(g).joinPolicy);
        apply(GroupMutations.settings(g, "all", "admins", "admins"));
        assertEquals("admins", repo.loadState(g).joinPolicy);
    }

    @Test void linkForOnePersonWorksOnce() throws Exception {
        String g = group();
        var l = repo.createLink(g, "boss", 0, 1, false);
        assertEquals(g, repo.linkOf(l.token()).groupId());
        assertTrue(repo.useLink(l.token()));
        assertFalse(repo.useLink(l.token()));
        assertNull(repo.linkOf(l.token()));
        assertNull(repo.activeLink(g));
        assertEquals(1, repo.lastLink(g).maxUses());
        repo.unuseLink(l.token());
        assertNotNull(repo.linkOf(l.token()));
    }

    @Test void linksExpireAndCanBeRevoked() throws Exception {
        String g = group();
        var l = repo.createLink(g, "boss", 3600, 0, true);
        assertTrue(repo.linkOf(l.token()).approval());
        sql("UPDATE group_link SET expires_at=1 WHERE token='" + l.token() + "'");
        assertNull(repo.linkOf(l.token()));
        assertFalse(repo.useLink(l.token()));
        repo.updateLink(l.token(), 0, 0, false);
        assertNotNull(repo.linkOf(l.token()));
        repo.revokeLinks(g);
        assertNull(repo.linkOf(l.token()));
    }

    @Test void onlyAdminsSeeWhoAsksToJoin() throws Exception {
        String g = group("ann");
        assertTrue(repo.addJoinRequest(g, "zoe"));
        assertFalse(repo.addJoinRequest(g, "zoe"));
        assertEquals(1, repo.joinRequestsFor("boss").stream().filter(r -> r.groupId().equals(g)).count());
        assertEquals(0, repo.joinRequestsFor("ann").stream().filter(r -> r.groupId().equals(g)).count());
        assertTrue(repo.removeJoinRequest(g, "zoe"));
        assertFalse(repo.hasJoinRequest(g, "zoe"));
    }

    @Test void someoneRemovedWhileAwayStillHearsOfIt() throws Exception {
        String g = group("ann");
        assertEquals(Long.MAX_VALUE, of("ann", g).leftGseq());
        log(g, 2, 0);
        apply(GroupMutations.remove(g, "ann", 2));
        var m = of("ann", g);
        assertEquals(2, m.leftGseq());
        assertTrue(m.ackedGseq() < m.leftGseq());
        assertEquals(2, repo.readLog(g, 0, m.joinedGseq(), m.leftGseq(), 10).size());
    }

    @Test void deletedGroupHasNoMembersAndNoLinks() throws Exception {
        String g = group("ann", "bob");
        var l = repo.createLink(g, "boss", 0, 0, false);
        repo.addJoinRequest(g, "zoe");
        log(g, 2, 0);
        apply(GroupMutations.delete(g, 2));
        assertTrue(repo.loadState(g).members.isEmpty());
        assertNull(repo.linkOf(l.token()));
        assertFalse(repo.hasJoinRequest(g, "zoe"));
        assertEquals(2, of("bob", g).leftGseq());
    }

    @Test void oldMessagesGoWhenEverybodyHasThemOrAfterAMonth() throws Exception {
        String g = group("ann");
        sql("UPDATE group_log SET created_at=NOW(3) - INTERVAL 40 DAY WHERE group_id='" + g + "'");
        log(g, 2, 35); log(g, 3, 5); log(g, 4, 4); log(g, 5, 0);
        repo.pruneLogs(30);                                                     // nobody has anything: only what's over a month old
        assertEquals(3, count("SELECT COUNT(*) FROM group_log WHERE group_id='" + g + "'"));
        assertEquals(3, repo.headAndFloor(g)[1]);
        repo.flushCursors(List.of(new GroupRepository.CursorRow(g, "boss", 5, 0), new GroupRepository.CursorRow(g, "ann", 3, 0), new GroupRepository.CursorRow(g, "ann#2", 2, 0)));
        repo.pruneLogs(30);                                                     // ann's computer still needs 3
        assertEquals(3, count("SELECT COUNT(*) FROM group_log WHERE group_id='" + g + "'"));
        repo.flushCursors(List.of(new GroupRepository.CursorRow(g, "ann", 5, 0), new GroupRepository.CursorRow(g, "ann#2", 5, 0)));
        repo.pruneLogs(30);                                                     // everybody has everything: today's stays
        assertEquals(1, count("SELECT COUNT(*) FROM group_log WHERE group_id='" + g + "'"));
        assertEquals(5, repo.headAndFloor(g)[0]);
    }
}
