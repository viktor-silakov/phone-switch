import android.net.LocalServerSocket;
import android.net.LocalSocket;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.UnknownHostException;

/** Relays TCP from the USB-connected computer (adb forward or adb exec-out) to hosts of the hotspot. */
final class Bridge {
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static volatile PhoneSwitch.Watch sharedWatch;

    /** With host == null it speaks SOCKS5, otherwise every connection goes to host:port. */
    static int run(String socketName, String host, int port, File settingsFile) throws Exception {
        InetAddress fixed = null;
        if (host != null) {
            fixed = resolveTarget(host, settingsFile);
            requireHotspotHost(fixed);
        }
        final InetAddress targetAddr = fixed;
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
            new Thread(() -> serve(client, targetAddr, port, settingsFile)).start();
        }
    }

    /** Zero-sudo stdio TCP relay for SSH ProxyCommand over "adb exec-out". */
    static int dial(String host, int port, File settingsFile) throws Exception {
        InetAddress address = resolveTarget(host, settingsFile);
        requireHotspotHost(address);
        try (Socket target = new Socket()) {
            target.connect(new InetSocketAddress(address, port), CONNECT_TIMEOUT_MS);
            target.setTcpNoDelay(true);
            Thread up = new Thread(() -> {
                try { pump(System.in, target.getOutputStream()); target.shutdownOutput(); }
                catch (IOException e) { close(target); }
            });
            up.start();
            try { pump(target.getInputStream(), System.out); up.join(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        return 0;
    }

    private static void serve(LocalSocket client, InetAddress targetAddr, int port, File settingsFile) {
        try (LocalSocket c = client; Socket target = new Socket()) {
            if (targetAddr != null) target.connect(new InetSocketAddress(targetAddr, port), CONNECT_TIMEOUT_MS);
            else if (!socks(c, target, settingsFile)) return;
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

    /** Minimal SOCKS5 (RFC 1928): no authentication, CONNECT, IPv4 or a hotspot hostname/label (.ps / .local). */
    private static boolean socks(LocalSocket c, Socket target, File settingsFile) throws IOException {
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
                    : resolveTarget(new String(raw, "US-ASCII"), settingsFile);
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

    /** Resolves an IPv4 literal, persistent label (name.<mac>), or DHCP hostname (accepts .ps / .local suffixes). */
    private static InetAddress resolveTarget(String host, File settingsFile) throws IOException {
        if (host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return InetAddress.getByName(host);
        String ip = lookupClient(host, settingsFile);
        if (ip != null) return InetAddress.getByName(ip);
        try {
            return InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            throw new UnknownHostException("hotspot host not found: " + host);
        }
    }

    private static String lookupClient(String host, File settingsFile) {
        try {
            PhoneSwitch.Watch w = watch();
            Settings s = settingsFile != null && settingsFile.isFile() ? Settings.read(settingsFile) : new Settings();
            return s.resolveHost(host, w.clients());
        } catch (Exception e) {
            return null;
        }
    }

    private static PhoneSwitch.Watch watch() throws Exception {
        if (sharedWatch != null) return sharedWatch;
        synchronized (Bridge.class) {
            if (sharedWatch == null) {
                PhoneSwitch.Watch w = PhoneSwitch.openWatch();
                Thread.sleep(1200);
                sharedWatch = w;
            }
            return sharedWatch;
        }
    }

    /** The bridge must not become a way into the uplink network or the internet. */
    private static void requireHotspotHost(InetAddress a) throws IOException {
        NetworkInterface ap = PhoneSwitch.hotspot();
        if (ap == null) throw new IOException("the hotspot is off");
        if (a instanceof Inet4Address) {
            for (InterfaceAddress own : ap.getInterfaceAddresses()) {
                if (!(own.getAddress() instanceof Inet4Address)) continue;
                if (isInSubnet((Inet4Address) a, (Inet4Address) own.getAddress(), own.getNetworkPrefixLength())) return;
            }
        }
        throw new SecurityException(a.getHostAddress() + " is not in the hotspot network");
    }

    static boolean isInSubnet(Inet4Address target, Inet4Address ifaceAddr, short prefixLen) {
        if (prefixLen <= 0) return true;
        if (prefixLen >= 32) return target.equals(ifaceAddr);
        int shift = 32 - prefixLen;
        return (toInt(ifaceAddr) >>> shift) == (toInt(target) >>> shift);
    }

    private static int toInt(InetAddress a) { return java.nio.ByteBuffer.wrap(a.getAddress()).getInt(); }

    private static void pump(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        for (int n; (n = in.read(buffer)) >= 0; ) { out.write(buffer, 0, n); out.flush(); }
    }

    private static void close(Socket s) { try { s.close(); } catch (IOException ignored) { } }
}
