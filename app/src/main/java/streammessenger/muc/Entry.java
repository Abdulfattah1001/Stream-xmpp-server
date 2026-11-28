package streammessenger.muc;

public record Entry(long gseq, Cmd cmd, String eventId, String sender, String kind, int epoch, String payload,
                    GroupMutations.Mutation mutation, String sysType, String subject, boolean pushworthy) {}