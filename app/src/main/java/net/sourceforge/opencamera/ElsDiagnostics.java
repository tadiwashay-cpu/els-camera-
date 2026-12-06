package net.sourceforge.opencamera;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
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
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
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
 *  - crashes, with their stack trace (written before the app closes);
 *  - why earlier runs ended, as Android records it (Android 11+): a crash in native code, the
 *    app freezing (ANR), low memory, the phone's task killer... with what can be read of the
 *    native crash or the frozen main thread. Native crashes and kills can't be caught in Java,
 *    so without this a run that ends during a recording leaves no trace.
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
    private static final String LAST_EXIT_PREF = "els_diag_last_exit_time";
    private static final String RECORDING_PREF = "els_diag_recording";
    private static final long EXIT_HISTORY_MS = 3L * 24L * 3600L * 1000L; // report up to 3 days back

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
        d.handler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    d.reportPreviousExits();
                }
                catch(Throwable e) {
                    Log.e(TAG, "failed to read previous exits: " + e);
                }
            }
        });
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
                .append("correction used, load level, guard level, thermal, brightness gamma, noise reduction on, encoder wait ms, battery C\n\n");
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

    // ---------------------------------------------------------------- how earlier runs ended

    /** Writer thread. */
    private void reportPreviousExits() {
        StringBuilder sb = new StringBuilder();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(app);
        if( prefs.getBoolean(RECORDING_PREF, false) ) {
            sb.append("Previous run: the app closed while recording (see below for why, if Android recorded it)\n");
            prefs.edit().putBoolean(RECORDING_PREF, false).apply();
        }
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ) {
            ActivityManager am = (ActivityManager)app.getSystemService(Context.ACTIVITY_SERVICE);
            List<ApplicationExitInfo> exits = am != null ? am.getHistoricalProcessExitReasons(app.getPackageName(), 0, 0) : null;
            if( exits != null && !exits.isEmpty() ) {
                long last = prefs.getLong(LAST_EXIT_PREF, 0);
                long oldest = System.currentTimeMillis() - EXIT_HISTORY_MS;
                long newest = last;
                SimpleDateFormat when = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
                // newest first: report oldest first
                for(int i = exits.size() - 1; i >= 0; i--) {
                    ApplicationExitInfo e = exits.get(i);
                    long t = e.getTimestamp();
                    if( t <= last || t < oldest )
                        continue;
                    newest = Math.max(newest, t);
                    sb.append("Earlier run ended ").append(when.format(new Date(t))).append(": ").append(exitReason(e.getReason()));
                    sb.append(", status ").append(e.getStatus());
                    if( e.getDescription() != null )
                        sb.append(", \"").append(e.getDescription()).append('"');
                    sb.append(String.format(Locale.US, ", memory %d MB, %s\n", e.getPss() / 1024,
                            e.getImportance() <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ? "on screen" : "in the background"));
                    if( e.getReason() == ApplicationExitInfo.REASON_ANR || e.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE )
                        appendTrace(sb, e);
                }
                if( newest != last )
                    prefs.edit().putLong(LAST_EXIT_PREF, newest).apply();
            }
        }
        if( sb.length() > 0 )
            append(sb.append("\n").toString());
    }

    private static String exitReason(int reason) {
        switch( reason ) {
            case ApplicationExitInfo.REASON_EXIT_SELF: return "the app closed itself";
            case ApplicationExitInfo.REASON_SIGNALED: return "killed by a signal";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW MEMORY (Android closed it to free memory)";
            case ApplicationExitInfo.REASON_CRASH: return "CRASH (Java)";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH in native code (graphics driver, camera or video encoder)";
            case ApplicationExitInfo.REASON_ANR: return "FROZE (app not responding)";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "failed to start";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "a permission was changed";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "using too much CPU or battery";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "closed by the user (e.g. swiped away or force stopped)";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "stopped by the user";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "something it depends on died";
            case ApplicationExitInfo.REASON_OTHER: return "closed by the system (often the phone's task or battery manager)";
            default: return "reason " + reason;
        }
    }

    /** For a freeze: the main thread's stack. For a native crash: the readable parts of the
     *  crash report (which libraries and functions), as it is stored in a binary format. */
    private static void appendTrace(StringBuilder sb, ApplicationExitInfo e) {
        byte [] bytes;
        try( InputStream in = e.getTraceInputStream() ) {
            if( in == null )
                return;
            bytes = new byte[256 * 1024];
            int n = 0;
            while( n < bytes.length ) {
                int r = in.read(bytes, n, bytes.length - n);
                if( r < 0 )
                    break;
                n += r;
            }
            bytes = Arrays.copyOf(bytes, n);
        }
        catch(IOException | RuntimeException ex) {
            sb.append("  (couldn't read the report: ").append(ex).append(")\n");
            return;
        }
        if( e.getReason() == ApplicationExitInfo.REASON_ANR ) {
            String text = new String(bytes, StandardCharsets.UTF_8);
            int start = text.indexOf("\n\"main\"");
            if( start < 0 )
                start = 0;
            String [] lines = text.substring(start).split("\n");
            sb.append("  main thread:\n");
            for(int i = 0, shown = 0; i < lines.length && shown < 40; i++) {
                if( lines[i].trim().isEmpty() ) {
                    if( shown > 0 )
                        break; // end of the main thread's section
                    continue;
                }
                sb.append("    ").append(lines[i].trim()).append("\n");
                shown++;
            }
        }
        else {
            // runs of readable text in the report: the signal, and the libraries and functions
            // on the crashing thread
            sb.append("  crash report (readable parts):\n");
            StringBuilder run = new StringBuilder();
            int shown = 0;
            for(int i = 0; i <= bytes.length && shown < 60; i++) {
                int b = i < bytes.length ? bytes[i] & 0xff : 0;
                if( b >= 0x20 && b < 0x7f ) {
                    run.append((char)b);
                    continue;
                }
                if( run.length() >= 6 ) {
                    String s = run.toString();
                    String lower = s.toLowerCase(Locale.US);
                    if( lower.contains(".so") || lower.contains("sig") || lower.contains("abort") || lower.contains("fault")
                            || lower.contains("opencamera") || lower.contains("cause") ) {
                        sb.append("    ").append(s).append("\n");
                        shown++;
                    }
                }
                run.setLength(0);
            }
        }
    }

    // ---------------------------------------------------------------- recording from the app

    /** Marks a recording as running, so if the app is killed during it the next run says so. */
    public static void setRecording(boolean recording) {
        ElsDiagnostics d = instance;
        if( d == null )
            return;
        try {
            PreferenceManager.getDefaultSharedPreferences(d.app).edit().putBoolean(RECORDING_PREF, recording).apply();
        }
        catch(RuntimeException ignored) {
        }
    }

    /** Something that happened, e.g. "switch to video". */
    public static void event(String message) {
        ElsDiagnostics d = instance;
        if( d != null )
            d.append(d.now() + " " + message + "\n");
    }

    /** What the phone's video encoder says it can do at the recording size (one line), to tell
     *  whether the encoder or ELS limits the frame rate. videoCodec is a
     *  MediaRecorder.VideoEncoder value. */
    public static void encoderInfo(final int videoCodec, final int width, final int height, final double fps) {
        final ElsDiagnostics d = instance;
        if( d == null || !d.enabled )
            return;
        final String time = d.now();
        d.handler.post(new Runnable() {
            @Override
            public void run() {
                String line;
                try {
                    line = describeEncoder(videoCodec, width, height, fps);
                }
                catch(RuntimeException e) {
                    line = "encoder: couldn't check (" + e + ")";
                }
                d.append(time + " " + line + "\n");
            }
        });
    }

    private static String describeEncoder(int videoCodec, int width, int height, double fps) {
        String mime;
        switch( videoCodec ) {
            case android.media.MediaRecorder.VideoEncoder.H264: mime = "video/avc"; break;
            case android.media.MediaRecorder.VideoEncoder.HEVC: mime = "video/hevc"; break;
            case android.media.MediaRecorder.VideoEncoder.MPEG_4_SP: mime = "video/mp4v-es"; break;
            case android.media.MediaRecorder.VideoEncoder.VP8: mime = "video/x-vnd.on2.vp8"; break;
            case android.media.MediaRecorder.VideoEncoder.H263: mime = "video/3gpp"; break;
            default: return "encoder: codec " + videoCodec + " not checked";
        }
        android.media.MediaCodecInfo found = null;
        for(android.media.MediaCodecInfo info : new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if( !info.isEncoder() )
                continue;
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !info.isHardwareAccelerated() )
                continue;
            for(String type : info.getSupportedTypes()) {
                if( type.equalsIgnoreCase(mime) ) {
                    found = info;
                    break;
                }
            }
            if( found != null )
                break;
        }
        if( found == null )
            return "encoder: no hardware " + mime + " encoder found";
        android.media.MediaCodecInfo.VideoCapabilities caps = found.getCapabilitiesForType(mime).getVideoCapabilities();
        StringBuilder sb = new StringBuilder("encoder: ").append(found.getName());
        if( caps == null )
            return sb.append(", no video capabilities").toString();
        sb.append(", ").append(width).append("x").append(height).append(" at ").append(Math.round(fps)).append(" fps ")
                .append(caps.areSizeAndRateSupported(width, height, fps) ? "supported" : "NOT supported");
        sb.append(", sizes up to ").append(caps.getSupportedWidths().getUpper()).append("x").append(caps.getSupportedHeights().getUpper());
        try {
            android.util.Range<Double> achievable = caps.getAchievableFrameRatesFor(width, height);
            if( achievable != null )
                sb.append(String.format(Locale.US, ", measured %.0f-%.0f fps at this size", achievable.getLower(), achievable.getUpper()));
        }
        catch(IllegalArgumentException e) {
            // no measurements for this size
        }
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ) {
            List<android.media.MediaCodecInfo.VideoCapabilities.PerformancePoint> points = caps.getSupportedPerformancePoints();
            if( points != null && !points.isEmpty() ) {
                android.media.MediaCodecInfo.VideoCapabilities.PerformancePoint want =
                        new android.media.MediaCodecInfo.VideoCapabilities.PerformancePoint(width, height, (int)Math.round(fps));
                boolean covered = false;
                for(android.media.MediaCodecInfo.VideoCapabilities.PerformancePoint point : points) {
                    if( point.covers(want) ) {
                        covered = true;
                        break;
                    }
                }
                sb.append(covered ? ", rated for it" : ", NOT rated for it").append(" (").append(points.size()).append(" ratings)");
            }
        }
        return sb.toString();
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
