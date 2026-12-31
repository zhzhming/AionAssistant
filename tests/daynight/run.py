#!/usr/bin/env python3
"""Host JVM: real receivers/controller, fake framework queue and service boundaries."""
from pathlib import Path
import subprocess
import tempfile
import sys

sys.dont_write_bytecode = True
from lifecycle import framework

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
APP = ROOT / 'app/src/main/java/com/aion/assistant'
SOURCES = [APP / 'core/BootReceiver.java', APP / 'daynight/LampBootReceiver.java',
           APP / 'daynight/DayNightController.java', HERE / 'BootRetryTest.java']

STUBS = {
    'android.util.Log': '''
        public static String lastWarning;
        public static int w(String tag, String msg, Throwable error) {
            lastWarning = tag + ":" + msg;
            return 0;
        }
        public static int i(String tag, String msg) { return 0; }
        public static int w(String tag, String msg) { return 0; }
        public static int d(String tag, String msg) { return 0; }
    ''',
    'android.content.BroadcastReceiver': '''
        public void onReceive(Context c, Intent i) {}
    ''',
    'android.content.Intent': '''
        public Intent(Context c, Class<?> cls) { this(cls.getName()); }
        public static final String ACTION_BOOT_COMPLETED="BOOT_COMPLETED",
            ACTION_LOCKED_BOOT_COMPLETED="LOCKED_BOOT_COMPLETED", ACTION_USER_UNLOCKED="USER_UNLOCKED",
            ACTION_USER_PRESENT="USER_PRESENT", ACTION_TIME_CHANGED="TIME_SET",
            ACTION_TIMEZONE_CHANGED="TIMEZONE_CHANGED", ACTION_DATE_CHANGED="DATE_CHANGED",
            ACTION_MY_PACKAGE_REPLACED="MY_PACKAGE_REPLACED";
        public static final int FLAG_INCLUDE_STOPPED_PACKAGES=32;
        public final String action;
        public String pkg;
        public int flags;
        public java.util.Map<String,Integer> extras = new java.util.HashMap<>();
        public Intent(String action) { this.action = action; }
        public String getAction() { return action; }
        public Intent setPackage(String p) { pkg=p; return this; }
        public Intent putExtra(String k, int v) { extras.put(k,v); return this; }
        public Intent addFlags(int v) { flags |= v; return this; }
    ''',
    'android.content.Context': '''
        public int stopRequests; public boolean stopService(Intent intent) {stopRequests++;return true;}
        public static final int MODE_PRIVATE=0;
        public static final String ACTIVITY_SERVICE="activity";
        public final SharedPreferences prefs = new SharedPreferences();
        public final java.util.List<Intent> sent = new java.util.ArrayList<>();
        public Context getApplicationContext() { return this; }
        public Object getContentResolver() { return null; }
        public Object getSystemService(String key) { return null; }
        public android.content.pm.PackageManager getPackageManager() { return null; }
        private final android.content.res.Resources resources = new android.content.res.Resources();
        public android.content.res.Resources getResources() { return resources; }
        public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
        public void sendBroadcast(Intent i) { sent.add(i); }
    ''',
    'android.content.SharedPreferences': '''
        private boolean enabled=true;
        public boolean getBoolean(String key, boolean fallback) { return enabled; }
        public SharedPreferences edit() { return this; }
        public SharedPreferences putBoolean(String key, boolean v) { enabled=v; return this; }
        public void apply() {}
    ''',
    'android.content.pm.PackageManager': 'public Object getApplicationInfo(String pkg, int flags) { return null; }',
    'android.content.res.Resources': '''
        private final Configuration config = new Configuration();
        public Configuration getConfiguration() { return config; }
    ''',
    'android.content.res.Configuration': '''
        public int uiMode;
        public static final int UI_MODE_NIGHT_MASK=48, UI_MODE_NIGHT_YES=32,
            UI_MODE_NIGHT_NO=16, UI_MODE_NIGHT_UNDEFINED=0;
    ''',
    'android.app.ActivityManager': '''
        public static class RunningAppProcessInfo { public String processName; }
        public java.util.List<RunningAppProcessInfo> getRunningAppProcesses() { return null; }
    ''',
    'android.provider.Settings': '''
        public static class Secure {
            public static int mode=1;
            public static int getInt(Object r, String key, int def) { return mode; }
        }
        public static class System { public static int getInt(Object r, String key, int def) { return def; } }
    ''',
    'android.os.Looper': 'public static Looper getMainLooper() { return new Looper(); }',
    'android.os.Handler': '''
        public static final java.util.List<Long> delays = new java.util.ArrayList<>();
        public static final java.util.List<Runnable> queue = new java.util.ArrayList<>();
        public static int rejectAt=-1;
        public Handler(Looper looper) {}
        public boolean postDelayed(Runnable task, long ms) {
            synchronized (queue) {
                if (queue.size()==rejectAt) return false;
                delays.add(ms);
                queue.add(task);
                return true;
            }
        }
        public void removeCallbacks(Runnable task) {
            for (int i=queue.size()-1; i>=0; i--) {
                if (queue.get(i)==task) { queue.remove(i); delays.remove(i); }
            }
        }
    ''',
    'com.aion.assistant.core.AdbController': '''
        public static int reads;
        public static int readAdbEnabled(android.content.Context c) { reads++; return 0; }
        public static String readTcpPort(android.content.Context c) { reads++; return ""; }
    ''',
    'com.aion.assistant.backkey.BackKeyService': '''
        public static int starts;
        public static void startIfEnabled(android.content.Context c) { starts++; }
    ''',
    'com.aion.assistant.daynight.LampObserverService': '''
        public static int starts;
        public static boolean fail;
        public static void start(android.content.Context c) {
            starts++;
            if (fail) throw new IllegalStateException("background start rejected");
        }
    ''',
}

def run(stubs, sources, main, cases):
    with tempfile.TemporaryDirectory(prefix='aion-daynight-') as tmp:
        for qualified, body in stubs.items():
            package, name = qualified.rsplit('.', 1)
            parent = ' extends android.content.Context' if qualified == 'android.app.Service' else ''
            path = Path(tmp) / (name + '.java')
            path.write_text(f'package {package}; public class {name}{parent} {{\n{body}\n}}\n', encoding='utf-8')
            sources.append(path)
        subprocess.run(['javac', '--release', '8', '-encoding', 'UTF-8', '-sourcepath', tmp,
                        '-d', tmp, *sources], check=True)
        for case in cases:
            subprocess.run(['java', '-ea', '-cp', tmp, main, case], check=True, timeout=15)


if __name__ == '__main__':
    run(STUBS, SOURCES.copy(), 'BootRetryTest',
        ('core', 'core-disabled', 'core-start-failure', 'actions', 'duplicate', 'wake-recovery', 'concurrent', 'disabled', 'start-failure', 'reject'))
    run(framework(STUBS), [APP / 'daynight/LampObserverService.java', APP / 'daynight/DayNightController.java',
                           HERE / 'LampLifecycleTest.java'], 'LampLifecycleTest',
        ('late', 'send', 'power', 'prefs', 'wake', 'restart', 'disabled'))
