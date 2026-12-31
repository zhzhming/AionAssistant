package com.aion.assistant.core;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Process;

/** One backend guard for destructive package/permission operations. Fail closed. */
public final class SafetyPolicy {
    private SafetyPolicy() {}

    private static final String[] EXACT = {
        "android", "systemui", "telephony", "com.aion.assistant",
        "carlifeapp", "carplayapp",
        "com.android.phone", "com.android.telecom", "com.android.server.telecom",
        "com.iflytek.xiri"
    };
    private static final String[] PREFIXES = {
        "com.android.systemui", "com.android.launcher", "com.android.inputmethod",
        "com.android.providers.settings", "com.android.providers.telephony",
        "com.android.server.telecom", "com.android.telephony", "com.android.settings",
        "com.rightware.kanzi", "com.desay", "com.autonavi", "com.iflytek.autofly",
        "com.yunpan", "com.gj.openfile", "com.baidu.carlife"
    };

    public static boolean isProtectedName(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        for (String name : EXACT) if (name.equals(pkg)) return true;
        for (String prefix : PREFIXES) if (pkg.startsWith(prefix)) return true;
        return false;
    }

    /** Check whether target package currently exists before classifying failures as critical-system blocks. */
    public static boolean isPackageInstalled(Context context, String pkg) {
        if (context == null || pkg == null || pkg.isEmpty()) return false;
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) return true;
            return pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS) != null;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        } catch (Exception unknown) {
            return true;
        }
    }

    /** Recheck real identity at execution, not a stale UI/process-list UID. */
    public static boolean blocksDestructiveOperation(Context context, String pkg) {
        if (context == null || isProtectedName(pkg) || pkg.equals(context.getPackageName())) {
            return true;
        }
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS);
            int appId = ai.uid % 100000;
            if (ai.uid == Process.myUid() || appId < 10000) return true;
            String[] peers = pm.getPackagesForUid(ai.uid);
            if (peers == null || peers.length == 0) return true;
            for (String peer : peers) {
                if (isProtectedName(peer) || peer.equals(context.getPackageName())) return true;
            }
            return false;
        } catch (Exception e) {
            return true; // Unknown package/UID is not permission to kill or revoke.
        }
    }
}
