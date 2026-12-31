#!/usr/bin/env python3
"""Compile production snapshot reader and rules with minimal Android service doubles."""
import subprocess
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
TOOLS = HERE.parents[1] / 'app/src/main/java/com/aion/assistant/tools'
STUBS = {
'content/ContentResolver': 'public class ContentResolver {}',
'content/Context': '''public class Context {
    public final android.net.ConnectivityManager cm = new android.net.ConnectivityManager();
    public <T> T getSystemService(Class<T> name) { return name.cast(cm); }
    public ContentResolver getContentResolver() { return new ContentResolver(); }
}''',
'provider/Settings': '''public class Settings {
    public static class Global {
        public static final String HTTP_PROXY = "http_proxy";
        public static boolean denied;
        public static final java.util.Map<String,String> data = new java.util.HashMap<>();
        public static String getString(android.content.ContentResolver r, String key) {
            if (denied) throw new SecurityException();
            return data.get(key);
        }
    }
}''',
'net/Uri': 'public class Uri { public static final Uri EMPTY = new Uri(); }',
'net/Network': 'public class Network {}',
'net/NetworkCapabilities': '''public class NetworkCapabilities {
    public static final int TRANSPORT_VPN=1, TRANSPORT_WIFI=2, TRANSPORT_CELLULAR=4,
        TRANSPORT_ETHERNET=8, NET_CAPABILITY_CAPTIVE_PORTAL=16, NET_CAPABILITY_VALIDATED=32;
    public int flags;
    public boolean hasTransport(int bit) { return (flags & bit) != 0; }
    public boolean hasCapability(int bit) { return (flags & bit) != 0; }
}''',
'net/ProxyInfo': '''public class ProxyInfo {
    public Uri pac = Uri.EMPTY;
    public String getHost() { return "example.invalid"; }
    public int getPort() { return 8080; }
    public Uri getPacFileUrl() { return pac; }
}''',
'net/ConnectivityManager': '''public class ConnectivityManager {
    public Network net;
    public NetworkCapabilities caps;
    public ProxyInfo proxy;
    public boolean changing, denied;
    public Network getActiveNetwork() {
        if (denied) throw new SecurityException();
        return changing ? new Network() : net;
    }
    public NetworkCapabilities getNetworkCapabilities(Network n) { return caps; }
    public ProxyInfo getDefaultProxy() { return proxy; }
}''',
}
with tempfile.TemporaryDirectory(prefix='aion-network-report-') as tmp:
    root = Path(tmp)
    for key, body in STUBS.items():
        file = root / 'android' / (key + '.java')
        file.parent.mkdir(exist_ok=True, parents=True)
        file.write_text('package android.' + key.split('/')[0] + ';\n' + body + '\n')
    sources = [TOOLS/'NetworkReader.java', TOOLS/'NetworkReport.java', HERE/'ReportTest.java']
    subprocess.run(['javac', '--release', '8', '-encoding', 'UTF-8', '-d', tmp,
                    *map(str, sources + sorted(root.rglob('*.java')))], check=True)
    subprocess.run(['java', '-ea', '-cp', tmp, 'ReportTest'], check=True)
