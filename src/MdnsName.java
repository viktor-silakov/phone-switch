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

/** Answers multicast DNS (RFC 6762) questions for one .local name on the hotspot interface. */
final class MdnsName implements AutoCloseable {
    private static final int PORT = 5353, TTL_SECONDS = 60;
    private static final int TYPE_A = 1, TYPE_NSEC = 47, TYPE_ANY = 255;
    private final String name;
    private final Inet4Address address;
    private final InetSocketAddress group;
    private final MulticastSocket socket;

    MdnsName(String name, NetworkInterface iface, Inet4Address address) throws IOException {
        this.name = name.toLowerCase(Locale.ROOT);
        this.address = address;
        group = new InetSocketAddress(InetAddress.getByAddress(new byte[] {(byte) 224, 0, 0, (byte) 251}), PORT);
        socket = new MulticastSocket(PORT);
        socket.setNetworkInterface(iface);
        socket.setTimeToLive(255);
        socket.joinGroup(group, iface);
        Thread t = new Thread(this::listen, "mdns");
        t.setDaemon(true);
        t.start();
        send(answer(0, null), group); // announce, so that hosts drop an old address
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
        if (length < 12 || (b[2] & 0x80) != 0) return; // responses are not for us
        int questions = u16(b, 4), at = 12;
        for (int i = 0; i < questions; i++) {
            StringBuilder asked = new StringBuilder();
            while (at < length && b[at] != 0) {
                int n = b[at] & 0xff;
                if (n >= 0xc0) { at++; asked.append('*'); break; } // compressed: cannot be our first question
                if (at + 1 + n > length) return;
                asked.append(new String(b, at + 1, n, StandardCharsets.UTF_8)).append('.');
                at += n + 1;
            }
            at++;
            if (at + 4 > length) return;
            int type = u16(b, at);
            at += 4;
            // AAAA also gets an answer: the NSEC record says that only an IPv4 address exists.
            if (asked.toString().toLowerCase(Locale.ROOT).equals(name + ".") && (type == TYPE_A || type == 28 || type == TYPE_ANY)) {
                boolean legacy = from.getPort() != PORT;
                send(answer(legacy ? u16(b, 0) : 0, legacy ? type : null), legacy ? from : group);
                return;
            }
        }
    }

    private byte[] answer(int id, Integer question) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        put16(o, id); put16(o, 0x8400); put16(o, question == null ? 0 : 1); put16(o, 1); put16(o, 0); put16(o, 1);
        if (question != null) { putName(o); put16(o, question); put16(o, 1); }
        int unique = question == null ? 0x8001 : 1; // cache-flush bit, not for plain DNS clients
        putName(o); put16(o, TYPE_A); put16(o, unique); put16(o, 0); put16(o, TTL_SECONDS); put16(o, 4);
        o.write(address.getAddress(), 0, 4);
        int nameLength = name.length() + 2;
        putName(o); put16(o, TYPE_NSEC); put16(o, unique); put16(o, 0); put16(o, TTL_SECONDS); put16(o, nameLength + 3);
        putName(o); o.write(0); o.write(1); o.write(0x40);
        return o.toByteArray();
    }

    private void send(byte[] data, InetSocketAddress to) throws IOException {
        socket.send(new DatagramPacket(data, data.length, to));
    }

    private void putName(ByteArrayOutputStream o) {
        for (String label : name.split("\\.")) {
            byte[] raw = label.getBytes(StandardCharsets.UTF_8);
            o.write(raw.length);
            o.write(raw, 0, raw.length);
        }
        o.write(0);
    }

    private static void put16(ByteArrayOutputStream o, int v) { o.write(v >> 8); o.write(v); }
    private static int u16(byte[] b, int i) { return (b[i] & 0xff) << 8 | b[i + 1] & 0xff; }
}
