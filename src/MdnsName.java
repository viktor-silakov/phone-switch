import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.Function;

/** Answers multicast DNS (RFC 6762) queries on the hotspot interface for the panel name and persistent host labels. */
final class MdnsName implements AutoCloseable {
    private static final int PORT = 5353, TTL_SECONDS = 60;
    private static final int TYPE_A = 1, TYPE_AAAA = 28, TYPE_NSEC = 47, TYPE_ANY = 255;
    private final String primary;
    private final Inet4Address primaryAddress;
    private final Function<String, Inet4Address> lookup;
    private final InetSocketAddress group;
    private final MulticastSocket socket;

    MdnsName(String name, NetworkInterface iface, Inet4Address address, Function<String, Inet4Address> lookup) throws IOException {
        this.primary = name.toLowerCase(Locale.ROOT);
        this.primaryAddress = address;
        this.lookup = lookup;
        group = new InetSocketAddress(InetAddress.getByAddress(new byte[] {(byte) 224, 0, 0, (byte) 251}), PORT);
        socket = new MulticastSocket(PORT);
        socket.setNetworkInterface(iface);
        socket.setTimeToLive(255);
        socket.joinGroup(group, iface);
        Thread t = new Thread(this::listen, "mdns");
        t.setDaemon(true);
        t.start();
        send(answer(primary, primaryAddress, 0, null), group); // announce, so that hosts drop an old address
    }

    @Override public void close() { socket.close(); }

    private void listen() {
        byte[] buffer = new byte[9000];
        while (!socket.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(buffer, buffer.length);
                socket.receive(p);
                handle(buffer, p.getLength(), (InetSocketAddress) p.getSocketAddress());
            } catch (IOException | RuntimeException e) {
                // A malformed packet or a closing socket; the loop condition decides.
            }
        }
    }

    private void handle(byte[] b, int length, InetSocketAddress from) throws IOException {
        byte[] reply = matchQuery(b, length, from.getPort() != PORT, this::resolve);
        if (reply != null) send(reply, from.getPort() != PORT ? from : group);
    }

    private Inet4Address resolve(String fqdn) {
        if (fqdn.equals(primary)) return primaryAddress;
        return lookup == null ? null : lookup.apply(fqdn);
    }

    /** Parses an mDNS query packet and returns an A+NSEC response when a known .local name matches, or null. */
    static byte[] matchQuery(byte[] b, int length, boolean legacy, Function<String, Inet4Address> resolver) {
        if (length < 12 || (b[2] & 0x80) != 0) return null; // responses are not for us
        int questions = u16(b, 4), at = 12;
        for (int i = 0; i < questions; i++) {
            StringBuilder asked = new StringBuilder();
            while (at < length && b[at] != 0) {
                int n = b[at] & 0xff;
                if (n >= 0xc0) { at++; asked.append('*'); break; } // compressed: cannot be our first question
                if (at + 1 + n > length) return null;
                if (asked.length() > 0) asked.append('.');
                asked.append(new String(b, at + 1, n, StandardCharsets.UTF_8));
                at += n + 1;
            }
            at++;
            if (at + 4 > length) return null;
            int type = u16(b, at);
            at += 4;
            if (type != TYPE_A && type != TYPE_AAAA && type != TYPE_ANY) continue;
            String fqdn = asked.toString().toLowerCase(Locale.ROOT);
            Inet4Address addr = resolver.apply(fqdn);
            // AAAA also gets an answer: the NSEC record says that only an IPv4 address exists.
            if (addr != null) return answer(fqdn, addr, legacy ? u16(b, 0) : 0, legacy ? type : null);
        }
        return null;
    }

    static byte[] answer(String fqdn, Inet4Address address, int id, Integer question) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        put16(o, id); put16(o, 0x8400); put16(o, question == null ? 0 : 1); put16(o, 1); put16(o, 0); put16(o, 1);
        if (question != null) { putName(o, fqdn); put16(o, question); put16(o, 1); }
        int unique = question == null ? 0x8001 : 1; // cache-flush bit, not for plain DNS clients
        putName(o, fqdn); put16(o, TYPE_A); put16(o, unique); put16(o, 0); put16(o, TTL_SECONDS); put16(o, 4);
        o.write(address.getAddress(), 0, 4);
        ByteArrayOutputStream wireName = new ByteArrayOutputStream();
        putName(wireName, fqdn);
        byte[] encoded = wireName.toByteArray();
        o.write(encoded, 0, encoded.length);
        put16(o, TYPE_NSEC); put16(o, unique); put16(o, 0); put16(o, TTL_SECONDS); put16(o, encoded.length + 3);
        o.write(encoded, 0, encoded.length); o.write(0); o.write(1); o.write(0x40);
        return o.toByteArray();
    }

    private void send(byte[] data, InetSocketAddress to) throws IOException {
        socket.send(new DatagramPacket(data, data.length, to));
    }

    private static void putName(ByteArrayOutputStream o, String fqdn) {
        for (String label : fqdn.split("\\.")) {
            byte[] raw = label.getBytes(StandardCharsets.UTF_8);
            o.write(raw.length);
            o.write(raw, 0, raw.length);
        }
        o.write(0);
    }

    private static void put16(ByteArrayOutputStream o, int v) { o.write(v >> 8); o.write(v); }
    private static int u16(byte[] b, int i) { return (b[i] & 0xff) << 8 | b[i + 1] & 0xff; }
}
