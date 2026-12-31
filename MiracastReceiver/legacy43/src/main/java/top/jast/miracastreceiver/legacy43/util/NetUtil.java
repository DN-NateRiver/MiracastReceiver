package top.jast.miracastreceiver.legacy43.util;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/** 网络工具：枚举接口 / 取局域网 IPv4 / 取 p2p 接口 /24 前缀（API 18 可用）。 */
public final class NetUtil {
    private NetUtil() {}

    public static String localIpv4() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis == null) return null;
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni.isUp() && !ni.isLoopback() && !ni.getName().startsWith("p2p")) {
                    String ip = firstIpv4(ni);
                    if (ip != null) return ip;
                }
            }
        } catch (SocketException e) {
            Logs.w("Net", "interfaces: " + e);
        }
        return null;
    }

    /** p2p 接口（Wi-Fi Direct 组）的 IPv4 前缀，例如 "192.168.49."；无组时返回 null。 */
    public static String p2pSubnetPrefix() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis == null) return null;
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni.isUp() && ni.getName().startsWith("p2p")) {
                    String ip = firstIpv4(ni);
                    if (ip != null) {
                        int dot = ip.lastIndexOf('.');
                        return ip.substring(0, dot + 1);
                    }
                }
            }
        } catch (SocketException e) {
            Logs.w("Net", "p2p interfaces: " + e);
        }
        return null;
    }

    private static String firstIpv4(NetworkInterface ni) {
        Enumeration<InetAddress> addrs = ni.getInetAddresses();
        while (addrs.hasMoreElements()) {
            InetAddress a = addrs.nextElement();
            if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                return a.getHostAddress();
            }
        }
        return null;
    }

    /** 自检用：列出所有已启用接口及其 IPv4。 */
    public static List<String> describeInterfaces() {
        List<String> out = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis == null) {
                out.add("(no interfaces)");
                return out;
            }
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                StringBuilder sb = new StringBuilder();
                sb.append(ni.getName()).append(ni.isUp() ? " up" : " down");
                String ip = firstIpv4(ni);
                if (ip != null) sb.append("  ").append(ip);
                byte[] mac = ni.getHardwareAddress();
                if (mac != null) {
                    sb.append("  mac=");
                    for (int i = 0; i < mac.length; i++) {
                        if (i > 0) sb.append(':');
                        sb.append(String.format(Locale.US, "%02x", mac[i] & 0xFF));
                    }
                }
                out.add(sb.toString());
            }
        } catch (SocketException e) {
            out.add("error: " + e);
        }
        return out;
    }
}
