package net.sourceforge.opencamera.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.sourceforge.opencamera.MainActivity;
import net.sourceforge.opencamera.MyDebug;
import net.sourceforge.opencamera.PreferenceKeys;
import net.sourceforge.opencamera.R;
import net.sourceforge.opencamera.cameracontroller.CameraController;
import net.sourceforge.opencamera.cameracontroller.ElsMotionEstimator;
import net.sourceforge.opencamera.cameracontroller.ElsRenderer;
import net.sourceforge.opencamera.cameracontroller.ElsStabilizeMode;
import net.sourceforge.opencamera.preview.Preview;
import net.sourceforge.opencamera.preview.VideoProfile;

/** ELS camera screen: the iPhone-style controls drawn over the camera preview.
 *
 *  - Top bar: flash, the ELS mode pill (or the recording time), the output pill.
 *  - Over the preview: the stability meter while recording, and the zoom pills.
 *  - Bottom: ELS mode chips (video), the VIDEO / PHOTO / PRO strip, and the gallery, shutter
 *    and switch-camera row (pause and snapshot while recording).
 *  - The controls sheet (tap the output pill, or long-press the ELS pill).
 *
 *  The app's original on-screen buttons are still created and laid out (other code positions
 *  things relative to them), but are kept invisible, so they are neither drawn nor touchable.
 *  The screen is refreshed a few times a second from the camera's state, so it needs no hooks
 *  into the rest of the app.
 */
public class ElsCameraUI {
    private static final String TAG = "ElsCameraUI";

    static final int GOLD = 0xFFFFD60A;
    static final int RED = 0xFFFF3B30;
    private static final int SHEET_BG = 0xFF1C1C1E;
    private static final int CARD_BG = 0xFF2C2C2E;
    private static final int DIVIDER = 0xFF3A3A3C;
    private static final int GREY_TEXT = 0xFFAEAEB2;
    private static final int TICK_MS = 250;

    /** The original on-screen buttons, replaced by this screen. */
    private static final int [] LEGACY_IDS = {
            R.id.take_photo, R.id.switch_camera, R.id.switch_multi_camera, R.id.pause_video,
            R.id.switch_video, R.id.take_photo_when_video_recording, R.id.zoom_seekbar,
            R.id.gallery, R.id.settings, R.id.popup, R.id.exposure, R.id.exposure_lock,
            R.id.white_balance_lock, R.id.cycle_raw, R.id.els_stabilize, R.id.els_look,
            R.id.store_location, R.id.text_stamp, R.id.stamp, R.id.focus_peaking, R.id.auto_level,
            R.id.cycle_flash, R.id.face_detection, R.id.audio_control, R.id.cycle_lock_orientation,
            R.id.preview_shots
    };

    // ELS mode chips, in the order shown; -1 is "Off"
    private static final int [] CHIP_MODES = {
            -1, ElsStabilizeMode.AUTO, ElsStabilizeMode.STANDARD, ElsStabilizeMode.WALK,
            ElsStabilizeMode.PAN, ElsStabilizeMode.SUPER_STEADY, ElsStabilizeMode.LOCK
    };

    private final MainActivity main_activity;
    private final float dp;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean resumed;

    private FrameLayout overlay;
    private FrameLayout top_bar;
    private ImageView flash_button;
    private TextView els_pill;
    private LinearLayout rec_pill;
    private View rec_dot;
    private TextView rec_time;
    private TextView res_pill;
    private LinearLayout stability;
    private final View [] stability_bars = new View[5];
    private LinearLayout bottom;
    private LinearLayout zoom_row;
    private HorizontalScrollView chips_scroll;
    private LinearLayout chips;
    private LinearLayout mode_strip;
    private FrameLayout thumb_frame;
    private ImageView thumb;
    private ImageView pause_button;
    private ShutterView shutter;
    private ImageView switch_button;
    private ImageView snapshot_button;

    private FrameLayout sheet;
    private LinearLayout sheet_panel;
    private LinearLayout sheet_content;
    private boolean sheet_open;
    private boolean sheet_needs_reopen; // a camera setting changed in the sheet
    private OnBackPressedCallback sheet_back_callback;

    // last shown state, so views are only touched when something changes
    private String chips_key, modes_key, zoom_key, flash_key, res_key, pill_key;
    private Bitmap last_thumb;
    private long res_check_time;
    private String res_text = "";
    private int insets_top, insets_bottom;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if( !resumed )
                return;
            refresh();
            handler.postDelayed(this, TICK_MS);
        }
    };

    public ElsCameraUI(MainActivity main_activity) {
        this.main_activity = main_activity;
        this.dp = main_activity.getResources().getDisplayMetrics().density;
    }

    private int dp(float v) {
        return (int)(v * dp + 0.5f);
    }

    // ---------------------------------------------------------------- building the screen

    /** Call once, after the activity's layout is set. */
    public void attach() {
        if( MyDebug.LOG )
            Log.d(TAG, "attach");
        View preview_view = main_activity.findViewById(R.id.preview);
        ViewGroup root = (ViewGroup)preview_view.getParent();

        overlay = new FrameLayout(main_activity);
        overlay.setClipChildren(false);
        root.addView(overlay, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildTopBar();
        buildStabilityMeter();
        buildBottom();
        buildSheet();

        overlay.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                insets_top = insets.getSystemWindowInsetTop();
                insets_bottom = insets.getSystemWindowInsetBottom();
                applyInsets();
                return insets;
            }
        });

        // keep the original buttons invisible, whatever the rest of the app does with them
        final List<View> legacy = new ArrayList<>();
        for(int id : LEGACY_IDS) {
            View v = main_activity.findViewById(id);
            if( v != null )
                legacy.add(v);
        }
        root.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                boolean changed = false;
                for(View v : legacy) {
                    if( v.getVisibility() == View.VISIBLE ) {
                        v.setVisibility(View.INVISIBLE);
                        changed = true;
                    }
                }
                return !changed; // if anything changed, skip this frame and draw the next
            }
        });

        sheet_back_callback = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                closeSheet();
            }
        };
        main_activity.getOnBackPressedDispatcher().addCallback(main_activity, sheet_back_callback);
    }

    public void onResume() {
        resumed = true;
        chips_key = modes_key = zoom_key = flash_key = res_key = pill_key = null;
        res_check_time = 0;
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    public void onPause() {
        resumed = false;
        handler.removeCallbacks(tick);
        if( sheet_open )
            closeSheet();
    }

    private void applyInsets() {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)top_bar.getLayoutParams();
        lp.topMargin = insets_top;
        top_bar.setLayoutParams(lp);
        lp = (FrameLayout.LayoutParams)stability.getLayoutParams();
        lp.topMargin = insets_top + dp(56 + 12);
        stability.setLayoutParams(lp);
        bottom.setPadding(0, 0, 0, insets_bottom);
        sheet_panel.setPadding(dp(18), dp(10), dp(18), dp(24) + insets_bottom);
    }

    private static GradientDrawable round(int color, float radius_px) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius_px);
        return d;
    }

    private GradientDrawable roundStroke(int color, float radius_dp, int stroke_color, float stroke_dp) {
        GradientDrawable d = round(color, radius_dp * dp);
        d.setStroke(Math.max(1, dp(stroke_dp)), stroke_color);
        return d;
    }

    private TextView label(String text, float sp, boolean bold, int color) {
        TextView t = new TextView(main_activity);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(bold ? Typeface.create("sans-serif-medium", Typeface.BOLD) : Typeface.create("sans-serif", Typeface.NORMAL));
        t.setIncludeFontPadding(false);
        return t;
    }

    private ImageView circleIcon(int res, int size_dp, int pad_dp, int bg) {
        ImageView v = new ImageView(main_activity);
        v.setImageResource(res);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.setPadding(dp(pad_dp), dp(pad_dp), dp(pad_dp), dp(pad_dp));
        v.setBackground(round(bg, dp(size_dp) / 2.0f));
        v.setClickable(true);
        return v;
    }

    private void buildTopBar() {
        top_bar = new FrameLayout(main_activity);
        top_bar.setBackgroundColor(0x8C000000);
        top_bar.setClickable(true); // taps on the bar don't reach the camera below
        top_bar.setPadding(dp(16), 0, dp(16), 0);
        overlay.addView(top_bar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56), Gravity.TOP));

        flash_button = circleIcon(R.drawable.flash_off, 36, 8, 0x1FFFFFFF);
        flash_button.setContentDescription(main_activity.getString(R.string.flash_mode));
        flash_button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                main_activity.clickedCycleFlash(null);
                flash_key = null;
                refresh();
            }
        });
        top_bar.addView(flash_button, new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.START | Gravity.CENTER_VERTICAL));

        els_pill = label("", 13, true, GOLD);
        els_pill.setLetterSpacing(0.03f);
        els_pill.setGravity(Gravity.CENTER_VERTICAL);
        els_pill.setPadding(dp(14), 0, dp(14), 0);
        els_pill.setCompoundDrawablePadding(dp(7));
        els_pill.setClickable(true);
        els_pill.setContentDescription(main_activity.getString(R.string.els_ui_change_els_mode));
        els_pill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cycleElsMode();
            }
        });
        els_pill.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                openSheet();
                return true;
            }
        });
        top_bar.addView(els_pill, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32), Gravity.CENTER));

        rec_pill = new LinearLayout(main_activity);
        rec_pill.setOrientation(LinearLayout.HORIZONTAL);
        rec_pill.setGravity(Gravity.CENTER_VERTICAL);
        rec_pill.setPadding(dp(12), dp(5), dp(12), dp(5));
        rec_pill.setBackground(round(RED, dp(8)));
        rec_dot = new View(main_activity);
        rec_dot.setBackground(round(Color.WHITE, dp(4)));
        rec_pill.addView(rec_dot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        rec_time = label("00:00:00", 15, true, Color.WHITE);
        rec_time.setFontFeatureSettings("tnum");
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(8);
        rec_pill.addView(rec_time, tlp);
        rec_pill.setVisibility(View.GONE);
        top_bar.addView(rec_pill, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        res_pill = label("", 12, true, Color.WHITE);
        res_pill.setLetterSpacing(0.03f);
        res_pill.setGravity(Gravity.CENTER);
        res_pill.setPadding(dp(10), 0, dp(10), 0);
        res_pill.setBackground(round(0x1FFFFFFF, dp(16)));
        res_pill.setClickable(true);
        res_pill.setContentDescription(main_activity.getString(R.string.els_ui_controls_title));
        res_pill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSheet();
            }
        });
        top_bar.addView(res_pill, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32), Gravity.END | Gravity.CENTER_VERTICAL));
    }

    private void buildStabilityMeter() {
        stability = new LinearLayout(main_activity);
        stability.setOrientation(LinearLayout.VERTICAL);
        stability.setGravity(Gravity.END);
        stability.setPadding(dp(9), dp(7), dp(9), dp(7));
        stability.setBackground(round(0x8C000000, dp(8)));
        TextView t = label(main_activity.getString(R.string.els_ui_stability), 10, true, 0xFFD1D1D6);
        t.setLetterSpacing(0.05f);
        stability.addView(t);
        LinearLayout bars = new LinearLayout(main_activity);
        bars.setOrientation(LinearLayout.HORIZONTAL);
        for(int i = 0; i < stability_bars.length; i++) {
            View b = new View(main_activity);
            b.setBackground(round(0x4DFFFFFF, dp(2)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(6), dp(12));
            if( i > 0 )
                lp.leftMargin = dp(3);
            bars.addView(b, lp);
            stability_bars[i] = b;
        }
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(5);
        stability.addView(bars, blp);
        stability.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        lp.topMargin = dp(56 + 12);
        lp.rightMargin = dp(16);
        overlay.addView(stability, lp);
    }

    private void buildBottom() {
        bottom = new LinearLayout(main_activity);
        bottom.setOrientation(LinearLayout.VERTICAL);
        overlay.addView(bottom, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        // zoom pills, over the preview
        zoom_row = new LinearLayout(main_activity);
        zoom_row.setOrientation(LinearLayout.HORIZONTAL);
        zoom_row.setPadding(dp(4), dp(4), dp(4), dp(4));
        zoom_row.setBackground(round(0x73000000, dp(24)));
        LinearLayout.LayoutParams zlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        zlp.gravity = Gravity.CENTER_HORIZONTAL;
        zlp.bottomMargin = dp(12);
        bottom.addView(zoom_row, zlp);

        LinearLayout panel = new LinearLayout(main_activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xB3000000);
        panel.setClickable(true); // taps on the panel don't focus the camera below
        bottom.addView(panel, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ELS mode chips (video)
        chips_scroll = new HorizontalScrollView(main_activity);
        chips_scroll.setHorizontalScrollBarEnabled(false);
        chips_scroll.setFillViewport(true);
        chips = new LinearLayout(main_activity);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_HORIZONTAL);
        chips.setPadding(dp(16), dp(14), dp(16), dp(6));
        chips_scroll.addView(chips, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        panel.addView(chips_scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // VIDEO / PHOTO / PRO
        mode_strip = new LinearLayout(main_activity);
        mode_strip.setOrientation(LinearLayout.HORIZONTAL);
        mode_strip.setGravity(Gravity.CENTER);
        mode_strip.setPadding(0, dp(8), 0, dp(4));
        panel.addView(mode_strip, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // gallery / shutter / switch camera
        FrameLayout row = new FrameLayout(main_activity);
        row.setPadding(dp(34), dp(6), dp(34), dp(18));
        panel.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(110)));

        thumb_frame = new FrameLayout(main_activity);
        thumb_frame.setBackground(roundStroke(0xFF3B5A3F, 10, 0xD9FFFFFF, 2));
        thumb_frame.setPadding(dp(2), dp(2), dp(2), dp(2));
        thumb = new ImageView(main_activity);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(8));
            }
        });
        thumb.setClipToOutline(true);
        thumb_frame.addView(thumb, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        thumb_frame.setClickable(true);
        thumb_frame.setContentDescription(main_activity.getString(R.string.gallery));
        thumb_frame.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                main_activity.clickedGallery(null);
            }
        });
        row.addView(thumb_frame, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START | Gravity.CENTER_VERTICAL));

        pause_button = circleIcon(R.drawable.ic_pause_circle_outline_white_48dp, 48, 8, 0x24FFFFFF);
        pause_button.setContentDescription(main_activity.getString(R.string.pause_video));
        pause_button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                main_activity.clickedPauseVideo(null);
                refresh();
            }
        });
        pause_button.setVisibility(View.GONE);
        row.addView(pause_button, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START | Gravity.CENTER_VERTICAL));

        shutter = new ShutterView(main_activity);
        shutter.setClickable(true);
        shutter.setContentDescription(main_activity.getString(R.string.take_photo));
        shutter.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( sheet_open )
                    return;
                main_activity.clickedTakePhoto(null);
                refresh();
            }
        });
        row.addView(shutter, new FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER));

        switch_button = circleIcon(R.drawable.switch_camera, 48, 9, 0x24FFFFFF);
        switch_button.setContentDescription(main_activity.getString(R.string.switch_to_front_camera));
        switch_button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                main_activity.clickedSwitchCamera(null);
                zoom_key = res_key = null;
                res_check_time = 0;
            }
        });
        row.addView(switch_button, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END | Gravity.CENTER_VERTICAL));

        snapshot_button = circleIcon(R.drawable.ic_photo_camera_white_48dp, 48, 10, 0x24FFFFFF);
        snapshot_button.setContentDescription(main_activity.getString(R.string.take_photo));
        snapshot_button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                main_activity.clickedTakePhotoVideoSnapshot(null);
            }
        });
        snapshot_button.setVisibility(View.GONE);
        row.addView(snapshot_button, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END | Gravity.CENTER_VERTICAL));
    }

    // ---------------------------------------------------------------- refreshing from the camera

    private static void show(View v, boolean visible) {
        int want = visible ? View.VISIBLE : View.GONE;
        if( v.getVisibility() != want )
            v.setVisibility(want);
    }

    private static void setText(TextView t, String text) {
        if( !text.contentEquals(t.getText()) )
            t.setText(text);
    }

    private SharedPreferences prefs() {
        return PreferenceManager.getDefaultSharedPreferences(main_activity);
    }

    private boolean stabilizeOn() {
        return prefs().getBoolean(ElsRenderer.PREF_STABILIZE, ElsRenderer.PREF_STABILIZE_DEFAULT);
    }

    private int stabilizeMode() {
        return ElsStabilizeMode.fromPref(prefs().getString(ElsStabilizeMode.PREF, ElsStabilizeMode.PREF_DEFAULT));
    }

    /** Short name of a mode for the chips and the pill. */
    private String shortModeName(int mode) {
        switch( mode ) {
            case -1: return main_activity.getString(R.string.els_ui_off);
            case ElsStabilizeMode.AUTO: return main_activity.getString(R.string.els_ui_mode_auto);
            case ElsStabilizeMode.WALK: return main_activity.getString(R.string.els_ui_mode_walk);
            case ElsStabilizeMode.PAN: return main_activity.getString(R.string.els_ui_mode_pan);
            case ElsStabilizeMode.SUPER_STEADY: return main_activity.getString(R.string.els_ui_mode_steady);
            case ElsStabilizeMode.LOCK: return main_activity.getString(R.string.els_ui_mode_lock);
            default: return main_activity.getString(R.string.els_ui_mode_standard);
        }
    }

    private void refresh() {
        if( overlay == null )
            return;
        Preview preview = main_activity.getPreview();
        boolean covered = main_activity.isCameraInBackground() || main_activity.popupIsOpen();
        // the quick menu and settings sit over the camera: get out of their way
        show(top_bar, !covered);
        show(bottom, !covered);
        if( covered ) {
            show(stability, false);
            return;
        }
        boolean video = preview.isVideo();
        boolean recording = preview.isVideoRecording();

        refreshFlash(preview);
        refreshPill(preview, video, recording);
        refreshRes(preview, video);
        refreshStability(preview, recording);
        refreshZoom(preview);
        refreshChips(video, recording);
        refreshModes(video, recording);
        refreshShutterRow(preview, video, recording);
    }

    private void refreshFlash(Preview preview) {
        String value = preview.supportsFlash() ? preview.getCurrentFlashValue() : null;
        String key = String.valueOf(value);
        if( key.equals(flash_key) )
            return;
        flash_key = key;
        show(flash_button, value != null);
        if( value == null )
            return;
        int res = R.drawable.flash_off;
        boolean on = true;
        switch( value ) {
            case "flash_off": res = R.drawable.flash_off; on = false; break;
            case "flash_auto": res = R.drawable.flash_auto; break;
            case "flash_torch": res = R.drawable.popup_flash_torch; break;
            case "flash_red_eye": res = R.drawable.popup_flash_red_eye; break;
            default: res = R.drawable.flash_on; break;
        }
        flash_button.setImageResource(res);
        if( on )
            flash_button.setColorFilter(GOLD, PorterDuff.Mode.SRC_IN);
        else
            flash_button.clearColorFilter();
    }

    private void refreshPill(Preview preview, boolean video, boolean recording) {
        show(rec_pill, recording);
        if( recording ) {
            show(els_pill, false);
            long ms = preview.getVideoTime(false);
            long s = ms / 1000;
            setText(rec_time, String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60));
            boolean paused = preview.isVideoRecordingPaused();
            // blink the dot (steady while paused)
            rec_dot.setAlpha(paused || (System.currentTimeMillis() / 600) % 2 == 0 ? 1.0f : 0.25f);
            return;
        }
        show(els_pill, video);
        if( !video )
            return;
        boolean on = stabilizeOn();
        String key = on + ":" + stabilizeMode();
        if( key.equals(pill_key) )
            return;
        pill_key = key;
        int colour = on ? GOLD : Color.WHITE;
        els_pill.setText("ELS · " + shortModeName(on ? stabilizeMode() : -1).toUpperCase(Locale.getDefault()));
        els_pill.setTextColor(colour);
        els_pill.setBackground(roundStroke(on ? 0x1FFFD60A : 0x1FFFFFFF, 16, on ? 0x8CFFD60A : 0x40FFFFFF, 1));
        Drawable eye = main_activity.getResources().getDrawable(R.drawable.baseline_remove_red_eye_white_48, main_activity.getTheme()).mutate();
        eye.setBounds(0, 0, dp(15), dp(15));
        eye.setColorFilter(colour, PorterDuff.Mode.SRC_IN);
        els_pill.setCompoundDrawables(eye, null, null, null);
    }

    private void refreshRes(Preview preview, boolean video) {
        long now = System.currentTimeMillis();
        // the video profile and picture size do real work: only look them up once a second
        if( now - res_check_time > 1000 ) {
            res_check_time = now;
            String text;
            if( video ) {
                VideoProfile profile = preview.getVideoProfile();
                if( profile == null )
                    text = "VIDEO";
                else {
                    int fps = (int)Math.round(profile.videoCaptureRate > 0 ? profile.videoCaptureRate : profile.videoFrameRate);
                    text = Math.min(profile.videoFrameWidth, profile.videoFrameHeight) + "p · " + fps;
                }
            }
            else {
                CameraController.Size size = preview.getCurrentPictureSize();
                if( size == null )
                    text = main_activity.getString(R.string.els_ui_full_res);
                else {
                    double mp = size.width * (double)size.height / 1.0e6;
                    text = String.format(Locale.US, mp >= 10 ? "%.0f MP" : "%.1f MP", mp);
                }
            }
            res_text = text;
        }
        if( !res_text.equals(res_key) ) {
            res_key = res_text;
            res_pill.setText(res_text);
        }
    }

    private void refreshStability(Preview preview, boolean recording) {
        CameraController controller = preview.getCameraController();
        CameraController.ElsStatus status = recording && controller != null ? controller.getElsStatus() : null;
        boolean visible = status != null && status.stabilizing;
        show(stability, visible);
        if( !visible )
            return;
        int bars;
        switch( status.tracking_status ) {
            case ElsMotionEstimator.STATUS_GOOD: bars = status.correction_used < 0.95f ? 4 : 5; break;
            case ElsMotionEstimator.STATUS_WEAK: bars = 3; break;
            case ElsMotionEstimator.STATUS_LOST: bars = 1; break;
            default: bars = 2; break;
        }
        for(int i = 0; i < stability_bars.length; i++) {
            GradientDrawable d = (GradientDrawable)stability_bars[i].getBackground();
            d.setColor(i < bars ? GOLD : 0x4DFFFFFF);
        }
    }

    private void refreshZoom(Preview preview) {
        if( !preview.supportsZoom() ) {
            show(zoom_row, false);
            zoom_key = "none";
            return;
        }
        show(zoom_row, true);
        float current = preview.getZoomRatio();
        final List<Float> stops = new ArrayList<>();
        float min = preview.getMinZoomRatio(), max = preview.getMaxZoomRatio();
        if( min < 0.95f )
            stops.add(min);
        stops.add(1.0f);
        if( max >= 2.0f )
            stops.add(2.0f);
        // the stop being used: the highest one at or below the zoom now
        int selected = 0;
        for(int i = 0; i < stops.size(); i++) {
            if( current >= stops.get(i) - 0.04f )
                selected = i;
        }
        String key = stops + ":" + selected + ":" + Math.round(current * 10);
        if( key.equals(zoom_key) )
            return;
        zoom_key = key;
        zoom_row.removeAllViews();
        for(int i = 0; i < stops.size(); i++) {
            final float stop = stops.get(i);
            boolean on = i == selected;
            String text;
            if( on )
                text = formatZoom(current) + "×";
            else
                text = formatZoom(stop);
            TextView t = label(text, 12, true, on ? GOLD : Color.WHITE);
            t.setGravity(Gravity.CENTER);
            t.setBackground(round(on ? 0xB3000000 : 0xBF282828, dp(19)));
            t.setClickable(true);
            t.setContentDescription(main_activity.getString(R.string.els_ui_zoom) + " " + formatZoom(stop));
            t.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    zoomToRatio(stop);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(on ? 40 : 36), dp(on ? 40 : 36));
            lp.gravity = Gravity.CENTER_VERTICAL;
            if( i > 0 )
                lp.leftMargin = dp(6);
            zoom_row.addView(t, lp);
        }
    }

    private static String formatZoom(float ratio) {
        if( ratio < 1.0f )
            return String.format(Locale.US, "%.1f", ratio).replace("0.", ".");
        if( Math.abs(ratio - Math.round(ratio)) < 0.05f )
            return String.valueOf(Math.round(ratio));
        return String.format(Locale.US, "%.1f", ratio);
    }

    private void zoomToRatio(float ratio) {
        Preview preview = main_activity.getPreview();
        int best = 0;
        float best_diff = Float.MAX_VALUE;
        for(int i = 0; i <= preview.getMaxZoom(); i++) {
            float diff = Math.abs(preview.getZoomRatio(i) - ratio);
            if( diff < best_diff ) {
                best_diff = diff;
                best = i;
            }
        }
        preview.zoomTo(best, false, true);
        zoom_key = null;
        refresh();
    }

    private void refreshChips(boolean video, boolean recording) {
        show(chips_scroll, video && !recording);
        if( !video || recording )
            return;
        boolean on = stabilizeOn();
        int current = on ? stabilizeMode() : -1;
        String key = String.valueOf(current);
        if( key.equals(chips_key) )
            return;
        chips_key = key;
        chips.removeAllViews();
        for(int i = 0; i < CHIP_MODES.length; i++) {
            final int mode = CHIP_MODES[i];
            boolean selected = mode == current;
            TextView t = label(shortModeName(mode), 13, true, selected ? Color.BLACK : Color.WHITE);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(16), 0, dp(16), 0);
            t.setBackground(selected ? roundStroke(GOLD, 16, GOLD, 1) : roundStroke(Color.TRANSPARENT, 16, 0x40FFFFFF, 1));
            t.setClickable(true);
            t.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    setElsMode(mode);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
            if( i > 0 )
                lp.leftMargin = dp(8);
            chips.addView(t, lp);
        }
    }

    private void refreshModes(final boolean video, boolean recording) {
        show(mode_strip, !recording);
        if( recording )
            return;
        final boolean pro_available = main_activity.supportsExposureButton();
        boolean pro_open = main_activity.getMainUI().isExposureUIOpen();
        String key = video + ":" + pro_available + ":" + pro_open;
        if( key.equals(modes_key) )
            return;
        modes_key = key;
        mode_strip.removeAllViews();
        addMode(main_activity.getString(R.string.els_ui_video), video && !pro_open, new Runnable() {
            @Override
            public void run() {
                closePro();
                if( !main_activity.getPreview().isVideo() )
                    switchPhotoVideo();
            }
        });
        addMode(main_activity.getString(R.string.els_ui_photo), !video && !pro_open, new Runnable() {
            @Override
            public void run() {
                closePro();
                if( main_activity.getPreview().isVideo() )
                    switchPhotoVideo();
            }
        });
        if( pro_available ) {
            addMode(main_activity.getString(R.string.els_ui_pro), pro_open, new Runnable() {
                @Override
                public void run() {
                    // manual exposure (ISO, shutter speed, exposure) over the current mode
                    main_activity.clickedExposure(null);
                    modes_key = null;
                    refresh();
                }
            });
        }
    }

    private void closePro() {
        if( main_activity.getMainUI().isExposureUIOpen() )
            main_activity.clickedExposure(null);
    }

    private void switchPhotoVideo() {
        main_activity.clickedSwitchVideo(null);
        chips_key = modes_key = pill_key = res_key = null;
        res_check_time = 0;
        refresh();
    }

    private void addMode(String text, boolean selected, final Runnable action) {
        TextView t = label(text, 13, true, selected ? GOLD : 0xFFC7C7CC);
        t.setLetterSpacing(0.05f);
        t.setPadding(dp(10), dp(6), dp(10), dp(6));
        t.setClickable(true);
        t.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if( mode_strip.getChildCount() > 0 )
            lp.leftMargin = dp(10);
        mode_strip.addView(t, lp);
    }

    private void refreshShutterRow(Preview preview, boolean video, boolean recording) {
        shutter.setState(!video ? ShutterView.PHOTO : recording ? ShutterView.RECORDING : ShutterView.VIDEO);
        boolean can_pause = recording && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N;
        show(thumb_frame, !recording);
        show(pause_button, can_pause);
        if( can_pause )
            pause_button.setImageResource(preview.isVideoRecordingPaused() ? R.drawable.ic_play_circle_outline_white_48dp : R.drawable.ic_pause_circle_outline_white_48dp);
        boolean can_snapshot = recording && preview.supportsPhotoVideoRecording();
        show(snapshot_button, can_snapshot);
        show(switch_button, !recording && preview.canSwitchCamera());

        // the gallery thumbnail is kept up to date on the original gallery button: copy it
        View legacy = main_activity.findViewById(R.id.gallery);
        Bitmap bitmap = null;
        if( legacy instanceof ImageView ) {
            Drawable d = ((ImageView)legacy).getDrawable();
            if( d instanceof BitmapDrawable )
                bitmap = ((BitmapDrawable)d).getBitmap();
        }
        if( bitmap != last_thumb || thumb.getDrawable() == null ) {
            last_thumb = bitmap;
            if( bitmap != null ) {
                thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                thumb.setPadding(0, 0, 0, 0);
                thumb.setImageBitmap(bitmap);
            }
            else {
                thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
                thumb.setPadding(dp(8), dp(8), dp(8), dp(8));
                thumb.setImageResource(R.drawable.baseline_photo_library_white_48);
            }
        }
    }

    // ---------------------------------------------------------------- ELS mode

    private void cycleElsMode() {
        if( !stabilizeOn() ) {
            setElsMode(ElsStabilizeMode.AUTO);
            return;
        }
        int current = stabilizeMode();
        // move to the next chip after the current one, skipping "Off"
        int index = 1;
        for(int i = 1; i < CHIP_MODES.length; i++) {
            if( CHIP_MODES[i] == current )
                index = i;
        }
        int next = index + 1 < CHIP_MODES.length ? index + 1 : 1;
        setElsMode(CHIP_MODES[next]);
    }

    /** Sets the stabilization mode (-1 for off), from the next recording. */
    private void setElsMode(int mode) {
        Preview preview = main_activity.getPreview();
        if( preview.isVideoRecording() ) {
            preview.showToast(null, main_activity.getString(R.string.els_ui_next_recording));
            return;
        }
        SharedPreferences.Editor editor = prefs().edit();
        editor.putBoolean(ElsRenderer.PREF_STABILIZE, mode >= 0);
        if( mode >= 0 )
            editor.putString(ElsStabilizeMode.PREF, ElsStabilizeMode.toPref(mode));
        editor.apply();
        if( mode == ElsStabilizeMode.LOCK )
            preview.showToast(null, main_activity.getString(R.string.els_lock_tap_hint));
        // the stabilization frame on the preview depends on the mode
        main_activity.getApplicationInterface().getDrawPreview().updateSettings();
        chips_key = pill_key = null;
        refresh();
        if( sheet_open )
            buildSheetContent();
    }

    // ---------------------------------------------------------------- controls sheet

    private void buildSheet() {
        sheet = new FrameLayout(main_activity);
        sheet.setBackgroundColor(0x99000000);
        sheet.setClickable(true); // tapping the dimmed camera closes the sheet
        sheet.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeSheet();
            }
        });
        sheet.setVisibility(View.GONE);
        overlay.addView(sheet, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        sheet_panel = new LinearLayout(main_activity);
        sheet_panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SHEET_BG);
        float r = dp(22);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        sheet_panel.setBackground(bg);
        sheet_panel.setClickable(true); // don't let taps fall through to close
        sheet_panel.setPadding(dp(18), dp(10), dp(18), dp(24));
        int max_h = (int)(main_activity.getResources().getDisplayMetrics().heightPixels * 0.86f);
        sheet.addView(sheet_panel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, max_h, Gravity.BOTTOM));

        View grabber = new View(main_activity);
        grabber.setBackground(round(0xFF48484A, dp(3)));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(dp(36), dp(5));
        glp.gravity = Gravity.CENTER_HORIZONTAL;
        glp.bottomMargin = dp(12);
        sheet_panel.addView(grabber, glp);

        // header: title, settings, close
        LinearLayout header = new LinearLayout(main_activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label(main_activity.getString(R.string.els_ui_controls_title), 20, true, Color.WHITE);
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.P )
            title.setAccessibilityHeading(true);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        ImageView settings = circleIcon(R.drawable.settings, 30, 6, CARD_BG);
        settings.setColorFilter(GREY_TEXT, PorterDuff.Mode.SRC_IN);
        settings.setContentDescription(main_activity.getString(R.string.action_settings));
        settings.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeSheet();
                main_activity.clickedSettings(null);
            }
        });
        header.addView(settings, new LinearLayout.LayoutParams(dp(30), dp(30)));
        ImageView close = circleIcon(R.drawable.baseline_close_white_48, 30, 7, CARD_BG);
        close.setColorFilter(GREY_TEXT, PorterDuff.Mode.SRC_IN);
        close.setContentDescription(main_activity.getString(R.string.els_ui_close));
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeSheet();
            }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(30), dp(30));
        clp.leftMargin = dp(10);
        header.addView(close, clp);
        sheet_panel.addView(header);

        ScrollView scroll = new ScrollView(main_activity);
        scroll.setVerticalScrollBarEnabled(false);
        sheet_content = new LinearLayout(main_activity);
        sheet_content.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(sheet_content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        slp.topMargin = dp(8);
        sheet_panel.addView(scroll, slp);
    }

    public boolean isSheetOpen() {
        return sheet_open;
    }

    private void openSheet() {
        if( sheet_open )
            return;
        main_activity.closePopup();
        sheet_open = true;
        sheet_needs_reopen = false;
        sheet_back_callback.setEnabled(true);
        buildSheetContent();
        sheet.setVisibility(View.VISIBLE);
        sheet.setAlpha(0.0f);
        sheet.animate().alpha(1.0f).setDuration(180).setListener(null);
        sheet_panel.setTranslationY(dp(400));
        sheet_panel.animate().translationY(0.0f).setDuration(220);
    }

    private void closeSheet() {
        if( !sheet_open )
            return;
        sheet_open = false;
        sheet_back_callback.setEnabled(false);
        sheet_panel.animate().translationY(dp(400)).setDuration(200);
        sheet.animate().alpha(0.0f).setDuration(200).setListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                sheet.setVisibility(View.GONE);
            }
        });
        if( sheet_needs_reopen && !main_activity.getPreview().isVideoRecording() ) {
            // noise reduction and sharpening are set when the camera opens
            sheet_needs_reopen = false;
            main_activity.reopenCamera(true);
        }
        chips_key = pill_key = res_key = modes_key = null;
        res_check_time = 0;
        refresh();
    }

    private void sectionTitle(String text) {
        TextView t = label(text, 12, true, GREY_TEXT);
        t.setLetterSpacing(0.05f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(18);
        lp.bottomMargin = dp(8);
        sheet_content.addView(t, lp);
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(main_activity);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(CARD_BG, dp(14)));
        sheet_content.addView(c, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return c;
    }

    private void divider(LinearLayout card) {
        View d = new View(main_activity);
        d.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.5f)));
        lp.leftMargin = dp(14);
        card.addView(d, lp);
    }

    private LinearLayout rowWithLabel(LinearLayout card, String title, String desc) {
        LinearLayout row = new LinearLayout(main_activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(11), dp(14), dp(11));
        row.setMinimumHeight(dp(48));
        LinearLayout text = new LinearLayout(main_activity);
        text.setOrientation(LinearLayout.VERTICAL);
        text.addView(label(title, 15, false, Color.WHITE));
        if( desc != null ) {
            TextView d = label(desc, 12, false, GREY_TEXT);
            d.setPadding(0, dp(3), 0, 0);
            text.addView(d);
        }
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        card.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private interface Pick {
        void pick(int index);
    }

    /** A segmented control: labels side by side, the chosen one raised. */
    private View segmented(String [] labels, int selected, final Pick pick) {
        LinearLayout seg = new LinearLayout(main_activity);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(dp(2), dp(2), dp(2), dp(2));
        seg.setBackground(round(SHEET_BG, dp(9)));
        for(int i = 0; i < labels.length; i++) {
            final int index = i;
            boolean on = i == selected;
            TextView t = label(labels[i], 13, true, on ? Color.WHITE : GREY_TEXT);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(10), 0, dp(10), 0);
            t.setMinWidth(dp(40));
            if( on )
                t.setBackground(round(0xFF48484A, dp(7)));
            t.setClickable(true);
            t.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    pick.pick(index);
                    buildSheetContent();
                }
            });
            seg.addView(t, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)));
        }
        return seg;
    }

    /** An on/off switch in the iOS style. */
    private View toggle(boolean on, final Runnable flip) {
        FrameLayout track = new FrameLayout(main_activity);
        track.setPadding(dp(2), dp(2), dp(2), dp(2));
        track.setBackground(round(on ? GOLD : 0xFF48484A, dp(16)));
        View knob = new View(main_activity);
        knob.setBackground(round(Color.WHITE, dp(14)));
        track.addView(knob, new FrameLayout.LayoutParams(dp(27), dp(27), on ? Gravity.END : Gravity.START));
        track.setClickable(true);
        track.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                flip.run();
                buildSheetContent();
            }
        });
        track.setLayoutParams(new LinearLayout.LayoutParams(dp(51), dp(31)));
        return track;
    }

    private void buildSheetContent() {
        sheet_content.removeAllViews();
        final SharedPreferences sp = prefs();
        final boolean recording = main_activity.getPreview().isVideoRecording();

        // --- stabilization
        sectionTitle(main_activity.getString(R.string.els_ui_section_els));
        final boolean on = stabilizeOn();
        LinearLayout c = card();
        LinearLayout row = rowWithLabel(c, main_activity.getString(R.string.preference_els_stabilize), main_activity.getString(R.string.els_ui_els_desc));
        row.addView(toggle(on, new Runnable() {
            @Override
            public void run() {
                setElsMode(stabilizeOn() ? -1 : stabilizeMode());
            }
        }));
        String [] entries = main_activity.getResources().getStringArray(R.array.preference_els_stabilize_mode_entries);
        int current = stabilizeMode();
        for(int i = 1; i < CHIP_MODES.length; i++) {
            final int mode = CHIP_MODES[i];
            String desc = mode < entries.length ? entries[mode] : "";
            int colon = desc.indexOf(": ");
            if( colon >= 0 )
                desc = desc.substring(colon + 2);
            desc = Character.toUpperCase(desc.charAt(0)) + desc.substring(1) + ".";
            addModeRow(shortModeName(mode), desc, on && mode == current, new Runnable() {
                @Override
                public void run() {
                    setElsMode(mode);
                }
            });
        }

        // --- colour and detail
        sectionTitle(main_activity.getString(R.string.els_ui_section_colour));
        c = card();
        final String [] look_values = {"auto", "natural", "vivid", "soft", "desharpen", "off"};
        String [] look_labels = {
                main_activity.getString(R.string.els_ui_look_auto), main_activity.getString(R.string.els_ui_look_natural),
                main_activity.getString(R.string.els_ui_look_vivid), main_activity.getString(R.string.els_ui_look_soft),
                main_activity.getString(R.string.els_ui_look_desharpen), main_activity.getString(R.string.els_ui_off)};
        String look = sp.getString(ElsRenderer.PREF_MODE, ElsRenderer.PREF_MODE_DEFAULT);
        LinearLayout look_row = rowWithLabel(c, main_activity.getString(R.string.els_ui_look), main_activity.getString(R.string.els_ui_look_desc));
        look_row.setOrientation(LinearLayout.VERTICAL);
        look_row.setGravity(Gravity.START);
        HorizontalScrollView look_scroll = new HorizontalScrollView(main_activity);
        look_scroll.setHorizontalScrollBarEnabled(false);
        look_scroll.addView(segmented(look_labels, indexOf(look_values, look), new Pick() {
            @Override
            public void pick(int index) {
                sp.edit().putString(ElsRenderer.PREF_MODE, look_values[index]).apply();
            }
        }));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(10);
        look_row.addView(look_scroll, llp);
        divider(c);

        // sharpening: unset means the ELS default (off for video)
        final String [] sharp_values = {null, "off", CameraController.EDGE_MODE_DEFAULT};
        String sharp = sp.contains(PreferenceKeys.EdgeModePreferenceKey) ? sp.getString(PreferenceKeys.EdgeModePreferenceKey, null) : null;
        int sharp_index = sharp == null ? 0 : "off".equals(sharp) ? 1 : 2;
        row = rowWithLabel(c, main_activity.getString(R.string.els_ui_sharpening), main_activity.getString(R.string.els_ui_sharpening_desc));
        row.addView(segmented(new String[]{main_activity.getString(R.string.els_ui_look_auto), main_activity.getString(R.string.els_ui_off), main_activity.getString(R.string.els_ui_on)}, sharp_index, new Pick() {
            @Override
            public void pick(int index) {
                if( blockedWhileRecording(recording) )
                    return;
                SharedPreferences.Editor e = sp.edit();
                if( sharp_values[index] == null )
                    e.remove(PreferenceKeys.EdgeModePreferenceKey);
                else
                    e.putString(PreferenceKeys.EdgeModePreferenceKey, sharp_values[index]);
                e.apply();
                sheet_needs_reopen = true;
            }
        }));
        divider(c);

        final String [] nr_values = {CameraController.NOISE_REDUCTION_MODE_DEFAULT, "off", "fast", "high_quality"};
        String nr = sp.getString(PreferenceKeys.CameraNoiseReductionModePreferenceKey, CameraController.NOISE_REDUCTION_MODE_DEFAULT);
        row = rowWithLabel(c, main_activity.getString(R.string.els_ui_noise), null);
        row.addView(segmented(new String[]{main_activity.getString(R.string.els_ui_look_auto), main_activity.getString(R.string.els_ui_off),
                main_activity.getString(R.string.els_ui_low), main_activity.getString(R.string.els_ui_high)}, Math.max(0, indexOf(nr_values, nr)), new Pick() {
            @Override
            public void pick(int index) {
                if( blockedWhileRecording(recording) )
                    return;
                sp.edit().putString(PreferenceKeys.CameraNoiseReductionModePreferenceKey, nr_values[index]).apply();
                sheet_needs_reopen = true;
            }
        }));

        // --- output
        sectionTitle(main_activity.getString(R.string.els_ui_section_output));
        c = card();
        final boolean quality = ElsRenderer.CAPTURE_QUALITY.equals(sp.getString(ElsRenderer.PREF_CAPTURE, ElsRenderer.PREF_CAPTURE_DEFAULT));
        row = rowWithLabel(c, main_activity.getString(R.string.els_ui_video_capture), main_activity.getString(quality ? R.string.els_ui_capture_quality_desc : R.string.els_ui_capture_performance_desc));
        row.addView(segmented(new String[]{main_activity.getString(R.string.els_ui_quality), main_activity.getString(R.string.els_ui_performance)}, quality ? 0 : 1, new Pick() {
            @Override
            public void pick(int index) {
                if( blockedWhileRecording(recording) )
                    return;
                sp.edit().putString(ElsRenderer.PREF_CAPTURE, index == 0 ? ElsRenderer.CAPTURE_QUALITY : ElsRenderer.CAPTURE_PERFORMANCE).apply();
                main_activity.getApplicationInterface().getDrawPreview().updateSettings(); // the stabilization frame depends on this
            }
        }));
        divider(c);
        row = rowWithLabel(c, main_activity.getString(R.string.els_ui_photo_res), null);
        CameraController.Size size = main_activity.getPreview().getCurrentPictureSize();
        TextView res = label(size == null ? main_activity.getString(R.string.els_ui_full_res) : size.width + " × " + size.height, 14, true, GOLD);
        row.addView(res);

        // --- more
        sectionTitle(main_activity.getString(R.string.els_ui_section_more));
        c = card();
        row = rowWithLabel(c, main_activity.getString(R.string.els_ui_quick_menu), main_activity.getString(R.string.els_ui_quick_menu_desc));
        row.setClickable(true);
        row.setBackground(round(Color.TRANSPARENT, dp(14)));
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeSheet();
                main_activity.clickedPopupSettings(null);
            }
        });
        row.addView(chevron());
        divider(c);
        row = rowWithLabel(c, main_activity.getString(R.string.action_settings), null);
        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeSheet();
                main_activity.clickedSettings(null);
            }
        });
        row.addView(chevron());

        TextView note = label(main_activity.getString(R.string.els_ui_footnote), 11, false, 0xFF8E8E93);
        note.setLineSpacing(0, 1.3f);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(12);
        sheet_content.addView(note, nlp);
    }

    private TextView chevron() {
        return label("›", 22, false, 0xFF8E8E93);
    }

    private boolean blockedWhileRecording(boolean recording) {
        if( recording ) {
            main_activity.getPreview().showToast(null, main_activity.getString(R.string.els_ui_next_recording));
            return true;
        }
        return false;
    }

    private static int indexOf(String [] values, String value) {
        for(int i = 0; i < values.length; i++) {
            if( values[i].equals(value) )
                return i;
        }
        return -1;
    }

    private void addModeRow(String title, String desc, boolean selected, final Runnable pick) {
        LinearLayout row = new LinearLayout(main_activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(10), dp(14), dp(10));
        row.setBackground(roundStroke(CARD_BG, 14, selected ? GOLD : CARD_BG, 1.5f));
        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pick.run();
            }
        });

        ImageView icon = new ImageView(main_activity);
        icon.setImageResource(R.drawable.baseline_remove_red_eye_white_48);
        icon.setPadding(dp(8), dp(8), dp(8), dp(8));
        icon.setBackground(round(selected ? GOLD : DIVIDER, dp(10)));
        icon.setColorFilter(selected ? Color.BLACK : Color.WHITE, PorterDuff.Mode.SRC_IN);
        row.addView(icon, new LinearLayout.LayoutParams(dp(34), dp(34)));

        LinearLayout text = new LinearLayout(main_activity);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setPadding(dp(12), 0, dp(12), 0);
        text.addView(label(title, 15, true, Color.WHITE));
        TextView d = label(desc, 12, false, GREY_TEXT);
        d.setPadding(0, dp(2), 0, 0);
        d.setLineSpacing(0, 1.2f);
        text.addView(d);
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        View radio = new View(main_activity);
        GradientDrawable rd = new GradientDrawable();
        rd.setShape(GradientDrawable.OVAL);
        rd.setColor(Color.TRANSPARENT);
        rd.setStroke(dp(selected ? 5 : 2), selected ? GOLD : 0xFF636366);
        radio.setBackground(rd);
        row.addView(radio, new LinearLayout.LayoutParams(dp(18), dp(18)));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        sheet_content.addView(row, lp);
    }

    // ---------------------------------------------------------------- shutter

    /** The shutter: a white ring around a white disc (photo), a red disc (video) or a red
     *  rounded square (recording). */
    static class ShutterView extends View {
        static final int PHOTO = 0, VIDEO = 1, RECORDING = 2;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final float dp;
        private int state = -1;

        ShutterView(Context context) {
            super(context);
            dp = context.getResources().getDisplayMetrics().density;
        }

        void setState(int state) {
            if( this.state != state ) {
                this.state = state;
                setContentDescription(getResources().getString(state == PHOTO ? R.string.take_photo : state == VIDEO ? R.string.start_video : R.string.stop_video));
                invalidate();
            }
        }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2.0f, cy = getHeight() / 2.0f;
            float outer = Math.min(cx, cy);
            float ring = 4 * dp;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(ring);
            paint.setColor(Color.WHITE);
            canvas.drawCircle(cx, cy, outer - ring / 2, paint);
            paint.setStyle(Paint.Style.FILL);
            float scale = isPressed() ? 0.88f : 1.0f;
            if( state == RECORDING ) {
                float half = 15 * dp * scale;
                rect.set(cx - half, cy - half, cx + half, cy + half);
                paint.setColor(RED);
                canvas.drawRoundRect(rect, 7 * dp, 7 * dp, paint);
            }
            else {
                paint.setColor(state == VIDEO ? RED : (isPressed() ? 0xFFE5E5EA : Color.WHITE));
                canvas.drawCircle(cx, cy, (outer - ring - 3 * dp) * scale, paint);
            }
        }
    }
}
