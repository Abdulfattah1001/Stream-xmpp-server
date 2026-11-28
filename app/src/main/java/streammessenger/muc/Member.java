package streammessenger.muc;

public record Member(String userId, Role role, long joinedGseq, long mutedUntilMs) {}
