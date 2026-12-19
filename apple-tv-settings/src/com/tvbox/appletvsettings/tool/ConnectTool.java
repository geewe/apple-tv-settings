package com.tvbox.appletvsettings.tool;

import android.content.Context;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Looper;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Helper executed via app_process (root) to make the Android framework perform
 * a station connect with its own supplicant/DHCP flow.
 * Args: ssid, password (empty for open), secure ("1"/"0")
 */
public class ConnectTool {
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.out.println("CT usage: ssid pass secure");
            return;
        }
        String ssid = args[0];
        String pass = args[1];
        boolean secure = "1".equals(args[2]);

        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
        WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) { System.out.println("CT no wifimanager"); return; }
        try { wm.setWifiEnabled(true); } catch (Throwable ignore) { }

        WifiConfiguration cfg = new WifiConfiguration();
        cfg.SSID = "\"" + ssid + "\"";
        if (secure) {
            cfg.preSharedKey = "\"" + pass + "\"";
            cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
            cfg.allowedProtocols.set(WifiConfiguration.Protocol.RSN);
            cfg.allowedProtocols.set(WifiConfiguration.Protocol.WPA);
            cfg.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.CCMP);
            cfg.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.TKIP);
            cfg.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.CCMP);
            cfg.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.TKIP);
        } else {
            cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
        }
        System.out.println("CT connecting ssid=" + ssid + " secure=" + secure);

        Class<?> alCls = Class.forName("android.net.wifi.WifiManager$ActionListener");
        Object listener = Proxy.newProxyInstance(alCls.getClassLoader(), new Class<?>[]{alCls},
                new InvocationHandler() {
                    public Object invoke(Object proxy, Method m, Object[] a) {
                        System.out.println("CT listener " + m.getName() + " " + (a == null ? "" : java.util.Arrays.toString(a)));
                        System.out.flush();
                        return null;
                    }
                });
        Method conn = WifiManager.class.getMethod("connect", WifiConfiguration.class, alCls);
        conn.invoke(wm, cfg, listener);
        System.out.println("CT connect invoked");
        System.out.flush();
        Thread.sleep(12000);
        System.out.println("CT done");
        System.exit(0);
    }
}
