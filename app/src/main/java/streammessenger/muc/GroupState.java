package streammessenger.muc;

import java.util.concurrent.ConcurrentHashMap;

public final class GroupState {                      // mutated only by its GroupActor; read by others
    public final String groupId;
    public volatile String name, description, avatarRef, sendPolicy = "all", editPolicy = "admins", joinPolicy = "invite";
    public volatile int infoVersion, epoch, memberCount;
    public final ConcurrentHashMap<String, Member> members = new ConcurrentHashMap<>();   // ACTIVE members only
    public GroupState(String id) { groupId = id; }
    public boolean isAdmin(String u) { Member m = members.get(u); return m != null && m.role() == Role.ADMIN; }
    public long adminCount() { return members.values().stream().filter(m -> m.role() == Role.ADMIN).count(); }
}