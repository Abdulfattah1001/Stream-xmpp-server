package streammessenger.util;

public final class Ids {
    public static String userId(String s) { 
        if (s == null) return null; 
        int i = s.indexOf('@'); 
        return i < 0 ? stripRes(s) : s.substring(0, i); 
    }

    private static String stripRes(String jid) {
        return null;
    }
    
    public static String bareJid(String uid, String domain) { 
        return uid + "@" + domain; 
    }
}