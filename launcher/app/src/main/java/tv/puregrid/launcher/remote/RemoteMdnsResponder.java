package tv.puregrid.launcher.remote;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Answers {@code puregrid-xxxx.local} on the home network, so a phone's saved remote keeps
 * finding the TV after the router hands it a different address (docs/phone-remote.md).
 *
 * This is the small half of Multicast DNS (RFC 6762): only the A record of one name. It listens
 * for queries on the standard mDNS port and answers with the TV's own address. It never probes
 * for name conflicts, which is why the name ends in four random digits chosen once per TV.
 *
 * iOS resolves {@code .local} names itself, and Android 12+ does too in the system resolver;
 * on other Android versions Chrome may not, and some routers filter multicast — the numeric
 * address is always shown next to the name, and a fixed address in the router is the fallback.
 * Any failure here only leaves the name unanswered.
 */
final class RemoteMdnsResponder {
    static final String GROUP = "224.0.0.251";
    static final int PORT = 5353;
    /** How long a phone may remember the answer: short, so an address change is picked up. */
    static final int TTL_SECONDS = 120;
    private static final int TYPE_A = 1, TYPE_ANY = 255, CLASS_IN = 1;

    final String hostName;
    /** Replaced on a network change; the responder loop reads a snapshot each time it answers. */
    private volatile List<String> addresses;
    private volatile MulticastSocket socket;
    private WifiManager.MulticastLock lock;
    private volatile boolean running;

    RemoteMdnsResponder(String hostName, List<String> ipv4) {
        this.hostName = hostName;
        this.addresses = new ArrayList<>(ipv4);
    }

    /** Starts listening; false when the port cannot be opened (nothing else changes then). */
    boolean start(Context ctx) {
        // A previous instance may have died while its socket was held; never start with stale state.
        addresses = new ArrayList<>(addresses);
        running = false;
        try {
            InetAddress group = InetAddress.getByName(GROUP);
            MulticastSocket s = new MulticastSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(PORT));
            s.joinGroup(group);
            s.setSoTimeout(5000);
            socket = s;
        } catch (IOException | RuntimeException e) {
            Log.w(RemoteControlService.TAG, "mDNS listener not opened: " + e);
            return false;
        }
        // On Wi-Fi, Android's driver drops multicast packets unless an app holds this lock.
        try {
            WifiManager wifi = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                lock = wifi.createMulticastLock("puregrid-mdns");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
        } catch (RuntimeException e) {
            lock = null;
        }
        running = true;
        Thread thread = new Thread(this::loop, "puregrid-mdns");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    /** The TV got a new address (or a new network): answer with it from now on. */
    void updateAddresses(List<String> ipv4) {
        addresses = new ArrayList<>(ipv4);
    }

    /** Current answer addresses; package-visible so the no-network test can check they are cleared. */
    List<String> addressesSnapshot() {
        return new ArrayList<>(addresses);
    }

    /** True while the multicast listener is still alive. */
    boolean isRunning() {
        return running;
    }

    void stop() {
        running = false;
        releaseResources(socket);
    }

    private void loop() {
        MulticastSocket s = socket;
        if (s == null) return;
        byte[] buf = new byte[1500];
        while (running) {
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            try {
                s.receive(packet);
            } catch (SocketTimeoutException e) {
                continue;   // the timeout is only there so "stop" is noticed on a quiet network
            } catch (IOException | RuntimeException e) {
                // The socket died (network switch, Wi-Fi down, firmware): release everything so
                // the service can start a fresh responder when addresses come back.
                Log.w(RemoteControlService.TAG, "mDNS socket lost: " + e);
                break;
            }
            byte[] answer = answerFor(buf, packet.getLength(), hostName, addresses);
            if (answer == null) continue;
            try {
                // Both ways: unicast reaches the phone across whatever the router does to
                // multicast; multicast is what the standard asks for and lets a phone that asked
                // a moment earlier learn the address too.
                packet.setData(answer, 0, answer.length);
                s.send(packet);
                s.send(new DatagramPacket(answer, answer.length, InetAddress.getByName(GROUP), PORT));
            } catch (IOException | RuntimeException e) {
                Log.w(RemoteControlService.TAG, "mDNS answer not sent: " + e);
            }
        }
        // A normal stop() already cleared these; doing it here is what makes a failed socket
        // restartable instead of leaving `running == true` with a dead socket.
        running = false;
        releaseResources(s);
    }

    /** Closes the socket and the Wi-Fi multicast lock; safe to call twice. */
    private void releaseResources(MulticastSocket s) {
        if (s != null) {
            try { s.close(); } catch (RuntimeException ignored) { /* already gone */ }
        }
        if (socket == s) socket = null;
        WifiManager.MulticastLock l = lock;
        lock = null;
        if (l != null && l.isHeld()) {
            try { l.release(); } catch (RuntimeException ignored) { /* dies with the process */ }
        }
    }

    /**
     * The DNS message answering {@code query} for {@code host}, or null when the query is not
     * about that host. Pure packet code, so the tests check the bytes the network will see.
     */
    static byte[] answerFor(byte[] query, int length, String host, List<String> ipv4) {
        if (ipv4.isEmpty() || length < 12 || length > query.length) return null;
        if ((read16(query, 2) & 0x8000) != 0) return null;   // a response, not a question
        int questions = read16(query, 4);
        if (questions < 1 || questions > 8) return null;
        int offset = 12;
        List<byte[]> answers = new ArrayList<>();
        for (int i = 0; i < questions; i++) {
            int[] after = new int[1];
            String name = readName(query, offset, after);
            if (name == null || after[0] + 4 > length) return null;
            int type = read16(query, after[0]);
            int qClass = read16(query, after[0] + 2);
            offset = after[0] + 4;
            boolean asksForHost = name.equalsIgnoreCase(host)
                    && (type == TYPE_A || type == TYPE_ANY)
                    && (qClass & 0x7FFF) == CLASS_IN;
            if (!asksForHost) continue;
            for (String ip : ipv4) {
                byte[] rdata = parseIpv4(ip);
                if (rdata != null) answers.add(rdata);
            }
        }
        if (answers.isEmpty()) return null;
        // A query that carries an id comes from the old one-off-port style and needs the id back;
        // real mDNS queries use 0 and so does the answer.
        return build(read16(query, 0), host, answers);
    }

    /** The response: header, the question about the host, then one A record per address. */
    private static byte[] build(int id, String host, List<byte[]> addresses) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write16(out, id);
        write16(out, 0x8400);            // response, authoritative
        write16(out, 1);                 // one question
        write16(out, addresses.size()); // answer records
        write16(out, 0);
        write16(out, 0);
        writeName(out, host);            // starts at offset 12
        write16(out, TYPE_A);
        write16(out, CLASS_IN);
        for (byte[] address : addresses) {
            write16(out, 0xC00C);        // the owner is the name at offset 12: a pointer to it
            write16(out, TYPE_A);
            write16(out, 0x8001);        // class IN with the cache-flush bit
            write32(out, TTL_SECONDS);
            write16(out, 4);
            out.write(address, 0, 4);
        }
        return out.toByteArray();
    }

    /** Reads a possibly compressed name at {@code offset}; {@code after[0]} gets the offset after it. */
    private static String readName(byte[] m, int offset, int[] after) {
        StringBuilder name = new StringBuilder();
        int at = offset;
        boolean jumped = false;
        int jumps = 0;
        while (true) {
            if (at >= m.length) return null;
            int len = m[at] & 0xFF;
            if (len == 0) {
                at++;
                break;
            }
            if ((len & 0xC0) == 0xC0) {
                if (at + 1 >= m.length || ++jumps > 8) return null;
                if (!jumped) after[0] = at + 2;   // the question continues after the first pointer
                jumped = true;
                at = ((len & 0x3F) << 8) | (m[at + 1] & 0xFF);
                continue;
            }
            if (len > 63 || at + 1 + len > m.length) return null;
            if (name.length() > 0) name.append('.');
            name.append(new String(m, at + 1, len, StandardCharsets.UTF_8));
            at += 1 + len;
        }
        if (!jumped) after[0] = at;
        return name.toString();
    }

    private static void writeName(ByteArrayOutputStream out, String name) {
        for (String label : name.split("\\.")) {
            byte[] bytes = label.getBytes(StandardCharsets.UTF_8);
            out.write(bytes.length);
            out.write(bytes, 0, bytes.length);
        }
        out.write(0);
    }

    /** "192.168.1.5" as four bytes, or null when it is not an IPv4 literal. */
    static byte[] parseIpv4(String text) {
        if (text == null) return null;
        String[] parts = text.split("\\.");
        if (parts.length != 4) return null;
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            try {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) return null;
                out[i] = (byte) v;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    private static int read16(byte[] m, int offset) {
        if (offset + 2 > m.length) return -1;
        return ((m[offset] & 0xFF) << 8) | (m[offset + 1] & 0xFF);
    }

    private static void write16(ByteArrayOutputStream out, int value) {
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void write32(ByteArrayOutputStream out, int value) {
        write16(out, value >>> 16);
        write16(out, value & 0xFFFF);
    }
}
