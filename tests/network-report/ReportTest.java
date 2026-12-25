import android.content.Context;
import android.net.*;
import android.provider.Settings.Global;
import com.aion.assistant.tools.NetworkReader;
import com.aion.assistant.tools.NetworkReport;
import com.aion.assistant.tools.NetworkReport.Proxy;
import static android.net.NetworkCapabilities.*;

public class ReportTest {
    static final Context app = new Context();
    static int cases;
    static void check(String... wanted) {
        String result = NetworkReader.read(app);
        for (String text : wanted) assert result.contains(text) : text + " / " + result;
        assert !result.contains("example.invalid") && !result.contains("8080") : result;
        cases++;
    }
    static void saved(Proxy expect, String pac, String host, String port, String legacy) {
        assert NetworkReport.saved(pac, host, port, legacy) == expect;
        cases++;
    }
    public static void main(String[] args) {
        ConnectivityManager cm = app.cm;
        saved(Proxy.NONE, null, null, null, null);
        saved(Proxy.NONE, "", "", "0", ":0");
        saved(Proxy.MANUAL, "", "example.invalid", "8080", null);
        saved(Proxy.MANUAL, "", null, null, "example.invalid:8080");
        saved(Proxy.PAC, "http://example.invalid/a", "x", "0", ":0");
        saved(Proxy.UNKNOWN, "", "x", "65536", null);
        saved(Proxy.UNKNOWN, "", "x", "0", null);
        saved(Proxy.UNKNOWN, "", null, null, "malformed");
        saved(Proxy.UNKNOWN, "", null, "8080", null);
        check("未检测到默认网络", "先连接热点");
        cm.net = new Network();
        check("网络状态未知");
        cm.caps = new NetworkCapabilities();
        cm.caps.flags = TRANSPORT_WIFI;
        check("Wi-Fi", "尚未验证", "未验证不代表断网");
        cm.proxy = new ProxyInfo();
        Global.data.put("http_proxy", "example.invalid:8080");
        check("尚未验证", "默认代理：手动", "确认代理服务");
        cm.caps.flags |= NET_CAPABILITY_VALIDATED;
        check("已验证联网", "默认代理：手动");
        cm.proxy.pac = new Uri();
        check("自动配置", "有全局代理记录");
        cm.proxy = null;
        check("未检测到默认代理", "不一致");
        Global.data.put("http_proxy", ":0");
        check("系统已验证联网", "未检测到默认代理", "在该应用内重试");
        cm.caps.flags = TRANSPORT_CELLULAR | NET_CAPABILITY_CAPTIVE_PORTAL;
        check("移动网络", "可能需要登录", "先完成网络登录");
        cm.caps.flags = TRANSPORT_VPN | TRANSPORT_WIFI;
        check("VPN", "尚未验证");
        cm.caps.flags = TRANSPORT_ETHERNET;
        Global.denied = true;
        check("有线网络", "全局设置未确认");
        cm.changing = true;
        check("网络状态未知", "默认代理状态未知");
        Global.denied = false;
        Global.data.put("http_proxy", "example.invalid:8080");
        check("默认代理状态未知", "有全局代理记录", "部分信息无法确认");
        cm.denied = true;
        check("网络状态未知", "有全局代理记录", "部分信息无法确认");
        Global.denied = true;
        check("网络状态未知", "默认代理状态未知", "全局设置未确认");
        System.out.println("PASS network-report cases=" + cases);
    }
}
