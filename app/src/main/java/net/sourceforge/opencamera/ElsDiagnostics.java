package net.sourceforge.opencamera;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.preference.PreferenceManager;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;
import java.util.Map;

/** ELS diagnostics: a plain text log of what happens under the hood, to find bugs.
 *
 *  One file per app run in the app's own storage (nothing leaves the phone unless the user
 *  exports it from Settings > ELS diagnostics). It holds:
 *  - a header: phone, Android version, RAM, app version and the ELS settings;
 *  - events: app resumed or paused, photo/video switches, recording start and stop with the
 *    sizes, frame rate and bitrate in use, errors;
 *  - while recording, one line a second: frame rates from the camera and out of ELS, dropped
 *    frames, GPU and analysis time, tracking, the load and frame rate guard levels, temperature;
 *  - crashes, with their stack trace (written before the app closes).
 *  Writing happens on its own thread, apart from a crash. The last KEEP_FILES runs are kept.
 *  Any thread.
 */
public class ElsDiagnostics {
    private static final String TAG = "ElsDiagnostics";
    public static final String PREF_ENABLED = "preference_els_diagnostics";
    public static final boolean PREF_ENABLED_DEFAULT = true;
    private static final String DIR = "els_diagnostics";
    private static final int KEEP_FILES = 10;
    private static final long MAX_FILE_BYTES = 4L * 1024L * 1024L;

    private static ElsDiagnostics instance;

    private final Context app;
    private final File file;
    private final Handler handler;
    private volatile boolean enabled;
    private long written = 0; // writer thread
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private ElsDiagnostics(Context context) {
        app = context.getApplicationContext();
        File dir = directory(app);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String name = "els-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        file = new File(dir, name);
        HandlerThread thread = new HandlerThread("ElsDiagnostics");
        thread.start();
        handler = new Handler(thread.getLooper());
        enabled = readEnabled(app);
    }

    private static boolean readEnabled(Context context) {
        try {
            return PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREF_ENABLED, PREF_ENABLED_DEFAULT);
        }
        catch(RuntimeException e) {
            return PREF_ENABLED_DEFAULT;
        }
    }

    public static File directory(Context context) {
        return new File(context.getFilesDir(), DIR);
    }

    /** Starts the log for this app run (once) and records crashes. Main thread, early. */
    public static synchronized void init(Context context) {
        if( instance != null ) {
            instance.enabled = readEnabled(context);
            return;
        }
        try {
            instance = new ElsDiagnostics(context);
        }
        catch(RuntimeException e) {
            Log.e(TAG, "failed to start diagnostics: " + e);
            return;
        }
        final ElsDiagnostics d = instance;
        d.handler.post(new Runnable() {
            @Override
            public void run() {
                d.removeOldFiles();
            }
        });
        d.writeHeader();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable e) {
                try {
                    d.crash(thread, e);
                }
                catch(Throwable ignored) {
                    // never get in the way of the crash itself
                }
                if( previous != null )
                    previous.uncaughtException(thread, e);
            }
        });
    }

    private void writeHeader() {
        StringBuilder sb = new StringBuilder();
        sb.append("ELS diagnostics log\n");
        sb.append("Started: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date())).append("\n");
        sb.append("Phone: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append(" (").append(Build.DEVICE).append(", ").append(Build.HARDWARE).append(")\n");
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        try {
            sb.append("App: ").append(app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName).append("\n");
        }
        catch(Exception e) {
            sb.append("App: unknown\n");
        }
        try {
            ActivityManager am = (ActivityManager)app.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(info);
            sb.append(String.format(Locale.US, "RAM: %.1f GB, %d MB free%s, app heap %d MB, ELS frame memory %d MB\n", info.totalMem / 1.0e9,
                    info.availMem / (1024L * 1024L), info.lowMemory ? " (low)" : "", am.getMemoryClass(),
                    net.sourceforge.opencamera.cameracontroller.ElsFrameMemory.budget(app) / (1024L * 1024L)));
        }
        catch(RuntimeException e) {
            sb.append("RAM: unknown\n");
        }
        sb.append("Settings (video and ELS):\n");
        try {
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(app);
            Map<String, ?> all = prefs.getAll();
            String [] keys = all.keySet().toArray(new String[0]);
            Arrays.sort(keys);
            for(String key : keys) {
                if( key.startsWith("preference_els") || key.startsWith("els_") || key.startsWith("preference_video")
                        || key.startsWith("preference_camera_api") || key.startsWith("preference_photo_mode") || key.startsWith("preference_resolution") ) {
                    sb.append("  ").append(key).append(" = ").append(all.get(key)).append("\n");
                }
            }
        }
        catch(RuntimeException e) {
            sb.append("  (couldn't read: ").append(e).append(")\n");
        }
        sb.append("\nRecording lines (one a second): time, out fps, camera fps, dropped, late, GPU ms, analysis ms, tracking, ")
                .append("correction used, load level, guard level, thermal, brightness gamma, noise reduction on, battery C\n\n");
        append(sb.toString());
    }

    private void append(final String text) {
        if( !enabled )
            return;
        handler.post(new Runnable() {
            @Override
            public void run() {
                if( written > MAX_FILE_BYTES )
                    return; // something is spamming: keep the start of the run
                byte [] bytes = text.getBytes(StandardCharsets.UTF_8);
                try( FileOutputStream out = new FileOutputStream(file, true) ) {
                    out.write(bytes);
                    written += bytes.length;
                    if( written > MAX_FILE_BYTES )
                        out.write("... log full, later lines dropped\n".getBytes(StandardCharsets.UTF_8));
                }
                catch(IOException e) {
                    Log.e(TAG, "failed to write diagnostics: " + e);
                }
            }
        });
    }

    private String now() {
        synchronized( clock ) {
            return clock.format(new Date());
        }
    }

    private void removeOldFiles() {
        File [] files = listFiles(app);
        for(int i = KEEP_FILES; i < files.length; i++) {
            if( !files[i].equals(file) ) {
                //noinspection ResultOfMethodCallIgnored
                files[i].delete();
            }
        }
    }

    /** Synchronously, as the app is about to close. */
    private void crash(Thread thread, Throwable e) {
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        String text = now() + " CRASH on thread \"" + thread.getName() + "\"\n" + sw + "\n";
        try( FileOutputStream out = new FileOutputStream(file, true) ) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        catch(IOException ignored) {
        }
    }

    // ---------------------------------------------------------------- recording from the app

    /** Something that happened, e.g. "switch to video". */
    public static void event(String message) {
        ElsDiagnostics d = instance;
        if( d != null )
            d.append(d.now() + " " + message + "\n");
    }

    /** An error that was caught (the app carries on). */
    public static void error(String message, Throwable e) {
        ElsDiagnostics d = instance;
        if( d == null )
            return;
        StringBuilder sb = new StringBuilder();
        sb.append(d.now()).append(" ERROR ").append(message);
        if( e != null ) {
            StringWriter sw = new StringWriter();
            e.printStackTrace(new PrintWriter(sw));
            sb.append(": ").append(sw);
        }
        sb.append("\n");
        d.append(sb.toString());
    }

    /** One line of recording measurements (see the header for the columns); the battery
     *  temperature is added here. */
    public static void sample(final String values) {
        final ElsDiagnostics d = instance;
        if( d == null || !d.enabled )
            return;
        final String time = d.now();
        d.handler.post(new Runnable() {
            @Override
            public void run() {
                d.append(time + " " + values + ", " + d.batteryTemperature() + "\n");
            }
        });
    }

    private String batteryTemperature() {
        try {
            Intent battery = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if( battery != null ) {
                int t = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                if( t != Integer.MIN_VALUE )
                    return String.format(Locale.US, "%.1f", t / 10.0f);
            }
        }
        catch(RuntimeException ignored) {
        }
        return "?";
    }

    /** Re-reads whether logging is on (after the setting changes). */
    public static void refreshEnabled(Context context) {
        ElsDiagnostics d = instance;
        if( d != null )
            d.enabled = readEnabled(context);
    }

    // ---------------------------------------------------------------- reading back

    /** The log files, newest first. */
    public static File [] listFiles(Context context) {
        File [] files = directory(context).listFiles();
        if( files == null )
            return new File[0];
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return b.getName().compareTo(a.getName()); // names are dated
            }
        });
        return files;
    }

    /** The logs as text, newest first, at most maxChars (the newest runs are kept whole). */
    public static String readAll(Context context, int maxChars) {
        StringBuilder sb = new StringBuilder();
        for(File f : listFiles(context)) {
            String text = read(f);
            if( sb.length() > 0 && sb.length() + text.length() > maxChars )
                break;
            sb.append("===== ").append(f.getName()).append(" =====\n").append(text).append("\n");
            if( sb.length() > maxChars ) {
                sb.setLength(maxChars);
                sb.append("\n... cut short\n");
                break;
            }
        }
        return sb.toString();
    }

    private static String read(File f) {
        try( FileInputStream in = new FileInputStream(f) ) {
            long size = Math.min(f.length(), MAX_FILE_BYTES + 4096);
            byte [] bytes = new byte[(int)size];
            int n = 0;
            while( n < bytes.length ) {
                int r = in.read(bytes, n, bytes.length - n);
                if( r < 0 )
                    break;
                n += r;
            }
            return new String(bytes, 0, n, StandardCharsets.UTF_8);
        }
        catch(IOException e) {
            return "(couldn't read " + f.getName() + ": " + e + ")\n";
        }
    }

    /** Deletes the old logs (keeps this run's). */
    public static void clear(Context context) {
        ElsDiagnostics d = instance;
        for(File f : listFiles(context)) {
            if( d == null || !f.equals(d.file) ) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }
}
