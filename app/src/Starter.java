package dev.phoneswitch.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.provider.Settings;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Starts the switch without a computer, for example after a reboot. An app may not control the hotspot, so it asks the shell user
 * through wireless debugging. Only the person can turn that on; the job below waits for it.
 */
public final class Starter extends JobService {
    private static final String TAG = "PhoneSwitch", SETTING = "adb_wifi_enabled", CHANNEL = "start";
    private static final int NOW = 1, WAIT = 2, NOTE = 1;

    /** A reason the person can act on. */
    static final class Problem extends Exception { Problem(String m) { super(m); } }

    public static final class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            if (Intent.ACTION_BOOT_COMPLETED.equals(i.getAction()) && linked(c)) schedule(c, NOW);
        }
    }

    static boolean linked(Context c) { return key(c).exists() && cert(c).exists(); }
    static boolean debuggingOn(Context c) { return Settings.Global.getInt(c.getContentResolver(), SETTING, 0) == 1; }
    /** Only after "phone-switch autostart full": then no one has to touch the phone after a reboot. */
    static boolean canSwitch(Context c) { return c.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED; }

    /** Android refuses while there is no Wi-Fi or the network was never allowed for debugging, so keep trying for a while. */
    private static void switchOn(Context c) {
        for (int i = 0; i < 20 && !debuggingOn(c); i++) {
            Settings.Global.putInt(c.getContentResolver(), SETTING, 1);
            try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
        }
    }

    private static File key(Context c) { return new File(c.getFilesDir(), "adb.key"); }
    private static File cert(Context c) { return new File(c.getFilesDir(), "adb.crt"); }

    private static void schedule(Context c, int id) {
        JobInfo.Builder b = new JobInfo.Builder(id, new ComponentName(c, Starter.class));
        if (id == WAIT) b.addTriggerContentUri(new JobInfo.TriggerContentUri(Settings.Global.getUriFor(SETTING), 0)).setTriggerContentUpdateDelay(1000);
        else b.setMinimumLatency(15000).setOverrideDeadline(30000); // Android restores wireless debugging a little after boot
        c.getSystemService(JobScheduler.class).schedule(b.build());
    }

    @Override public boolean onStartJob(JobParameters p) {
        new Thread(() -> {
            NotificationManager notes = getSystemService(NotificationManager.class);
            try {
                if (panelRunning()) {
                    notes.cancel(NOTE);
                } else {
                    start(this);
                    notes.cancel(NOTE);
                }
            } catch (Problem e) {
                Log.w(TAG, "start: " + e.getMessage());
                note(e.getMessage());
                schedule(this, WAIT);
            }
            jobFinished(p, false);
        }).start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters p) { return true; }

    /** Blocks until the switch is up. */
    static synchronized void start(Context c) throws Problem {
        if (!linked(c)) throw new Problem("Запуск без компьютера ещё не настроен. Один раз выполните на Mac: phone-switch autostart");
        if (!debuggingOn(c) && canSwitch(c)) switchOn(c);
        if (!debuggingOn(c)) throw new Problem("Включите «Отладку по Wi-Fi» в настройках для разработчиков, и свитч запустится сам.");
        int port = port(c);
        if (port == 0) throw new Problem("«Отладка по Wi-Fi» включена, но не отвечает. Выключите и включите её снова.");
        try {
            String answer = AdbShell.run(port, key(c), cert(c), "sh /data/local/tmp/phone-switch/start.sh 2>&1");
            Log.i(TAG, "start: " + answer.trim());
            if (!answer.contains("started=ok")) throw new Problem("Свитч не запустился: " + answer.trim());
        } catch (IOException | GeneralSecurityException e) {
            Log.w(TAG, "start", e);
            throw new Problem("Телефон не принял ключ приложения. Android забывает его через 7 дней без подключений. Подключите Mac и выполните: phone-switch autostart");
        }
    }

    private static boolean panelRunning() {
        try (Socket s = new Socket()) { s.connect(new InetSocketAddress("127.0.0.1", 8081), 1000); return true; } catch (IOException e) { return false; }
    }

    /** Wireless debugging listens on a random port and announces it over mDNS. Other phones may announce theirs too. */
    private static int port(Context c) {
        NsdManager nsd = c.getSystemService(NsdManager.class);
        BlockingQueue<NsdServiceInfo> found = new LinkedBlockingQueue<>();
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onServiceFound(NsdServiceInfo s) { found.add(s); }
            @Override public void onServiceLost(NsdServiceInfo s) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }
            @Override public void onStartDiscoveryFailed(String t, int e) { }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
        };
        nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, listener);
        long end = System.currentTimeMillis() + 15000;
        try {
            for (long left; (left = end - System.currentTimeMillis()) > 0; ) {
                NsdServiceInfo s = found.poll(left, TimeUnit.MILLISECONDS);
                if (s == null) break;
                BlockingQueue<Integer> answer = new LinkedBlockingQueue<>();
                nsd.resolveService(s, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo i, int e) { answer.add(0); }
                    @Override public void onServiceResolved(NsdServiceInfo i) { answer.add(isMine(i) ? i.getPort() : 0); }
                });
                Integer port = answer.poll(5, TimeUnit.SECONDS);
                if (port != null && port != 0) return port;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            nsd.stopServiceDiscovery(listener);
        }
        return 0;
    }

    private static boolean isMine(NsdServiceInfo i) {
        for (InetAddress a : i.getHostAddresses()) {
            try { if (NetworkInterface.getByInetAddress(a) != null) return true; } catch (IOException e) { /* not ours */ }
        }
        return false;
    }

    private void note(String message) {
        NotificationManager notes = getSystemService(NotificationManager.class);
        notes.createNotificationChannel(new NotificationChannel(CHANNEL, "Запуск свитча", NotificationManager.IMPORTANCE_HIGH));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        notes.notify(NOTE, new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.icon).setContentTitle("Свитч не запущен")
                .setContentText(message).setStyle(new Notification.BigTextStyle().bigText(message)).setContentIntent(open).setAutoCancel(true).build());
    }
}
