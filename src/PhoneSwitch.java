import android.content.Context;
import android.content.ContextWrapper;
import android.net.LinkAddress;
import android.net.TetheringManager;
import android.os.IBinder;
import android.os.Looper;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Runs on the phone as the shell user through app_process. No root and no installed app. */
public final class PhoneSwitch {
    private static final String SHELL = "com.android.shell";
    private static final Executor DIRECT = Runnable::run;

    public static void main(String[] args) {
        int code;
        try {
            if (args.length > 1 && args[0].equals("bridge")) {
                if (args.length >= 5) code = Bridge.run(args[1], args[3], Integer.parseInt(args[4]), new File(args[2]));
                else if (args.length == 4) code = Bridge.run(args[1], args[2], Integer.parseInt(args[3]), null);
                else if (args.length == 3) code = Bridge.run(args[1], null, 0, new File(args[2]));
                else code = Bridge.run(args[1], null, 0, null);
            } else if (args.length >= 3 && args[0].equals("dial")) {
                code = Bridge.dial(args[1], Integer.parseInt(args[2]), args.length > 3 ? new File(args[3]) : null);
            } else if (args.length > 1 && args[0].equals("panel")) {
                code = Panel.run(manager(TetheringManager.class, shellContext(), "tethering"), new File(args[1]));
            } else {
                code = run(args.length == 0 ? "status" : args[0]);
            }
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.err.println("error=" + c);
            code = 1;
        }
        System.out.flush();
        System.exit(code); // binder threads would keep the process alive
    }

    private static int run(String command) throws Exception {
        Context shell = shellContext();
        TetheringManager tm = manager(TetheringManager.class, shell, "tethering");
        switch (command) {
            case "start":
                return start(tm, Settings.read(System.in), "1".equals(System.getenv("UPLINK_5GHZ"))) ? 0 : 1;
            case "own": // the hotspot from the phone's own settings, as a way back
                return start(tm, new TetheringManager.TetheringRequest.Builder(TetheringManager.TETHERING_WIFI).build()) ? 0 : 1;
            case "awake": { // self-check of the lock used by a pause
                AutoCloseable lock = keepAwake();
                if (lock == null) return 1;
                lock.close();
                return 0;
            }
            case "stop":
                stop(tm);
                System.out.println("stop=requested");
                return 0;
            case "status": return status(tm);
            case "connect":
                connect(Integer.parseInt(new BufferedReader(new InputStreamReader(System.in)).readLine().trim()));
                System.out.println("connect=requested");
                return 0;
            default: throw new IllegalArgumentException("unknown command " + command);
        }
    }

    /** Creates a tethering event watcher for hostname resolution in bridge/dial processes. */
    static Watch openWatch() throws Exception {
        return new Watch(manager(TetheringManager.class, shellContext(), "tethering"));
    }

    /**
     * Services check that the caller's package belongs to its uid (2000 = com.android.shell).
     * A context made from systemMain() reports "android", so managers are built on a wrapper.
     */
    private static Context shellContext() throws Exception {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("currentActivityThread").invoke(null);
        if (thread == null) thread = at.getMethod("systemMain").invoke(null);
        Context system = (Context) at.getMethod("getSystemContext").invoke(thread);
        return shell(system);
    }

    private static Context shell(Context system) {
        return new ContextWrapper(system) {
            @Override public String getPackageName() { return SHELL; }
            @Override public String getOpPackageName() { return SHELL; }
            @Override public Context getApplicationContext() { return this; }
        };
    }

    private static <T> T manager(Class<T> type, Context shell, String service) throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, service);
        if (binder == null) throw new IllegalStateException(service + " service is unavailable");
        Supplier<IBinder> connector = () -> binder;
        return type.getConstructor(Context.class, Supplier.class).newInstance(shell, connector);
    }

    /** Joins a network already saved on the phone. The password never leaves the phone. */
    static void connect(int id) throws Exception {
        // WifiManager has no simple constructor, so call its binder interface directly.
        Class<?> iface = Class.forName("android.net.wifi.IWifiManager");
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "wifi");
        Object wifi = Class.forName("android.net.wifi.IWifiManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        for (java.lang.reflect.Method m : iface.getMethods()) {
            if (!m.getName().equals("connect")) continue;
            Class<?>[] t = m.getParameterTypes();
            Object[] a = new Object[t.length];
            for (int i = 0; i < t.length; i++) {
                if (t[i] == int.class) a[i] = id;
                else if (t[i] == String.class) a[i] = SHELL;
                else if (t[i] == android.os.Bundle.class) a[i] = new android.os.Bundle();
            }
            m.invoke(wifi, a);
            return;
        }
        throw new NoSuchMethodException("IWifiManager.connect");
    }

    static boolean start(TetheringManager tm, Settings settings, boolean uplinkOn5Ghz) throws Exception {
        TetheringManager.TetheringRequest.Builder r =
                new TetheringManager.TetheringRequest.Builder(TetheringManager.TETHERING_WIFI)
                        .setSoftApConfiguration(settings.hotspot(uplinkOn5Ghz));
        LinkAddress[] subnet = settings.subnet();
        if (subnet != null) {
            // Android then serves DHCP to this single client address; other clients need a static IP.
            r.getClass().getMethod("setStaticIpv4Addresses", LinkAddress.class, LinkAddress.class).invoke(r, subnet[0], subnet[1]);
        }
        return start(tm, r.build());
    }

    private static boolean start(TetheringManager tm, TetheringManager.TetheringRequest request) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        int[] result = {-1};
        tm.startTethering(request, DIRECT, new TetheringManager.StartTetheringCallback() {
            @Override public void onTetheringStarted() { result[0] = 0; done.countDown(); }
            @Override public void onTetheringFailed(int error) { result[0] = error; done.countDown(); }
        });
        if (!done.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("start timed out");
        System.out.println(result[0] == 0 ? "start=ok" : "start=failed code=" + result[0]);
        return result[0] == 0;
    }

    /** Without this the phone may sleep through a pause, because no hotspot keeps it awake. */
    static AutoCloseable keepAwake() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Context shell = shell((Context) at.getMethod("getSystemContext").invoke(at.getMethod("currentActivityThread").invoke(null)));
            android.os.PowerManager power = shell.getSystemService(android.os.PowerManager.class);
            java.lang.reflect.Field owner = android.os.PowerManager.class.getDeclaredField("mContext");
            owner.setAccessible(true);
            owner.set(power, shell); // the lock must name a package of the shell user
            android.os.PowerManager.WakeLock lock = power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "phone-switch:pause");
            lock.acquire();
            System.out.println("awake=ok");
            return lock::release;
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("awake: " + (e.getCause() != null ? e.getCause() : e));
            return null;
        }
    }

    private static final Pattern TETHERED = Pattern.compile("(?m)^\\s*((?:ap|wlan|softap)\\w*) - TetheredState");
    private static String hotspotName = "ap0";
    private static long hotspotCheckedAt;

    /** The hotspot's interface, or null when it is off. Phones name it differently: ap0, wlan2 and so on. */
    static synchronized NetworkInterface hotspot() {
        try {
            NetworkInterface known = NetworkInterface.getByName(hotspotName);
            long now = System.nanoTime() / 1_000_000;
            if (hotspotCheckedAt != 0 && now - hotspotCheckedAt < 30_000 && hasIpv4(known)) return known;
            Matcher m = TETHERED.matcher(Panel.command("dumpsys", "tethering"));
            if (!m.find()) return null;
            hotspotName = m.group(1);
            hotspotCheckedAt = now;
            known = NetworkInterface.getByName(hotspotName);
            return hasIpv4(known) ? known : null;
        } catch (java.net.SocketException e) {
            return null;
        }
    }

    private static boolean hasIpv4(NetworkInterface i) {
        return i != null && java.util.Collections.list(i.getInetAddresses()).stream().anyMatch(a -> a instanceof java.net.Inet4Address);
    }

    static void stop(TetheringManager tm) throws Exception {
        TetheringManager.class.getMethod("stopTethering", int.class).invoke(tm, TetheringManager.TETHERING_WIFI);
    }

    private static int status(TetheringManager tm) throws Exception {
        Watch watch = new Watch(tm);
        Thread.sleep(1200);
        Matcher iface = Pattern.compile("mInterface=([^,}]+)").matcher(String.valueOf(watch.get("onTetheredInterfacesChanged")));
        System.out.println("interface=" + (iface.find() ? iface.group(1) : "off"));
        System.out.println("upstream=" + watch.get("onUpstreamChanged"));
        List<String[]> clients = watch.clients();
        System.out.println("clients=" + clients.size());
        for (String[] c : clients) System.out.println(("client " + c[0] + " " + (c[1].isEmpty() ? "" : c[1] + "/24 ") + c[2]).trim());
        return 0;
    }

    /** Remembers the latest value of every tethering event. */
    static final class Watch {
        private final Map<String, Object> seen = new ConcurrentHashMap<>();

        Watch(TetheringManager tm) throws Exception {
            // A proxy also receives callbacks that the public SDK hides, such as onClientsChanged.
            Class<?> type = Class.forName("android.net.TetheringManager$TetheringEventCallback");
            Object callback = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (p, m, a) -> {
                if (m.getName().equals("hashCode")) return System.identityHashCode(p);
                if (m.getName().equals("equals")) return p == a[0];
                if (m.getName().equals("toString")) return "PhoneSwitchCallback";
                if (a == null || a[0] == null) seen.remove(m.getName());
                else seen.put(m.getName(), a[0]);
                return null;
            });
            TetheringManager.class.getMethod("registerTetheringEventCallback", Executor.class, type).invoke(tm, DIRECT, callback);
        }

        Object get(String event) { return seen.get(event); }

        /** MAC, IPv4 address and name; the last two are empty when DHCP does not know them. */
        List<String[]> clients() {
            List<String[]> result = new ArrayList<>();
            Object clients = seen.get("onClientsChanged");
            if (clients instanceof Collection) for (Object c : (Collection<?>) clients) {
                try {
                    String[] row = {String.valueOf(c.getClass().getMethod("getMacAddress").invoke(c)), "", ""};
                    for (Object info : (Collection<?>) c.getClass().getMethod("getAddresses").invoke(c)) {
                        row[1] = String.valueOf(info.getClass().getMethod("getAddress").invoke(info)).replaceAll("/.*", "");
                        Object name = info.getClass().getMethod("getHostname").invoke(info);
                        if (name != null) row[2] = name.toString();
                    }
                    result.add(row);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }
            return result;
        }
    }
}
