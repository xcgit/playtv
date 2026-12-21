package com.ajidou.projectorassistant;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Enumeration;

public class NetUtils {

    public static String getLocalIp(Context context) {
        String ip = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                ConnectivityManager cm = (ConnectivityManager)
                        context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Network network = cm.getActiveNetwork();
                    if (network != null) {
                        LinkProperties lp = cm.getLinkProperties(network);
                        if (lp != null) {
                            for (LinkAddress la : lp.getLinkAddresses()) {
                                InetAddress addr = la.getAddress();
                                if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                                    ip = addr.getHostAddress();
                                    break;
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        if (ip == null) {
            try {
                WifiManager wm = (WifiManager) context.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    WifiInfo info = wm.getConnectionInfo();
                    if (info != null) {
                        int i = info.getIpAddress();
                        if (i != 0) {
                            ip = (i & 0xFF) + "." + ((i >> 8) & 0xFF) + "."
                                    + ((i >> 16) & 0xFF) + "." + ((i >> 24) & 0xFF);
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        if (ip == null) {
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                if (ifaces != null) {
                    for (NetworkInterface ni : Collections.list(ifaces)) {
                        if (!ni.isUp() || ni.isVirtual()) continue;
                        Enumeration<InetAddress> addrs = ni.getInetAddresses();
                        while (addrs.hasMoreElements()) {
                            InetAddress a = addrs.nextElement();
                            if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                                ip = a.getHostAddress();
                                break;
                            }
                        }
                        if (ip != null) break;
                    }
                }
            } catch (Exception ignored) {}
        }
        return ip == null ? "0.0.0.0" : ip;
    }
}
