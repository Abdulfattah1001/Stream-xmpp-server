package streammessenger.muc;

public final class SessionGroupState {
    private volatile long sent, joined, left = Long.MAX_VALUE;
    private volatile boolean live;
    public SessionGroupState(long sent, long joined) { this.sent = sent; this.joined = joined; }
    public long sent()  { return sent; }     public void setSent(long v)  { sent = v; }
    public long joined(){ return joined; }
    public long left()  { return left; }     public void setLeft(long v)  { left = v; }
    public boolean isLive() { return live; } public void setLive(boolean v) { live = v; }
}