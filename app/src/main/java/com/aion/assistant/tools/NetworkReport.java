package com.aion.assistant.tools;

/** Pure snapshot rule. A configured proxy is not evidence of a broken server. */
public final class NetworkReport {
    public enum Link { NONE, WIFI, CELLULAR, ETHERNET, VPN, OTHER, UNKNOWN }
    public enum Access { VALIDATED, PORTAL, UNVERIFIED, UNKNOWN }
    public enum Proxy { NONE, MANUAL, PAC, UNKNOWN }

    private NetworkReport() {}

    public static Proxy saved(String pac, String host, String port, String legacy) {
        if (present(pac)) return Proxy.PAC;
        if (present(host)) return validPort(port) ? Proxy.MANUAL : Proxy.UNKNOWN;
        if (present(port) && !"0".equals(port)) return Proxy.UNKNOWN;
        if (!present(legacy) || ":0".equals(legacy)) return Proxy.NONE;
        int split = legacy.lastIndexOf(':');
        return split > 0 && validPort(legacy.substring(split + 1)) ? Proxy.MANUAL : Proxy.UNKNOWN;
    }

    private static boolean present(String text) {
        return text != null && !text.trim().isEmpty();
    }

    private static boolean validPort(String value) {
        try {
            int n = Integer.parseInt(value);
            return n > 0 && n <= 65535;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    public static String render(Link link, Access access, Proxy active, Proxy stored) {
        String name;
        switch (link) {
            case WIFI: name = "Wi-Fi"; break;
            case CELLULAR: name = "移动网络"; break;
            case ETHERNET: name = "有线网络"; break;
            case VPN: name = "VPN"; break;
            case OTHER: name = "其他网络"; break;
            case NONE: name = "未检测到默认网络"; break;
            default: name = "网络状态未知";
        }
        if (link != Link.NONE && link != Link.UNKNOWN) {
            switch (access) {
                case VALIDATED: name += " · 系统已验证联网"; break;
                case PORTAL: name += " · 可能需要登录"; break;
                case UNVERIFIED: name += " · 系统尚未验证联网"; break;
                default: name += " · 联网状态未知";
            }
        }
        String proxy;
        switch (active) {
            case MANUAL: proxy = "默认代理：手动"; break;
            case PAC: proxy = "默认代理：自动配置"; break;
            case NONE: proxy = "未检测到默认代理"; break;
            default: proxy = "默认代理状态未知";
        }
        boolean configured = stored == Proxy.PAC || stored == Proxy.MANUAL;
        if (configured && active != stored) proxy += "（有全局代理记录）";
        if (stored == Proxy.UNKNOWN) proxy += "（全局设置未确认）";
        String tip;
        if (link == Link.NONE) tip = "先连接热点或检查移动网络，再点重新检查。";
        else if (access == Access.PORTAL && link != Link.UNKNOWN) tip = "先完成网络登录，再刷新应用。";
        else if (active == Proxy.PAC || active == Proxy.MANUAL)
            tip = "若多个应用无法刷新，请确认代理服务仍在运行。";
        else if (configured && active == Proxy.NONE) tip = "全局记录与当前状态不一致，稍后再查，勿直接删除配置。";
        else if (link == Link.UNKNOWN || active == Proxy.UNKNOWN || stored == Proxy.UNKNOWN || access == Access.UNKNOWN)
            tip = "部分信息无法确认，请稍后重新检查。";
        else if (access == Access.UNVERIFIED) tip = "未验证不代表断网。可打开音乐或地图试一下。";
        else tip = "若只有一个应用无法加载，请先在该应用内重试。";
        return name + "　｜　" + proxy + "\n" + tip;
    }
}
