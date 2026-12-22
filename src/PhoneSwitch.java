import android.content.Context;
import android.content.ContextWrapper;
import android.net.LinkAddress;
import android.net.TetheringManager;
import android.net.wifi.SoftApConfiguration;
import android.os.IBinder;
import android.os.Looper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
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
            case "start": return start(tm);
            case "stop":
                TetheringManager.class.getMethod("stopTethering", int.class)
                        .invoke(tm, TetheringManager.TETHERING_WIFI);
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
        for (Method m : iface.getMethods()) {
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

    /** stdin: ssid, passphrase, band (2|5), max clients (0 = driver limit), router IP or "auto". Keeps the password out of argv. */
    private static int start(TetheringManager tm) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
        String ssid = in.readLine(), pass = in.readLine();
        int band = "2".equals(in.readLine()) ? 1 : 2; // SoftApConfiguration.BAND_2GHZ / BAND_5GHZ
        int max = Integer.parseInt(in.readLine().trim());
        String router = in.readLine();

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
        return result[0] == 0 ? 0 : 1;
    }

    private static LinkAddress address(String ip) throws Exception {
        return LinkAddress.class.getConstructor(String.class).newInstance(ip + "/24");
    }

    private static void set(Object target, String name, Class<?> type, Object value) throws Exception {
        target.getClass().getMethod(name, type).invoke(target, value);
    }

    private static int status(TetheringManager tm) throws Exception {
        // A proxy also receives callbacks that the public SDK hides, such as onClientsChanged.
        Class<?> type = Class.forName("android.net.TetheringManager$TetheringEventCallback");
        Map<String, Object> seen = new TreeMap<>();
        Object callback = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (p, m, a) -> {
            if (m.getName().equals("hashCode")) return System.identityHashCode(p);
            if (m.getName().equals("equals")) return p == a[0];
            if (m.getName().equals("toString")) return "PhoneSwitchCallback";
            synchronized (seen) { seen.put(m.getName(), a == null ? null : a[0]); }
            return null;
        });
        TetheringManager.class.getMethod("registerTetheringEventCallback", Executor.class, type)
                .invoke(tm, DIRECT, callback);
        Thread.sleep(1200);
        synchronized (seen) {
            Matcher iface = Pattern.compile("mInterface=([^,}]+)")
                    .matcher(String.valueOf(seen.get("onTetheredInterfacesChanged")));
            System.out.println("interface=" + (iface.find() ? iface.group(1) : "off"));
            System.out.println("upstream=" + seen.get("onUpstreamChanged"));
            Object clients = seen.get("onClientsChanged");
            int n = clients instanceof Collection ? ((Collection<?>) clients).size() : 0;
            System.out.println("clients=" + n);
            if (n > 0) for (Object c : (Collection<?>) clients) printClient(c);
        }
        return 0;
    }

    private static void printClient(Object client) throws Exception {
        Object mac = client.getClass().getMethod("getMacAddress").invoke(client);
        StringBuilder line = new StringBuilder("client " + mac);
        for (Object info : (Collection<?>) client.getClass().getMethod("getAddresses").invoke(client)) {
            Method host = info.getClass().getMethod("getHostname");
            line.append(' ').append(info.getClass().getMethod("getAddress").invoke(info));
            Object name = host.invoke(info);
            if (name != null) line.append(' ').append(name);
        }
        System.out.println(line);
    }
}
