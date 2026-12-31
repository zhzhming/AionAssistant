package com.aion.assistant.tools;

import android.content.ContentResolver;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.ProxyInfo;
import android.net.Uri;
import android.provider.Settings;

import com.aion.assistant.tools.NetworkReport.Access;
import com.aion.assistant.tools.NetworkReport.Link;
import com.aion.assistant.tools.NetworkReport.Proxy;

/** Local reads only: no requests, identifiers, logging, setting writes or background monitoring. */
public final class NetworkReader {
    private NetworkReader() {}

    public static String read(Context app) {
        Link link = Link.UNKNOWN;
        Access access = Access.UNKNOWN;
        Proxy active = Proxy.UNKNOWN;
        Proxy stored = Proxy.UNKNOWN;
        try {
            ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
            if (cm != null) {
                Network net = cm.getActiveNetwork();
                NetworkCapabilities caps = net == null ? null : cm.getNetworkCapabilities(net);
                if (net == null) link = Link.NONE;
                if (caps != null) {
                    link = transport(caps);
                    access = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                            ? Access.PORTAL : caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                            ? Access.VALIDATED : Access.UNVERIFIED;
                }
                ProxyInfo proxy = cm.getDefaultProxy();
                if (proxy == null) active = Proxy.NONE;
                else if (proxy.getPacFileUrl() != null && !Uri.EMPTY.equals(proxy.getPacFileUrl())) active = Proxy.PAC;
                else if (proxy.getHost() != null && !proxy.getHost().isEmpty()
                        && proxy.getPort() > 0 && proxy.getPort() <= 65535) active = Proxy.MANUAL;
                if (!java.util.Objects.equals(net, cm.getActiveNetwork())) {
                    link = Link.UNKNOWN;
                    access = Access.UNKNOWN;
                    active = Proxy.UNKNOWN;
                }
            }
        } catch (RuntimeException unavailable) {
            // Never infer offline/direct from a failed or incomplete framework call.
            active = Proxy.UNKNOWN;
        }
        try {
            ContentResolver r = app.getContentResolver();
            stored = NetworkReport.saved(Settings.Global.getString(r, "global_proxy_pac_url"),
                    Settings.Global.getString(r, "global_http_proxy_host"),
                    Settings.Global.getString(r, "global_http_proxy_port"),
                    Settings.Global.getString(r, Settings.Global.HTTP_PROXY));
        } catch (RuntimeException unavailable) {
            // A restricted settings provider does not invalidate ConnectivityManager's snapshot.
        }
        return NetworkReport.render(link, access, active, stored);
    }

    private static Link transport(NetworkCapabilities caps) {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return Link.VPN;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return Link.WIFI;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return Link.CELLULAR;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return Link.ETHERNET;
        return Link.OTHER;
    }
}
