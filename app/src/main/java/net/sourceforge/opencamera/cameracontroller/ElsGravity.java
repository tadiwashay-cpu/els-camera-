package net.sourceforge.opencamera.cameracontroller;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

/** ELS: the direction of gravity for the horizon lock, from the accelerometer, in a camera's
 *  coordinates (x right, y down, z forward in the frames the camera writes).
 *
 *  Readings are kept for a few seconds with their times, as frames are recorded a little after
 *  the camera takes them (the stabilizer's lookahead): each frame gets the readings taken while
 *  it was being captured.
 */
public class ElsGravity implements SensorEventListener {
    private static final String TAG = "ElsGravity";
    private static final int HISTORY = 512; // readings kept (power of 2): about 2.5 s at 200 Hz
    private static final long WINDOW_NS = 20000000L; // readings averaged either side of a frame
    private static final double G = SensorManager.GRAVITY_EARTH;

    private final SensorManager sensorManager;
    private final Sensor accelerometer;
    private HandlerThread thread;
    private final Object lifecycle = new Object(); // start() and stop() may be called on different threads
    // device axes (x right, y up, z out of the screen in the natural orientation) as camera axes
    private final double[] camX, camY, camZ;

    private final long[] time = new long[HISTORY]; // elapsedRealtimeNanos clock
    private final float[] ax = new float[HISTORY], ay = new float[HISTORY], az = new float[HISTORY];
    private long count = 0;
    private int clock = 0; // 0 = not known yet, 1 = camera times use elapsedRealtimeNanos, 2 = nanoTime

    /**
     * @param sensorOrientation The camera's CameraCharacteristics.SENSOR_ORIENTATION.
     * @param frontFacing       Whether the camera faces the user.
     */
    public ElsGravity(Context context, int sensorOrientation, boolean frontFacing) {
        sensorManager = (SensorManager)context.getSystemService(Context.SENSOR_SERVICE);
        accelerometer = sensorManager == null ? null : sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        double[] axes = cameraAxes(sensorOrientation, frontFacing);
        camX = new double[]{axes[0], axes[1], axes[2]};
        camY = new double[]{axes[3], axes[4], axes[5]};
        camZ = new double[]{axes[6], axes[7], axes[8]};
    }

    /** The camera's x, y and z axes (x right, y down, z out of the lens, in the frames the
     *  camera writes) in device coordinates (x right, y up, z out of the screen in the natural
     *  orientation), as 9 numbers: x, then y, then z.
     */
    public static double[] cameraAxes(int sensorOrientation, boolean frontFacing) {
        // The frame's top edge, in device coordinates. SENSOR_ORIENTATION's definition: with the
        // device upright and you looking at the screen, a back sensor whose top is along the
        // screen's right edge is at 90; a front sensor whose top is along the right edge is at
        // 270. So for a back camera the top is the device's up turned clockwise by the angle,
        // for a front camera anticlockwise. z points out of the lens (out of the back for a
        // back camera); x completes a right-handed set, as the frames are not mirrored.
        double a = Math.toRadians(sensorOrientation);
        double upX = frontFacing ? -Math.sin(a) : Math.sin(a), upY = Math.cos(a);
        double[] y = {-upX, -upY, 0.0};
        double[] z = {0.0, 0.0, frontFacing ? 1.0 : -1.0};
        double[] x = {y[1] * z[2] - y[2] * z[1], y[2] * z[0] - y[0] * z[2], y[0] * z[1] - y[1] * z[0]};
        return new double[]{x[0], x[1], x[2], y[0], y[1], y[2], z[0], z[1], z[2]};
    }

    /** Starts reading the accelerometer. Returns false if there isn't one. */
    public boolean start() {
        if( accelerometer == null )
            return false;
        synchronized(lifecycle) {
            if( thread != null )
                return true;
            thread = new HandlerThread("ElsGravity");
            thread.start();
            // 5 ms: as fast as allowed without the high sampling rate permission
            boolean ok = sensorManager.registerListener(this, accelerometer, 5000, new Handler(thread.getLooper()));
            if( !ok ) {
                Log.e(TAG, "failed to register the accelerometer");
                stop();
            }
            return ok;
        }
    }

    /** Stops reading the accelerometer. Safe to call more than once. */
    public void stop() {
        synchronized(lifecycle) {
            if( thread == null )
                return;
            sensorManager.unregisterListener(this);
            thread.quitSafely();
            thread = null;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        synchronized(this) {
            int i = (int)(count & (HISTORY - 1));
            time[i] = event.timestamp;
            ax[i] = event.values[0];
            ay[i] = event.values[1];
            az[i] = event.values[2];
            count++;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    /**
     * The direction of gravity while the frame with this camera timestamp was captured, in the
     * camera's coordinates, as an average of the readings around then.
     * @param out Receives the direction (unit length).
     * @return false if there were no readings then, or the phone was accelerating too much for
     *         the readings to show where down is.
     */
    public boolean get(long frameTimestamp, double[] out) {
        long boot = SystemClock.elapsedRealtimeNanos();
        long mono = System.nanoTime();
        if( clock == 0 ) {
            // the camera's clock is one of these (SENSOR_INFO_TIMESTAMP_SOURCE says which, but not
            // always truthfully); the frame was taken within the last second or so of now
            clock = Math.abs(boot - frameTimestamp) < Math.abs(mono - frameTimestamp) ? 1 : 2;
            Log.d(TAG, "camera clock: " + (clock == 1 ? "elapsedRealtime" : "nanoTime"));
        }
        long t = clock == 1 ? frameTimestamp : frameTimestamp + (boot - mono);
        double sx = 0.0, sy = 0.0, sz = 0.0;
        int n = 0;
        synchronized(this) {
            long first = Math.max(0, count - HISTORY);
            for(long k = count - 1; k >= first; k--) {
                int i = (int)(k & (HISTORY - 1));
                long dt = time[i] - t;
                if( dt < -WINDOW_NS )
                    break; // older than the window; readings are in time order
                if( dt > WINDOW_NS )
                    continue;
                sx += ax[i];
                sy += ay[i];
                sz += az[i];
                n++;
            }
        }
        if( n == 0 )
            return false;
        sx /= n;
        sy /= n;
        sz /= n;
        double len = Math.sqrt(sx * sx + sy * sy + sz * sz);
        if( Math.abs(len - G) > 0.25 * G )
            return false; // shaken or swung hard: the reading isn't mostly gravity
        // the accelerometer reads the push against gravity (up); gravity points the other way
        double gx = -sx / len, gy = -sy / len, gz = -sz / len;
        out[0] = gx * camX[0] + gy * camX[1] + gz * camX[2];
        out[1] = gx * camY[0] + gy * camY[1] + gz * camY[2];
        out[2] = gx * camZ[0] + gy * camZ[1] + gz * camZ[2];
        return true;
    }
}
