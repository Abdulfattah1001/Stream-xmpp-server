package streammessenger.util;

public final class Ids {
    public static String userId(String s) { 
        if (s == null) return null; 
        int i = s.indexOf('@'); 
        return i < 0 ? stripRes(s) : s.substring(0, i); 
    }

    private static String stripRes(String jid) {
        if (jid == null) return null;
        int slash = jid.indexOf('/');
        return slash == -1 ? jid : jid.substring(0, slash);
    }
    
    public static String bareJid(String uid, String domain) { 
        return uid + "@" + domain; 
    }
}