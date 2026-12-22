import android.net.LocalServerSocket;
import android.net.LocalSocket;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;

/** Relays TCP from the USB-connected computer (adb forward) to hosts of the hotspot. */
final class Bridge {
    private static final int CONNECT_TIMEOUT_MS = 8000;

    /** With host == null it speaks SOCKS5, otherwise every connection goes to host:port. */
    static int run(String socketName, String host, int port) throws Exception {
        if (host != null) requireHotspotHost(InetAddress.getByName(host));
        LocalServerSocket server = new LocalServerSocket(socketName);
        // adb closes stdin when the computer side stops or the cable is pulled.
        new Thread(() -> {
            try { while (System.in.read() >= 0) { } } catch (IOException ignored) { }
            Runtime.getRuntime().halt(0);
        }).start();
        System.out.println("bridge=ready");
        System.out.flush();
        while (true) {
            LocalSocket client = server.accept();
            new Thread(() -> serve(client, host, port)).start();
        }
    }

    private static void serve(LocalSocket client, String host, int port) {
        try (LocalSocket c = client; Socket target = new Socket()) {
            if (host != null) target.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            else if (!socks(c, target)) return;
            target.setTcpNoDelay(true);
            Thread up = new Thread(() -> {
                try { pump(c.getInputStream(), target.getOutputStream()); target.shutdownOutput(); }
                catch (IOException e) { close(target); }
            });
            up.start();
            try { pump(target.getInputStream(), c.getOutputStream()); c.shutdownOutput(); up.join(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        } catch (IOException e) {
            System.err.println("bridge: " + e.getMessage());
        }
    }

    /** Minimal SOCKS5 (RFC 1928): no authentication, CONNECT, IPv4 or a host name. */
    private static boolean socks(LocalSocket c, Socket target) throws IOException {
        DataInputStream in = new DataInputStream(c.getInputStream());
        OutputStream out = c.getOutputStream();
        if (in.readUnsignedByte() != 5) return false;
        in.readFully(new byte[in.readUnsignedByte()]);
        out.write(new byte[] {5, 0});
        in.readUnsignedByte();
        int command = in.readUnsignedByte();
        in.readUnsignedByte();
        int type = in.readUnsignedByte();
        byte[] raw = new byte[type == 1 ? 4 : type == 3 ? in.readUnsignedByte() : 16];
        in.readFully(raw);
        int port = in.readUnsignedShort();
        if (command != 1) return reply(out, 7);
        if (type != 1 && type != 3) return reply(out, 8);
        try {
            InetAddress address = type == 1 ? InetAddress.getByAddress(raw)
                    : InetAddress.getByName(new String(raw, "US-ASCII"));
            requireHotspotHost(address);
            target.connect(new InetSocketAddress(address, port), CONNECT_TIMEOUT_MS);
        } catch (SecurityException e) {
            return reply(out, 2);
        } catch (IOException e) {
            return reply(out, 4);
        }
        reply(out, 0);
        return true;
    }

    private static boolean reply(OutputStream out, int code) throws IOException {
        out.write(new byte[] {5, (byte) code, 0, 1, 0, 0, 0, 0, 0, 0});
        return false;
    }

    /** The bridge must not become a way into the uplink network or the internet. */
    private static void requireHotspotHost(InetAddress a) throws IOException {
        NetworkInterface ap = NetworkInterface.getByName("ap0");
        if (ap == null) throw new IOException("the hotspot is off");
        if (a instanceof Inet4Address) {
            for (InterfaceAddress own : ap.getInterfaceAddresses()) {
                if (!(own.getAddress() instanceof Inet4Address)) continue;
                int shift = 32 - own.getNetworkPrefixLength();
                if (toInt(own.getAddress()) >>> shift == toInt(a) >>> shift) return;
            }
        }
        throw new SecurityException(a.getHostAddress() + " is not in the hotspot network");
    }

    private static int toInt(InetAddress a) { return java.nio.ByteBuffer.wrap(a.getAddress()).getInt(); }

    private static void pump(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        for (int n; (n = in.read(buffer)) >= 0; ) { out.write(buffer, 0, n); out.flush(); }
    }

    private static void close(Socket s) { try { s.close(); } catch (IOException ignored) { } }
}
