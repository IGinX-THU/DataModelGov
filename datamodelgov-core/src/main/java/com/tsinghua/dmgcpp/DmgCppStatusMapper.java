package com.tsinghua.dmgcpp;

import java.util.Map;

/** C++ status.json lifecycle 映射到 Java 会话 phase。 */
public final class DmgCppStatusMapper {

    private DmgCppStatusMapper() { }

    public static String phase(Map<String, Object> status) {
        if (status == null) return null;
        String lc = str(status.get("lifecycle"));
        if (lc.isEmpty()) lc = str(status.get("state"));
        lc = lc.toLowerCase();
        if (lc.isEmpty()) return null;
        if ("completed".equals(lc) || "closed".equals(lc) || "ended".equals(lc)) return "ENDED";
        if ("failed".equals(lc) || "error".equals(lc)) return "FAILED";
        if ("stopped".equals(lc) || "terminated".equals(lc)) return "ENDED";
        if ("paused".equals(lc) || "prepared".equals(lc) || "ready".equals(lc)) return "READY";
        return "RUNNING";
    }

    public static boolean terminal(Map<String, Object> status) {
        String p = phase(status);
        return "ENDED".equals(p) || "FAILED".equals(p);
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }
}
