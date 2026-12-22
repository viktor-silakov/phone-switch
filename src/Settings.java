import android.net.LinkAddress;
import android.net.MacAddress;
import android.net.wifi.SoftApConfiguration;
import android.util.SparseIntArray;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Hotspot and panel settings: "key=value" lines, shared by the command on the computer and the panel. */
final class Settings {
    static final class Invalid extends Exception {
        final String field;
        Invalid(String field, String message) { super(message); this.field = field; }
    }

    private final Map<String, String> values = new LinkedHashMap<>();

    Settings() {
        for (String[] d : new String[][] {{"ssid", "PhoneSwitch"}, {"password", ""}, {"band", "auto"}, {"max_clients", "0"},
                {"router", "auto"}, {"hidden", "0"}, {"security", "wpa2"}, {"idle_minutes", "0"}, {"isolation", "0"},
                {"blocked", ""}, {"panel", "0"}, {"panel_password", ""}, {"app_token", ""}}) values.put(d[0], d[1]);
    }

    Settings(Settings other) { values.putAll(other.values); }

    static Settings read(InputStream in) throws IOException {
        Settings s = new Settings();
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        for (String l; (l = r.readLine()) != null; ) {
            int eq = l.indexOf('=');
            if (eq > 0) s.values.put(l.substring(0, eq), l.substring(eq + 1));
        }
        return s;
    }

    static Settings read(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) { return read(in); }
    }

    /** The directory is private to the shell user. The rename keeps the file whole if the phone dies. */
    void write(File f) throws IOException {
        StringBuilder b = new StringBuilder();
        values.forEach((k, v) -> b.append(k).append('=').append(v).append('\n'));
        File next = new File(f.getPath() + ".new");
        Files.write(next.toPath(), b.toString().getBytes(StandardCharsets.UTF_8));
        next.setReadable(false, false);
        next.setReadable(true, true);
        Files.move(next.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    String get(String key) { return values.getOrDefault(key, ""); }
    boolean on(String key) { return get(key).equals("1"); }
    int number(String key) { return Integer.parseInt(get(key)); }

    void set(String key, String value) throws Invalid {
        String error = problem(key, value);
        if (error != null) throw new Invalid(key, error);
        if (value.isEmpty() && key.startsWith("name.")) values.remove(key); else values.put(key, value);
    }

    private static String problem(String key, String v) {
        if (v.chars().anyMatch(c -> c < 32 || c == 127)) return "Есть недопустимые символы";
        switch (key) {
            case "ssid":
                int bytes = v.getBytes(StandardCharsets.UTF_8).length;
                return bytes >= 1 && bytes <= 32 ? null : "Имя: от 1 до 32 байт. Русская буква занимает 2 байта";
            case "password":
                return v.matches("[ -~]{8,63}") ? null : "Пароль: от 8 до 63 символов, только латиница, цифры и знаки";
            case "panel_password":
                return v.length() >= 8 && v.length() <= 64 ? null : "Пароль: от 8 до 64 символов";
            case "band": return v.matches("auto|2|5") ? null : "Неизвестный диапазон";
            case "security": return v.matches("wpa2|mixed") ? null : "Неизвестная защита";
            case "hidden": case "isolation": case "panel": return v.matches("[01]") ? null : "Нужно 0 или 1";
            case "max_clients": return v.matches("[0-9]|1[0-6]") ? null : "От 0 до 16";
            case "idle_minutes": return v.matches("0|[1-9][0-9]{0,3}") ? null : "От 0 до 9999 минут";
            case "blocked": return v.matches("(" + MAC + "(," + MAC + ")*)?") ? null : "Неверный список устройств";
            case "router": return v.equals("auto") || privateRouter(v) ? null : "Нужен частный адрес, например 192.168.50.1. Последнее число не 0, 2 и не 255";
            default:
                if (key.matches("name\\." + MAC)) return v.length() <= 40 ? null : "Имя: до 40 символов";
                return "Неизвестная настройка";
        }
    }

    static final String MAC = "[0-9a-f]{2}(?::[0-9a-f]{2}){5}";

    private static boolean privateRouter(String v) {
        if (!v.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        int[] n = new int[4];
        for (int i = 0; i < 4; i++) if ((n[i] = Integer.parseInt(v.split("\\.")[i])) > 255) return false;
        boolean isPrivate = n[0] == 10 || n[0] == 192 && n[1] == 168 || n[0] == 172 && n[1] >= 16 && n[1] <= 31;
        return isPrivate && n[3] != 0 && n[3] != 2 && n[3] != 255;
    }

    List<String> blocked() {
        List<String> r = new ArrayList<>();
        for (String m : get("blocked").split(",")) if (!m.isEmpty()) r.add(m);
        return r;
    }

    void setBlocked(String mac, boolean block) throws Invalid {
        List<String> list = blocked();
        list.remove(mac);
        if (block) list.add(mac);
        set("blocked", String.join(",", list));
    }

    SoftApConfiguration hotspot(boolean uplinkOn5Ghz) throws Exception {
        for (String k : new String[] {"ssid", "password", "band", "max_clients", "security", "idle_minutes", "blocked", "router"}) set(k, get(k));
        SoftApConfiguration.Builder b = new SoftApConfiguration.Builder();
        call(b, "setSsid", String.class, get("ssid"));
        b.getClass().getMethod("setPassphrase", String.class, int.class).invoke(b, get("password"),
                get("security").equals("mixed") ? SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION : SoftApConfiguration.SECURITY_TYPE_WPA2_PSK);
        // "auto" asks for the band that the uplink does not use. Android may still choose another one.
        boolean two = get("band").equals("2") || get("band").equals("auto") && uplinkOn5Ghz;
        call(b, "setBand", int.class, two ? 1 : 2);
        call(b, "setHiddenSsid", boolean.class, on("hidden"));
        call(b, "setAutoShutdownEnabled", boolean.class, number("idle_minutes") > 0);
        if (number("idle_minutes") > 0) call(b, "setShutdownTimeoutMillis", long.class, number("idle_minutes") * 60_000L);
        if (number("max_clients") > 0) call(b, "setMaxNumberOfClients", int.class, number("max_clients"));
        if (on("isolation")) call(b, "setClientIsolationEnabled", boolean.class, true);
        List<MacAddress> macs = new ArrayList<>();
        for (String m : blocked()) macs.add(MacAddress.fromString(m));
        if (!macs.isEmpty()) call(b, "setBlockedClientList", List.class, macs);
        return b.build();
    }

    /** Router and single DHCP client address, or null when Android chooses the subnet. */
    LinkAddress[] subnet() throws ReflectiveOperationException {
        String router = get("router");
        if (router.equals("auto") || router.isEmpty()) return null;
        java.lang.reflect.Constructor<LinkAddress> c = LinkAddress.class.getConstructor(String.class);
        return new LinkAddress[] {c.newInstance(router + "/24"), c.newInstance(router.substring(0, router.lastIndexOf('.')) + ".2/24")};
    }

    private static void call(Object target, String name, Class<?> type, Object value) throws ReflectiveOperationException {
        target.getClass().getMethod(name, type).invoke(target, value);
    }
}
