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
import android.provider.Settings;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Starts the switch without a computer, for example after a reboot. An app may not control the hotspot, so it asks the shell user
 * through wireless debugging. Only the person can turn that on; the job below waits for it.
 */
public final class Starter extends JobService {
    private static final String TAG = "PhoneSwitch", SETTING = "adb_wifi_enabled", CHANNEL = "start";
    private static final int NOW = 1, WAIT = 2, NOTE = 1, FIRST_PORT = 30000, LAST_PORT = 61000;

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
        if (id == WAIT) b.addTriggerContentUri(new JobInfo.TriggerContentUri(Settings.Global.getUriFor(SETTING), 0)).setTriggerContentUpdateDelay(1000).setTriggerContentMaxDelay(2000);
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
        if (!debuggingOn(c)) throw new Problem("Нажмите «Отладка по Wi-Fi» в шторке или включите её в настройках для разработчиков, и свитч запустится сам.");
        int port = port();
        for (int i = 0; i < 5 && port == 0; i++) { // the switch turns on a moment before the port opens
            try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
            port = port();
        }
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

    /**
     * Wireless debugging listens on a random port. Its mDNS announcement can be missing after a reboot, so the app tries this phone's own
     * ports instead: a closed one refuses at once, and only adbd answers the adb greeting.
     */
    private static int port() {
        AtomicInteger next = new AtomicInteger(FIRST_PORT), found = new AtomicInteger();
        Thread[] workers = new Thread[8];
        for (int i = 0; i < workers.length; i++) {
            workers[i] = new Thread(() -> {
                for (int p; found.get() == 0 && (p = next.getAndIncrement()) <= LAST_PORT; ) if (AdbShell.answers(p)) found.set(p);
            });
            workers[i].start();
        }
        try { for (Thread w : workers) w.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return found.get();
    }

    private void note(String message) {
        NotificationManager notes = getSystemService(NotificationManager.class);
        notes.createNotificationChannel(new NotificationChannel(CHANNEL, "Запуск свитча", NotificationManager.IMPORTANCE_HIGH));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        notes.notify(NOTE, new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.icon).setContentTitle("Свитч не запущен")
                .setContentText(message).setStyle(new Notification.BigTextStyle().bigText(message)).setContentIntent(open).setAutoCancel(true).build());
    }
}
