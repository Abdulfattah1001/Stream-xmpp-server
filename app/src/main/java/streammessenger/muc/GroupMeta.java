package streammessenger.muc;

import java.util.concurrent.atomic.AtomicLong;

public final class GroupMeta {                       // cheap per-group info the pump needs without loading the actor
    public final AtomicLong head = new AtomicLong();
    public volatile long floor;
}