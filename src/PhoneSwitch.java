import android.content.Context;
import android.content.ContextWrapper;
import android.net.LinkAddress;
import android.net.TetheringManager;
import android.net.wifi.SoftApConfiguration;
import android.os.IBinder;
import android.os.Looper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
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
                code = args.length > 3 ? Bridge.run(args[1], args[2], Integer.parseInt(args[3]))
                        : Bridge.run(args[1], null, 0);
            } else if (args.length > 2 && args[0].equals("panel")) {
                code = Panel.run(manager(TetheringManager.class, shellContext(), "tethering"), args[1], args[2]);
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
                BufferedReader in = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
                String[] settings = new String[5];
                for (int i = 0; i < settings.length; i++) settings[i] = in.readLine();
                return start(tm, settings) ? 0 : 1;
            case "stop":
                stop(tm);
                System.out.println("stop=requested");
                return 0;
            case "status": return status(tm);
            case "connect": return connect(shell);
            default: throw new IllegalArgumentException("unknown command " + command);
        }
    }

    /**
     * Services check that the caller's package belongs to its uid (2000 = com.android.shell).
     * A context made from systemMain() reports "android", so managers are built on a wrapper.
     */
    private static Context shellContext() throws Exception {
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context system = (Context) at.getMethod("getSystemContext").invoke(thread);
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

    /** stdin: id of a network already saved on the phone. The password never leaves the phone. */
    private static int connect(Context shell) throws Exception {
        int id = Integer.parseInt(new BufferedReader(new InputStreamReader(System.in)).readLine().trim());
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
            System.out.println("connect=requested");
            return 0;
        }
        throw new NoSuchMethodException("IWifiManager.connect");
    }

    /** Settings, one per stdin line: ssid, passphrase, band (2|5), max clients (0 = driver limit), router IP or "auto". Keeps the password out of argv. */
    static boolean start(TetheringManager tm, String[] settings) throws Exception {
        String ssid = settings[0], pass = settings[1];
        int band = "2".equals(settings[2]) ? 1 : 2; // SoftApConfiguration.BAND_2GHZ / BAND_5GHZ
        int max = Integer.parseInt(settings[3].trim());
        String router = settings[4];

        SoftApConfiguration.Builder b = new SoftApConfiguration.Builder();
        set(b, "setSsid", String.class, ssid);
        b.getClass().getMethod("setPassphrase", String.class, int.class)
                .invoke(b, pass, SoftApConfiguration.SECURITY_TYPE_WPA2_PSK);
        set(b, "setBand", int.class, band);
        set(b, "setAutoShutdownEnabled", boolean.class, false); // stay up with no clients
        if (max > 0) set(b, "setMaxNumberOfClients", int.class, max);

        TetheringManager.TetheringRequest.Builder r =
                new TetheringManager.TetheringRequest.Builder(TetheringManager.TETHERING_WIFI)
                        .setSoftApConfiguration(b.build());
        if (router != null && !router.equals("auto")) {
            // Android then serves DHCP to this single client address; other clients need a static IP.
            String client = router.substring(0, router.lastIndexOf('.')) + ".2";
            r.getClass().getMethod("setStaticIpv4Addresses", LinkAddress.class, LinkAddress.class)
                    .invoke(r, address(router), address(client));
        }
        TetheringManager.TetheringRequest request = r.build();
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

    static void stop(TetheringManager tm) throws Exception {
        TetheringManager.class.getMethod("stopTethering", int.class).invoke(tm, TetheringManager.TETHERING_WIFI);
    }

    private static LinkAddress address(String ip) throws Exception {
        return LinkAddress.class.getConstructor(String.class).newInstance(ip + "/24");
    }

    private static void set(Object target, String name, Class<?> type, Object value) throws Exception {
        target.getClass().getMethod(name, type).invoke(target, value);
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
