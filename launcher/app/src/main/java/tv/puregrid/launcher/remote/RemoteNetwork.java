package tv.puregrid.launcher.remote;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.NetworkCapabilities;
import android.net.Network;
import android.os.Build;
import android.provider.Settings;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/** The TV's addresses on the home network and its name — what the QR code and the screen show. */
final class RemoteNetwork {
    private RemoteNetwork() {}

    /**
     * IPv4 addresses the phone can reach the TV on, best first: the network the TV actually uses
     * (its default network) comes before any other interface it may also have.
     */
    static List<String> ipv4Addresses(Context ctx) {
        List<String> out = new ArrayList<>();
        ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            // The TV's default network is the address the phone will actually reach.
            Network active = cm.getActiveNetwork();
            addLink(out, cm, active);
            // A TV may have Wi-Fi and Ethernet at once; publish both real links, never VPN/virtual.
            Network[] networks = cm.getAllNetworks();
            if (networks != null) {
                for (Network network : networks) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                    if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                    boolean localLink = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
                    if (!localLink) continue;
                    addLink(out, cm, network);
                }
            }
        }
        // Fallback for firmwares that hide links from ConnectivityManager. Strict filters keep
        // link-local, VPN, tunnelled and virtual interfaces out of the advertised answers.
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                while (ifaces.hasMoreElements()) {
                    NetworkInterface n = ifaces.nextElement();
                    if (n.isLoopback() || !n.isUp() || !allowedInterfaceName(n.getName())) continue;
                    Enumeration<InetAddress> addrs = n.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress address = addrs.nextElement();
                        if (address instanceof Inet4Address) addIfRoutable(out, address.getHostAddress());
                    }
                }
            }
        } catch (SocketException ignored) {
            // The active network's address (above) is enough when the interface list is unavailable.
        }
        return out;
    }

    private static void addLink(List<String> out, ConnectivityManager cm, Network network) {
        if (network == null || cm == null) return;
        LinkProperties lp = cm.getLinkProperties(network);
        if (lp == null) return;
        for (LinkAddress a : lp.getLinkAddresses()) {
            InetAddress address = a.getAddress();
            if (address instanceof Inet4Address) addIfRoutable(out, address.getHostAddress());
        }
    }

    /** True for an ordinary Wi-Fi/Ethernet interface name; VPN and virtual names are excluded. */
    static boolean allowedInterfaceName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String bad : new String[]{"vpn", "tun", "tap", "ppp", "wg", "tailscale", "docker",
                "veth", "vmnet", "virtual", "bridge", "incy", "lo"}) {
            if (lower.contains(bad)) return false;
        }
        return lower.startsWith("wlan") || lower.startsWith("eth") || lower.startsWith("en")
                || lower.startsWith("wl");
    }

    /** Only ordinary home-network IPv4 addresses: no loopback, link-local, multicast or public. */
    static boolean isRoutableLocalIPv4(String address) {
        if (address == null) return false;
        String[] p = address.split("\\.");
        if (p.length != 4) return false;
        int[] v = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                v[i] = Integer.parseInt(p[i]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (v[i] < 0 || v[i] > 255) return false;
        }
        if (v[0] == 0 || v[0] == 127 || v[0] >= 224 || (v[0] == 169 && v[1] == 254)) return false;
        return v[0] == 10 || v[0] == 192 && v[1] == 168 || v[0] == 172 && v[1] >= 16 && v[1] <= 31;
    }

    private static void addIfRoutable(List<String> out, String address) {
        if (isRoutableLocalIPv4(address) && !out.contains(address)) out.add(address);
    }

    /** The name the owner gave the TV in its settings, else the model, for the screen and the phone. */
    static String tvName(Context ctx) {
        List<String> candidates = new ArrayList<>();
        try {
            String name = Settings.Global.getString(ctx.getContentResolver(), "device_name");
            if (name != null) candidates.add(name);
        } catch (RuntimeException ignored) {
            // Vendor firmware without that setting: fall through to the next candidate.
        }
        try {
            String name = Settings.Secure.getString(ctx.getContentResolver(), "bluetooth_name");
            if (name != null) candidates.add(name);
        } catch (RuntimeException ignored) {
            // Not every TV has a Bluetooth name either.
        }
        candidates.add(Build.MODEL);
        for (String c : candidates) {
            if (c != null && !c.trim().isEmpty() && !c.trim().equalsIgnoreCase("null")) return c.trim();
        }
        return "PureGrid";
    }

    /**
     * A stable, readable name for the TV on the local network: {@code puregrid-a1b2.local}. It
     * keeps working when the router hands the TV a different address, which is what lets a phone
     * that was paired once find the TV again (docs/phone-remote.md).
     *
     * @param id four hex digits stored once per TV; they tell two PureGrid TVs on one network apart.
     */
    static String localHostName(String id) {
        return "puregrid-" + (id == null ? "" : id.toLowerCase(Locale.ROOT));
    }

    /** The address the QR code leads to. */
    static String url(String address, int port) {
        return "http://" + address + ":" + port + "/";
    }

    /** Four hex digits stored once per TV: the mDNS name survives renames and reboots. */
    static String hostId(Context ctx) {
        android.content.SharedPreferences prefs = ctx.getSharedPreferences(
                RemotePrefs.PREFS, Context.MODE_PRIVATE);
        String id = prefs.getString(RemotePrefs.KEY_HOST_ID, null);
        if (id == null || !RemoteCrypto.isHex(id, 4, 4)) {
            id = RemoteCrypto.randomHex(new java.security.SecureRandom(), 2);
            prefs.edit().putString(RemotePrefs.KEY_HOST_ID, id).apply();
        }
        return id;
    }
}
