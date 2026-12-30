import android.net.TetheringManager;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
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
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A password-protected web page for hosts of the hotspot. Listens on the hotspot address only. */
final class Panel {
    private static final String NAME = "phoneswitch.local", COOKIE = "phoneswitch";
    private static final int PORT = 8080, APP_PORT = 8081, MAX_HEAD = 16 * 1024, MAX_BODY = 16 * 1024;
    private static final long SESSION_MS = TimeUnit.DAYS.toMillis(30), LOCK_MS = 60_000;
    private static final String[] EDITABLE = {"ssid", "password", "band", "security", "hidden", "max_clients", "isolation", "idle_minutes", "router"};

    private static final class HttpError extends Exception {
        final int code;
        HttpError(int code, String message) { super(message); this.code = code; }
    }

    private final TetheringManager tethering;
    private final PhoneSwitch.Watch watch;
    private final File file;
    private final byte[] page;
    private final ExecutorService workers = Executors.newFixedThreadPool(8);
    private final AtomicBoolean busy = new AtomicBoolean();
    private final Map<String, Long> sessions = new ConcurrentHashMap<>();
    private final Map<String, long[]> failures = new HashMap<>(); // address -> {count, locked until}
    private final Deque<JSONObject> events = new ArrayDeque<>();
    private volatile Settings settings;
    private volatile boolean internet;
    private static final String MOBILE = "Mobile data";
    private volatile String uplink = "";
    private volatile int uplinkMhz, hotspotMhz, level = -1, temperature;
    private volatile long resumeAt;

    static int run(TetheringManager tethering, File dir) throws Exception {
        new Panel(tethering, new File(dir, "settings"), Files.readAllBytes(new File(dir, "panel.html").toPath())).serve();
        return 0;
    }

    private Panel(TetheringManager tethering, File file, byte[] page) throws Exception {
        this.tethering = tethering;
        this.watch = new PhoneSwitch.Watch(tethering);
        this.file = file;
        this.page = page;
        this.settings = Settings.read(file);
        if (settings.get("panel_password").isEmpty()) throw new IllegalStateException("no panel password");
        event("Panel started");
        Thread t = new Thread(this::monitor, "monitor");
        t.setDaemon(true);
        t.start();
        Thread app = new Thread(this::serveApp, "app");
        app.setDaemon(true);
        app.start();
    }

    /** The app on the phone uses loopback, so it also works while the hotspot is off. It proves itself with app_token. */
    private void serveApp() {
        try (ServerSocket server = new ServerSocket(APP_PORT, 16, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}))) {
            while (true) {
                Socket s = server.accept();
                workers.execute(() -> handle(s, null));
            }
        } catch (IOException e) {
            System.err.println("app: " + e.getMessage());
        }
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
                        mdns = new MdnsName(NAME, NetworkInterface.getByInetAddress(address), address, this::resolveMdnsHost);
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

    private Inet4Address resolveMdnsHost(String fqdn) {
        if (!fqdn.endsWith(".local")) return null;
        String ip = settings.resolveHost(fqdn, watch.clients());
        if (ip == null) return null;
        try {
            InetAddress a = InetAddress.getByName(ip);
            return a instanceof Inet4Address ? (Inet4Address) a : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static Inet4Address hotspotAddress() {
        NetworkInterface ap = PhoneSwitch.hotspot();
        if (ap != null) for (InetAddress a : Collections.list(ap.getInetAddresses())) if (a instanceof Inet4Address) return (Inet4Address) a;
        return null;
    }

    // ---------------------------------------------------------------- background state and events

    private void monitor() {
        Map<String, String> known = new HashMap<>();
        Boolean hadInternet = null;
        String hadUplink = null;
        int misses = 0;
        for (int tick = 0; ; tick++) {
            try {
                Map<String, String> now = new HashMap<>();
                for (String[] c : watch.clients()) now.put(c[0], label(c));
                for (String mac : now.keySet()) if (!known.containsKey(mac)) event("Connected: " + now.get(mac));
                for (String mac : known.keySet()) if (!now.containsKey(mac)) event("Disconnected: " + known.get(mac));
                known = now;
                if (tick % 3 == 0) {
                    readUplink();
                    boolean reached = checkInternet();
                    misses = reached ? 0 : misses + 1;
                    boolean ok = reached || internet && misses < 3; // a busy mobile link drops some connections
                    if (ok && uplink.isEmpty()) uplink = MOBILE;
                    if (hadUplink != null && !hadUplink.equals(uplink)) event(uplink.isEmpty() ? "Uplink lost" : "Uplink: " + uplink);
                    if (hadInternet != null && hadInternet != ok) event(ok ? "Internet online" : "Internet offline");
                    hadUplink = uplink;
                    hadInternet = internet = ok;
                    String battery = command("dumpsys", "battery");
                    level = find(battery, "(?m)^  level: (\\d+)", -1);
                    temperature = find(battery, "(?m)^  temperature: (\\d+)", 0);
                }
                if (tick % 12 == 0 || hotspotMhz == 0 && hotspotAddress() != null) readHotspotFrequency(); // unknown right after a start
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                System.err.println("monitor: " + e);
            }
        }
    }

    private void readUplink() {
        String wifi = command("cmd", "wifi", "status");
        Matcher name = Pattern.compile("(?m)^Wifi is connected to \"(.*)\"$").matcher(wifi);
        String wifiName = name.find() ? name.group(1) : "";
        uplink = wifiName.isEmpty() && internet ? MOBILE : wifiName;
        uplinkMhz = wifiName.isEmpty() ? 0 : find(wifi, "Frequency: (\\d+)MHz", 0);
    }

    private void readHotspotFrequency() {
        int mhz = 0;
        Matcher m = Pattern.compile("SoftApInfo\\{bandwidth= \\d+, frequency= (\\d+)").matcher(command("dumpsys", "wifi"));
        while (m.find()) mhz = Integer.parseInt(m.group(1));
        hotspotMhz = mhz;
    }

    private String label(String[] client) {
        String own = settings.get("name." + client[0]);
        return !own.isEmpty() ? own : !client[2].isEmpty() ? client[2] : client[0];
    }

    private void event(String text) {
        synchronized (events) {
            try { events.addFirst(new JSONObject().put("time", System.currentTimeMillis()).put("text", text)); } catch (JSONException ignored) { }
            while (events.size() > 100) events.removeLast();
        }
    }

    // ---------------------------------------------------------------- HTTP

    /** listening is the hotspot address, or null for the app on loopback. */
    private void handle(Socket socket, Inet4Address listening) {
        try (Socket s = socket) {
            s.setSoTimeout(5000);
            InputStream in = s.getInputStream();
            String[] head = readHead(in).split("\r\n");
            String[] request = head[0].split(" ");
            if (request.length < 3) return;
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < head.length; i++) {
                int colon = head[i].indexOf(':');
                if (colon > 0) headers.put(head[i].substring(0, colon).toLowerCase(Locale.ROOT), head[i].substring(colon + 1).trim());
            }
            OutputStream out = s.getOutputStream();
            String host = headers.getOrDefault("host", "").toLowerCase(Locale.ROOT);
            boolean app = listening == null;
            // A foreign Host means DNS rebinding: some other site points its name at the phone.
            if (app ? !host.equals("127.0.0.1:" + APP_PORT) : !host.equals(NAME + ":" + PORT) && !host.equals(listening.getHostAddress() + ":" + PORT)) {
                respond(out, 421, "text/plain", "Unknown host name".getBytes(), "");
                return;
            }
            if (!app && request[0].equals("GET") && request[1].equals("/")) {
                respond(out, 200, "text/html; charset=utf-8", page, ""); // the page itself has no data
                return;
            }
            try {
                JSONObject body = new JSONObject();
                if (app) {
                    String secret = settings.get("app_token");
                    if (secret.isEmpty() || !same(headers.getOrDefault("authorization", ""), "Bearer " + secret)) throw new HttpError(401, "App is not linked to the switch");
                    if (request[0].equals("POST")) body = readBody(in, headers.get("content-length"));
                    json(out, 200, route(request[0] + " " + request[1], body, ""));
                    return;
                }
                if (request[0].equals("POST")) {
                    // Other sites cannot send this header, and browsers name them in Origin.
                    if (!headers.getOrDefault("x-phone-switch", "").equals("1")
                            || !headers.getOrDefault("origin", "").toLowerCase(Locale.ROOT).equals("http://" + host)) throw new HttpError(403, "Cross-origin request rejected");
                    body = readBody(in, headers.get("content-length"));
                }
                String client = s.getInetAddress().getHostAddress(), token = cookie(headers.getOrDefault("cookie", ""));
                if (request[0].equals("POST") && request[1].equals("/login")) {
                    respond(out, 200, "application/json", "{}".getBytes(), "Set-Cookie: " + COOKIE + "=" + login(body, client)
                            + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + SESSION_MS / 1000 + "\r\n");
                    return;
                }
                Long until = sessions.get(token);
                if (until == null || until < System.currentTimeMillis()) throw new HttpError(401, "Sign in required");
                if (request[1].equals("/logout")) sessions.remove(token);
                json(out, 200, route(request[0] + " " + request[1], body, token));
            } catch (HttpError e) {
                json(out, e.code, new JSONObject().put("error", e.getMessage()));
            } catch (Settings.Invalid e) {
                json(out, 422, new JSONObject().put("error", e.getMessage()).put("field", e.field));
            } catch (JSONException e) {
                json(out, 400, new JSONObject().put("error", "Invalid request"));
            }
        } catch (IOException | JSONException e) {
            // The browser went away.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            System.err.println("request: " + e);
        }
    }

    private String login(JSONObject body, String client) throws HttpError, InterruptedException {
        long now = System.currentTimeMillis();
        synchronized (failures) {
            long[] f = failures.get(client);
            if (f != null && f[1] > now) throw new HttpError(429, "Too many attempts. Wait a minute");
        }
        boolean ok = body.optString("user").trim().equalsIgnoreCase("admin") & same(body.optString("password"), settings.get("panel_password"));
        synchronized (failures) {
            if (ok) {
                failures.remove(client);
            } else {
                long[] f = failures.computeIfAbsent(client, k -> new long[2]);
                if (++f[0] >= 5) { f[0] = 0; f[1] = now + LOCK_MS; }
            }
        }
        event((ok ? "Panel login: " : "Failed panel login: ") + client);
        if (!ok) { Thread.sleep(700); throw new HttpError(403, "Invalid username or password"); }
        sessions.values().removeIf(t -> t < now);
        byte[] raw = new byte[24];
        new SecureRandom().nextBytes(raw);
        StringBuilder token = new StringBuilder();
        for (byte b : raw) token.append(String.format("%02x", b));
        sessions.put(token.toString(), now + SESSION_MS);
        return token.toString();
    }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String cookie(String header) {
        for (String c : header.split(";")) if (c.trim().startsWith(COOKIE + "=")) return c.trim().substring(COOKIE.length() + 1);
        return "";
    }

    private JSONObject route(String route, JSONObject body, String token)
            throws HttpError, Settings.Invalid, JSONException, IOException, InterruptedException {
        JSONObject ok = new JSONObject().put("ok", true);
        switch (route) {
            case "GET /status": return status(hotspotAddress());
            case "GET /settings": return editable();
            case "GET /qr": return new JSONObject().put("rows", qr());
            case "GET /access": // everything the app shows; browsers never get the panel password
                if (!token.isEmpty()) throw new HttpError(404, "Unknown endpoint");
                return new JSONObject().put("settings", editable()).put("rows", qr()).put("panelPassword", settings.get("panel_password"));
            case "GET /networks": return networks();
            case "POST /logout": return ok;
            case "POST /settings": {
                Settings next = new Settings(settings);
                boolean changed = false;
                for (String k : EDITABLE) {
                    if (!body.has(k) || body.getString(k).equals(settings.get(k))) continue;
                    next.set(k, body.getString(k));
                    changed = true;
                }
                if (!changed) return ok.put("restart", false);
                change("Hotspot settings updated", next, 0);
                return ok.put("restart", true);
            }
            case "POST /host": {
                String mac = body.getString("mac").toLowerCase(Locale.ROOT);
                Settings next = new Settings(settings);
                if (body.has("name")) next.set("name." + mac, body.getString("name").trim());
                boolean restart = body.has("blocked") && body.getBoolean("blocked") != settings.blocked().contains(mac);
                if (restart) {
                    next.setBlocked(mac, body.getBoolean("blocked"));
                    change((body.getBoolean("blocked") ? "Blocked: " : "Unblocked: ") + mac, next, 0);
                } else {
                    save(next);
                }
                return ok.put("restart", restart);
            }
            case "POST /ping": {
                String ip = body.getString("ip");
                if (!ip.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) throw new HttpError(422, "Invalid IP address");
                Matcher m = Pattern.compile("= [\\d.]+/([\\d.]+)/").matcher(command("ping", "-c", "3", "-i", "0.3", "-W", "2", ip));
                return ok.put("ms", m.find() ? Math.round(Double.parseDouble(m.group(1))) : JSONObject.NULL);
            }
            case "POST /uplink": {
                joinUplink(body);
                return ok;
            }
            case "POST /restart":
                change("Hotspot restart requested", settings, 0);
                return ok;
            case "POST /start":
                if (resumeAt > 0) { resumeAt = 1; return ok; } // ends the pause
                if (hotspotAddress() != null) return ok;
                change("Hotspot start requested", settings, 0);
                return ok;
            case "POST /stop": {
                int minutes = body.optInt("minutes", 0);
                if (minutes < 0 || minutes > 1440) throw new HttpError(422, "Must be between 0 and 1440 minutes");
                change(minutes == 0 ? "Hotspot stopped" : "Hotspot paused for " + minutes + " min", settings, minutes == 0 ? -1 : minutes);
                return ok;
            }
            case "POST /screen-off":
                command("cmd", "power", "sleep"); // "input" is blocked on HyperOS
                return ok;
            case "POST /panel-password": {
                if (!same(body.getString("current"), settings.get("panel_password"))) {
                    Thread.sleep(700);
                    throw new Settings.Invalid("current", "Current password is incorrect");
                }
                Settings next = new Settings(settings);
                next.set("panel_password", body.getString("password"));
                save(next);
                sessions.keySet().removeIf(t -> !t.equals(token));
                event("Panel password changed");
                return ok;
            }
            default: throw new HttpError(404, "Unknown endpoint");
        }
    }

    private JSONObject editable() throws JSONException {
        JSONObject r = new JSONObject();
        for (String k : EDITABLE) r.put(k, settings.get(k));
        return r;
    }

    private JSONArray qr() {
        return new JSONArray(java.util.Arrays.asList(Qr.encode(Qr.wifi(settings.get("ssid"), settings.get("password"), settings.on("hidden")))));
    }

    // ---------------------------------------------------------------- actions

    private synchronized void save(Settings next) throws IOException {
        next.write(file);
        settings = next;
    }

    /** pauseMinutes: 0 restarts at once, more waits first, -1 leaves the hotspot off. */
    private void change(String reason, Settings next, int pauseMinutes) throws HttpError {
        if (!busy.compareAndSet(false, true)) throw new HttpError(409, "Hotspot is already restarting");
        event(reason);
        new Thread(() -> {
            AutoCloseable awake = null;
            try {
                Thread.sleep(500); // let the answer reach the browser
                Settings previous = settings;
                PhoneSwitch.stop(tethering);
                if (pauseMinutes < 0) return;
                if (pauseMinutes > 0) {
                    resumeAt = System.currentTimeMillis() + pauseMinutes * 60_000L;
                    awake = PhoneSwitch.keepAwake();
                    while (System.currentTimeMillis() < resumeAt) Thread.sleep(1000);
                }
                if (startHotspot(next)) {
                    if (next != previous) save(next);
                } else if (next != previous && startHotspot(previous)) {
                    event("Hotspot failed to start with new settings; rolled back");
                } else {
                    event("Hotspot failed to start");
                }
            } catch (Exception e) {
                System.err.println("change: " + e);
                event("Error restarting hotspot");
            } finally {
                resumeAt = 0;
                if (awake != null) try { awake.close(); } catch (Exception ignored) { }
                busy.set(false);
            }
        }, "change").start();
    }

    /** Success means that the interface got its address, not only that Android accepted the request. */
    private boolean startHotspot(Settings s) throws InterruptedException {
        for (int attempt = 0; attempt < 2; attempt++) {
            Thread.sleep(4000);
            try {
                if (!PhoneSwitch.start(tethering, s, uplinkMhz > 4000)) continue;
                for (int i = 0; i < 20; i++) {
                    Thread.sleep(500);
                    if (hotspotAddress() != null) { readHotspotFrequency(); return true; }
                }
                PhoneSwitch.stop(tethering);
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                System.err.println("start: " + (e.getCause() != null ? e.getCause() : e));
                return false; // the settings are not acceptable, a second attempt would not help
            }
        }
        return false;
    }

    private JSONObject networks() throws JSONException, InterruptedException {
        Map<String, Integer> saved = saved();
        command("cmd", "wifi", "start-scan");
        Thread.sleep(3500);
        Map<String, JSONObject> best = new HashMap<>();
        Pattern row = Pattern.compile("^\\s*" + Settings.MAC + "\\s+(\\d+)\\s+(-?\\d+)\\S*\\s+(\\S+)\\s+(.*?)\\s+((?:\\[[^\\]]*\\])+)\\s*$");
        for (String line : command("cmd", "wifi", "list-scan-results").split("\n")) {
            Matcher m = row.matcher(line);
            if (!m.matches() || m.group(4).isEmpty() || m.group(4).equals(settings.get("ssid"))) continue;
            if (m.group(3).startsWith(">") || Double.parseDouble(m.group(3).replace(',', '.')) > 180) continue; // out of range by now
            String ssid = m.group(4), flags = m.group(5);
            int rssi = Integer.parseInt(m.group(2));
            if (best.containsKey(ssid) && best.get(ssid).getInt("rssi") >= rssi) continue;
            String security = flags.contains("PSK") ? "wpa2" : flags.contains("SAE") ? "wpa3" : flags.contains("EAP") ? "eap"
                    : flags.contains("OWE") ? "owe" : flags.contains("WEP") ? "wep" : "open";
            best.put(ssid, new JSONObject().put("ssid", ssid).put("mhz", Integer.parseInt(m.group(1))).put("rssi", rssi)
                    .put("security", security).put("saved", saved.containsKey(ssid)).put("current", ssid.equals(uplink)));
        }
        List<JSONObject> list = new java.util.ArrayList<>(best.values());
        list.sort((a, b) -> b.optInt("rssi") - a.optInt("rssi"));
        return new JSONObject().put("networks", new JSONArray(list));
    }

    private static Map<String, Integer> saved() {
        Map<String, Integer> r = new HashMap<>();
        for (String line : command("cmd", "wifi", "list-networks").split("\n")) {
            Matcher m = Pattern.compile("^(\\d+)\\s+(.*?)\\s{2,}\\S.*$").matcher(line);
            if (m.matches()) r.putIfAbsent(m.group(2), Integer.parseInt(m.group(1)));
        }
        return r;
    }

    private void joinUplink(JSONObject body) throws JSONException, HttpError {
        String ssid = body.getString("ssid"), password = body.optString("password"), security = body.optString("security", "wpa2");
        if (ssid.isEmpty() || ssid.getBytes(StandardCharsets.UTF_8).length > 32) throw new HttpError(422, "Invalid network name");
        if (!security.matches("open|owe|wpa2|wpa3")) throw new HttpError(422, "This security type must be configured on the phone");
        Integer id = password.isEmpty() ? saved().get(ssid) : null;
        if (id != null) {
            try { PhoneSwitch.connect(id); } catch (Exception e) { throw new HttpError(500, "Phone rejected the connect command"); }
        } else if (security.equals("open") || security.equals("owe")) {
            command("cmd", "wifi", "connect-network", ssid, security);
        } else {
            if (password.length() < 8 || password.length() > 63) throw new HttpError(422, "Password must be 8 to 63 characters");
            command("cmd", "wifi", "connect-network", ssid, security, password);
        }
        event("Joining uplink network: " + ssid);
    }

    private JSONObject status(Inet4Address address) throws JSONException, IOException {
        JSONArray hosts = new JSONArray();
        Set<String> present = new HashSet<>();
        List<String> blocked = settings.blocked();
        for (String[] c : watch.clients()) {
            present.add(c[0]);
            hosts.put(host(c[0], c[1], c[2], blocked.contains(c[0])));
        }
        for (String mac : blocked) if (!present.contains(mac)) hosts.put(host(mac, "", "", true));
        long rx = 0, tx = 0;
        NetworkInterface ap = PhoneSwitch.hotspot();
        for (String line : Files.readAllLines(new File("/proc/net/dev").toPath())) {
            String[] f = line.trim().split("[:\\s]+");
            if (ap != null && f[0].equals(ap.getName())) { rx = Long.parseLong(f[1]); tx = Long.parseLong(f[9]); }
        }
        JSONArray log = new JSONArray();
        synchronized (events) { for (Iterator<JSONObject> i = events.iterator(); i.hasNext(); ) log.put(i.next()); }
        double uptime = Double.parseDouble(new String(Files.readAllBytes(new File("/proc/uptime").toPath())).split(" ")[0]);
        return new JSONObject().put("name", settings.get("ssid")).put("address", address == null ? "" : address.getHostAddress())
                .put("running", address != null).put("busy", busy.get()).put("resumeAt", resumeAt).put("hosts", hosts)
                .put("uplink", uplink).put("uplinkMhz", uplinkMhz).put("hotspotMhz", hotspotMhz).put("internet", internet)
                .put("battery", level).put("temperature", temperature / 10.0).put("uptime", (long) uptime)
                .put("fromHosts", rx).put("toHosts", tx).put("log", log);
    }

    private JSONObject host(String mac, String ip, String name, boolean blocked) throws JSONException {
        String label = settings.get("name." + mac);
        String slug = Settings.normalizeHost(!label.isEmpty() ? label : name);
        return new JSONObject().put("mac", mac).put("ip", ip).put("name", name).put("label", label)
                .put("mdns", !ip.isEmpty() && !slug.isEmpty() && !slug.equals("phoneswitch") ? slug + ".local" : "")
                .put("blocked", blocked);
    }

    // ---------------------------------------------------------------- helpers

    /** Attempts run together and wait through a few retries: a busy mobile link loses many new connections. */
    private static boolean checkInternet() {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        try {
            java.util.List<java.util.concurrent.Callable<Boolean>> attempts = new java.util.ArrayList<>();
            for (String host : new String[] {"connectivitycheck.gstatic.com", "www.google.com", "connectivitycheck.gstatic.com"}) attempts.add(() -> probe(host));
            return pool.invokeAny(attempts, 12, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            System.err.println("internet: " + (e.getCause() != null ? e.getCause().getMessage() : "no answer in 12 s"));
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            pool.shutdownNow();
        }
    }

    private static boolean probe(String host) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, 80), 9000);
            s.setSoTimeout(9000);
            s.getOutputStream().write(("HEAD /generate_204 HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n").getBytes());
            String line = new BufferedReader(new InputStreamReader(s.getInputStream())).readLine();
            if (line == null || !line.contains(" 204")) throw new IOException("unexpected answer");
            return true;
        }
    }

    private static int find(String text, String regex, int otherwise) {
        Matcher m = Pattern.compile(regex).matcher(text);
        return m.find() ? Integer.parseInt(m.group(1)) : otherwise;
    }

    static String command(String... argv) {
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

    private static JSONObject readBody(InputStream in, String length) throws IOException, JSONException, HttpError {
        if (length == null || length.equals("0")) return new JSONObject();
        if (!length.matches("[0-9]{1,5}") || Integer.parseInt(length) > MAX_BODY) throw new HttpError(413, "Request too large");
        byte[] b = new byte[Integer.parseInt(length)];
        new java.io.DataInputStream(in).readFully(b);
        return new JSONObject(new String(b, StandardCharsets.UTF_8));
    }

    private static void json(OutputStream out, int status, JSONObject body) throws IOException {
        respond(out, status, "application/json; charset=utf-8", body.toString().getBytes(StandardCharsets.UTF_8), "");
    }

    private static void respond(OutputStream out, int status, String type, byte[] body, String extra) throws IOException {
        out.write(("HTTP/1.1 " + status + " -\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length + "\r\n" + extra
                + "Cache-Control: no-store\r\nX-Frame-Options: DENY\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: same-origin\r\n"
                + "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; form-action 'none'; base-uri 'none'\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }
}
