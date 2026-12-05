package net.sourceforge.opencamera.cameracontroller;

/** ELS: measures frame rate, dropped frames and processing time from frame timestamps, for the
 *  recording HUD and logs. Thread safe: frames are reported on a camera or GL thread and read on
 *  the UI thread.
 */
public class ElsFrameMeter {
    // a gap this many times the usual frame interval counts as dropped frames
    private static final double DROP_FACTOR = 1.7;
    // this many long gaps in a row means the frame rate changed, rather than frames being dropped
    private static final int RESEED_GAPS = 4;

    private long window_start = -1;
    private int window_frames;
    private float fps;
    private long last_timestamp = -1;
    private double interval_ema; // usual gap between frames, in ns
    private long dropped;
    private int long_gaps_in_a_row; // so a lasting frame rate change (e.g. 30 -> 15 fps in low light) isn't counted as drops
    private long pending_dropped; // drops counted during the current run of long gaps
    private double process_ms_ema = -1.0;

    /** Clears all measurements, e.g. when a new capture session starts. */
    public synchronized void reset() {
        window_start = -1;
        window_frames = 0;
        fps = 0.0f;
        last_timestamp = -1;
        interval_ema = 0.0;
        dropped = 0;
        long_gaps_in_a_row = 0;
        pending_dropped = 0;
        process_ms_ema = -1.0;
    }

    /**
     * @param timestamp_ns The frame's timestamp, from the camera's clock.
     * @param process_ns   How long processing the frame took, or -1 if not measured.
     */
    public synchronized void onFrame(long timestamp_ns, long process_ns) {
        if( last_timestamp >= 0 ) {
            long gap = timestamp_ns - last_timestamp;
            if( gap > 0 ) {
                if( interval_ema > 0.0 && gap > DROP_FACTOR * interval_ema ) {
                    long_gaps_in_a_row++;
                    if( long_gaps_in_a_row >= RESEED_GAPS ) {
                        // the frame rate itself has dropped: take the new interval as usual, and
                        // don't count these frames as dropped
                        dropped -= pending_dropped;
                        interval_ema = gap;
                        long_gaps_in_a_row = 0;
                        pending_dropped = 0;
                    }
                    else {
                        // don't let the gap skew the usual interval
                        long n = Math.max(1, Math.round(gap / interval_ema) - 1);
                        dropped += n;
                        pending_dropped += n;
                    }
                }
                else {
                    long_gaps_in_a_row = 0;
                    pending_dropped = 0;
                    interval_ema = interval_ema == 0.0 ? gap : 0.9 * interval_ema + 0.1 * gap;
                }
            }
        }
        last_timestamp = timestamp_ns;

        if( process_ns >= 0 ) {
            double ms = process_ns / 1.0e6;
            process_ms_ema = process_ms_ema < 0.0 ? ms : 0.9 * process_ms_ema + 0.1 * ms;
        }

        // frame rate over windows of about a second
        if( window_start < 0 ) {
            window_start = timestamp_ns;
            window_frames = 0;
        }
        window_frames++;
        long span = timestamp_ns - window_start;
        if( span >= 1000000000L ) {
            fps = (window_frames - 1) * 1.0e9f / span;
            window_start = timestamp_ns;
            window_frames = 1;
        }
    }

    /** Frames per second over the last complete window, or 0 if not known yet. */
    public synchronized float getFps() {
        return fps;
    }

    public synchronized long getDroppedFrames() {
        return dropped;
    }

    /** Smoothed processing time per frame in ms, or -1 if not measured. */
    public synchronized float getProcessMs() {
        return (float)process_ms_ema;
    }
}
