package streammessenger.muc;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import streammessenger.session.Session;

public final class Cmd {
    public enum Type { MSG, SYS, SKDM }
    public record Result(boolean ok, String error, long gseq, int epoch) {
        public static Result ok(long g, int e)        { return new Result(true, null, g, e); }
        public static Result err(String c, int e)     { return new Result(false, c, 0, e); }
        public static Result err(String c)            { return new Result(false, c, 0, 0); }
    }

    public final Type type; public final Session origin; public final String sender, eventId; public final boolean retry;
    public final Consumer<Result> reply;

    public int epoch; public Tree body; public String sysType, subject, role, sig, device;
    public String nonce; public String cardXml = "";

    public Map<String, String> fields = Map.of(); public List<Tree> items = List.of();
    public Cmd(Type t, Session o, String eventId, boolean retry, Consumer<Result> reply) {
        this.type = t; this.origin = o; this.sender = o.getUid(); this.eventId = eventId; this.retry = retry; this.reply = reply;
    }
}