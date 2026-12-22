import android.net.TetheringManager;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A password-protected web page for hosts of the hotspot. Listens on the hotspot address only. */
final class Panel {
    private static final String NAME = "phoneswitch.local";
    private static final int PORT = 8080, MAX_HEAD = 16 * 1024;
    private final TetheringManager tethering;
    private final PhoneSwitch.Watch watch;
    private final byte[] login;
    private final String[] hotspot;
    private final byte[] page;
    private final ExecutorService workers = Executors.newFixedThreadPool(8);
    private final AtomicBoolean busy = new AtomicBoolean();

    /** The config file holds secrets, so it is deleted as soon as it is read. Lines: panel password, hotspot settings. */
    static int run(TetheringManager tethering, String configPath, String pagePath) throws Exception {
        List<String> lines = new ArrayList<>();
        File config = new File(configPath);
        try (BufferedReader in = new BufferedReader(new FileReader(config))) {
            for (String l; (l = in.readLine()) != null; ) lines.add(l);
        } finally {
            config.delete();
        }
        byte[] page = java.nio.file.Files.readAllBytes(new File(pagePath).toPath());
        new Panel(tethering, lines.get(0), lines.subList(1, 6).toArray(new String[0]), page).serve();
        return 0;
    }

    private Panel(TetheringManager tethering, String password, String[] hotspot, byte[] page) throws Exception {
        this.tethering = tethering;
        this.watch = new PhoneSwitch.Watch(tethering);
        this.login = ("Basic " + Base64.getEncoder().encodeToString(("admin:" + password).getBytes(StandardCharsets.UTF_8)))
                .getBytes(StandardCharsets.UTF_8);
        this.hotspot = hotspot;
        this.page = page;
    }

    /** The hotspot address changes when Android recreates the interface, so follow it. */
    private void serve() throws InterruptedException {
        while (true) {
            Inet4Address address = hotspotAddress();
            if (address != null) {
                try (ServerSocket server = new ServerSocket()) {
                    server.setReuseAddress(true);
                    server.bind(new InetSocketAddress(address, PORT), 16);
                    server.setSoTimeout(2000);
                    MdnsName mdns = null;
                    try {
                        mdns = new MdnsName(NAME, NetworkInterface.getByName("ap0"), address);
                    } catch (IOException e) {
                        System.err.println("mdns: " + e.getMessage()); // the panel still works by address
                    }
                    try {
                        System.out.println("panel=" + address.getHostAddress() + ":" + PORT);
                        System.out.flush();
                        while (address.equals(hotspotAddress())) {
                            try {
                                Socket s = server.accept();
                                workers.execute(() -> handle(s, address));
                            } catch (java.net.SocketTimeoutException ignored) { }
                        }
                    } finally {
                        if (mdns != null) mdns.close();
                    }
                } catch (IOException e) {
                    System.err.println("panel: " + e.getMessage());
                }
            }
            Thread.sleep(1000);
        }
    }

    private static Inet4Address hotspotAddress() {
        try {
            NetworkInterface ap = NetworkInterface.getByName("ap0");
            if (ap != null) for (InetAddress a : Collections.list(ap.getInetAddresses())) if (a instanceof Inet4Address) return (Inet4Address) a;
        } catch (IOException ignored) { }
        return null;
    }

    private void handle(Socket socket, Inet4Address address) {
        try (Socket s = socket) {
            s.setSoTimeout(5000);
            String[] head = readHead(s.getInputStream()).split("\r\n");
            String[] request = head[0].split(" ");
            if (request.length < 3) return;
            String host = "", authorization = "", origin = "", action = "";
            for (int i = 1; i < head.length; i++) {
                int colon = head[i].indexOf(':');
                if (colon < 0) continue;
                String value = head[i].substring(colon + 1).trim();
                switch (head[i].substring(0, colon).toLowerCase(Locale.ROOT)) {
                    case "host": host = value.toLowerCase(Locale.ROOT); break;
                    case "authorization": authorization = value; break;
                    case "origin": origin = value.toLowerCase(Locale.ROOT); break;
                    case "x-phone-switch": action = value; break;
                    default:
                }
            }
            OutputStream out = s.getOutputStream();
            // A foreign Host means DNS rebinding: some other site points its name at the phone.
            if (!host.equals(NAME + ":" + PORT) && !host.equals(address.getHostAddress() + ":" + PORT)) {
                respond(out, "421 Misdirected Request", "text/plain", "Unknown host name".getBytes(), "");
                return;
            }
            if (!MessageDigest.isEqual(login, authorization.getBytes(StandardCharsets.UTF_8))) {
                if (!authorization.isEmpty()) Thread.sleep(1000);
                respond(out, "401 Unauthorized", "text/plain; charset=utf-8", "Нужны имя admin и пароль панели".getBytes(StandardCharsets.UTF_8),
                        "WWW-Authenticate: Basic realm=\"PhoneSwitch\", charset=\"UTF-8\"\r\n");
                return;
            }
            String route = request[0] + " " + request[1];
            if (route.equals("GET /")) {
                respond(out, "200 OK", "text/html; charset=utf-8", page, "");
            } else if (route.equals("GET /status")) {
                json(out, "200 OK", status(address));
            } else if (route.equals("POST /restart") || route.equals("POST /stop")) {
                // Other sites cannot send this header, and browsers name them in Origin.
                if (!action.equals("1") || !origin.equals("http://" + host)) {
                    json(out, "403 Forbidden", new JSONObject().put("error", "forbidden"));
                } else if (!busy.compareAndSet(false, true)) {
                    json(out, "409 Conflict", new JSONObject().put("error", "busy"));
                } else {
                    json(out, "202 Accepted", new JSONObject().put("ok", true));
                    boolean again = request[1].equals("/restart");
                    new Thread(() -> change(again), "change").start();
                }
            } else {
                respond(out, "404 Not Found", "text/plain", "Not found".getBytes(), "");
            }
        } catch (IOException | JSONException e) {
            // The browser went away.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void change(boolean startAgain) {
        try {
            Thread.sleep(500); // let the answer reach the browser
            PhoneSwitch.stop(tethering);
            for (int i = 0; startAgain && i < 3; i++) {
                Thread.sleep(4000);
                if (PhoneSwitch.start(tethering, hotspot)) break;
            }
        } catch (Exception e) {
            System.err.println("change: " + e);
        } finally {
            busy.set(false);
        }
    }

    private JSONObject status(Inet4Address address) throws JSONException {
        JSONArray hosts = new JSONArray();
        for (String[] c : watch.clients()) {
            hosts.put(new JSONObject().put("mac", c[0]).put("ip", c[1]).put("name", c[2]));
        }
        String wifi = command("cmd", "wifi", "status");
        Matcher name = Pattern.compile("(?m)^Wifi is connected to \"(.*)\"$").matcher(wifi);
        Matcher level = Pattern.compile("(?m)^  level: (\\d+)").matcher(command("dumpsys", "battery"));
        boolean uplink = name.find();
        return new JSONObject().put("name", hotspot[0]).put("address", address.getHostAddress()).put("hosts", hosts)
                .put("uplink", uplink ? name.group(1) : JSONObject.NULL).put("internet", uplink && internet())
                .put("battery", level.find() ? Integer.parseInt(level.group(1)) : JSONObject.NULL);
    }

    private static boolean internet() {
        String host = "connectivitycheck.gstatic.com";
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, 80), 3000);
            s.setSoTimeout(3000);
            s.getOutputStream().write(("HEAD /generate_204 HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n").getBytes());
            String line = new BufferedReader(new InputStreamReader(s.getInputStream())).readLine();
            return line != null && line.contains(" 204");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static String command(String... argv) {
        try {
            Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
            p.getOutputStream().close();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = p.getInputStream().read(b)) >= 0; ) o.write(b, 0, n);
            return o.toString();
        } catch (IOException e) {
            return "";
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int c, end = 0; end < 4 && (c = in.read()) >= 0; ) {
            if (o.size() > MAX_HEAD) throw new IOException("request is too large");
            o.write(c);
            end = c == (end % 2 == 0 ? '\r' : '\n') ? end + 1 : 0;
        }
        return o.toString();
    }

    private static void json(OutputStream out, String status, JSONObject body) throws IOException {
        respond(out, status, "application/json; charset=utf-8", body.toString().getBytes(StandardCharsets.UTF_8), "");
    }

    private static void respond(OutputStream out, String status, String type, byte[] body, String extra) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length + "\r\n" + extra
                + "Cache-Control: no-store\r\nX-Frame-Options: DENY\r\nX-Content-Type-Options: nosniff\r\n"
                + "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }
}
