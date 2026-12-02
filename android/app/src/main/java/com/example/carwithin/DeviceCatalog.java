package com.example.carwithin;

/** Name families suggest a protocol; the P2P controller still verifies the full selected identity. */
public final class DeviceCatalog {
    private DeviceCatalog() {}
    public static boolean ninebotCandidate(String name) {
        return name!=null && name.matches("DIRECT-9c4h[A-Za-z0-9]{4,16}");
    }
    public static boolean zeehoCandidate(String name) {
        return name!=null && name.matches("ZEEHO-[A-Fa-f0-9]{6}");
    }
    public static boolean tailingCandidate(String name) {
        return name!=null && name.matches("TL-DASH-[A-Fa-f0-9]{6}");
    }
    /** Deliberately broad: Voge dashboards use varied SSIDs; manual IP is the reliable path. */
    public static boolean vogeCandidate(String name) {
        if (name == null) return false;
        String n = name.toUpperCase(java.util.Locale.ROOT);
        return n.contains("VOGE") || n.contains("无极") || n.contains("250RR") || n.contains("DS800X")
            || n.startsWith("ZEEHO-") || n.contains("EASYCONN");
    }
}
