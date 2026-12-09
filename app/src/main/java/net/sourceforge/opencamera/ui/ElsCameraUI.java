package net.sourceforge.opencamera.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.view.animation.DecelerateInterpolator;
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
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import net.sourceforge.opencamera.MainActivity;
import net.sourceforge.opencamera.MyApplicationInterface;
import net.sourceforge.opencamera.MyDebug;
import net.sourceforge.opencamera.PreferenceKeys;
import net.sourceforge.opencamera.R;
import net.sourceforge.opencamera.cameracontroller.CameraController;
import net.sourceforge.opencamera.cameracontroller.ElsMotionEstimator;
import net.sourceforge.opencamera.cameracontroller.ElsRenderer;
import net.sourceforge.opencamera.cameracontroller.ElsStabilizeMode;
import net.sourceforge.opencamera.preview.Preview;

/** ELS camera screen: simple, clean controls drawn over the camera preview.
 *
 *  - Top bar (black): flash, the active feature (ELS mode, HDR, time-lapse...) or the recording
 *    time, and the menu button.
 *  - Menu (drops down from the top): video resolution or photo timer, then round buttons for
 *    Settings, Stabilise, Gridlines, Timer and the ELS controls sheet.
 *  - Bottom (black): zoom pills, the Video / Photo / Pro / More strip, and the gallery, shutter
 *    and switch-camera row (pause and snapshot while recording).
 *  - More: the extra photo and video features (HDR, Night, Panorama, Time-lapse...).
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
    private static final int ROUND_BTN = 0xFF2A2A2C;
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

    // ELS stabilization modes, in the order shown; -1 is "Off"
    private static final int [] CHIP_MODES = {
            -1, ElsStabilizeMode.AUTO, ElsStabilizeMode.STANDARD, ElsStabilizeMode.WALK,
            ElsStabilizeMode.PAN, ElsStabilizeMode.SUPER_STEADY, ElsStabilizeMode.LOCK
    };

    private static final String [] TIMER_VALUES = {"0", "3", "10"};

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
    private ImageView menu_button;
    private ImageView sharp_button; // video: opens the sharpness slider
    private LinearLayout sharp_panel; // the sharpness slider, over the zoom pills
    private TextView sharp_label;
    private SeekBar sharp_bar;
    private boolean sharp_open;
    private SaveRing save_ring; // around the gallery button while a video is saved
    private boolean was_recording;
    private LinearLayout stability;
    private LinearLayout stability_bars_row;
    private final View [] stability_bars = new View[5];
    private TextView hud_text; // under the bars: recording frame rate and phone temperature
    private long hud_temperature_time;
    private String hud_temperature;
    private LinearLayout bottom;
    private LinearLayout zoom_row;
    private LinearLayout mode_strip;
    private HorizontalScrollView mode_scroll;
    private FrameLayout thumb_frame;
    private ImageView thumb;
    private ImageView pause_button;
    private ShutterView shutter;
    private ImageView switch_button;
    private ImageView snapshot_button;

    // the menu that drops down from the top
    private FrameLayout menu;
    private LinearLayout menu_panel;
    private boolean menu_open;

    // the More features panel
    private FrameLayout more;
    private LinearLayout more_panel;
    private boolean more_open;

    private FrameLayout sheet;
    private LinearLayout sheet_panel;
    private LinearLayout sheet_content;
    private boolean sheet_open;
    private boolean sheet_needs_reopen; // a camera setting changed in the sheet
    private OnBackPressedCallback back_callback;

    // last shown state, so views are only touched when something changes
    private String modes_key, zoom_key, flash_key, pill_key;
    private long last_refresh_error = 0;
    private Bitmap last_thumb;
    private int insets_top, insets_bottom, insets_left, insets_right;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if( !resumed )
                return;
            try {
                refresh();
            }
            catch(RuntimeException e) {
                // e.g. while the camera reopens after switching photo/video: never close the app
                // for the on-screen controls; log it (at most every few seconds) to find the cause
                Log.e(TAG, "refresh failed: " + e);
                long now = System.currentTimeMillis();
                if( now - last_refresh_error > 5000 ) {
                    last_refresh_error = now;
                    net.sourceforge.opencamera.ElsDiagnostics.error("camera screen refresh failed", e);
                }
                modes_key = zoom_key = flash_key = pill_key = null; // redraw everything next time
            }
            handler.postDelayed(this, TICK_MS);
        }
    };

    public ElsCameraUI(MainActivity main_activity) {
        this.main_activity = main_activity;
        // controls a little smaller on small phones and a little bigger on tablets, so they suit
        // the screen (the layout itself also adapts: see the Bounded layouts)
        int smallest_dp = main_activity.getResources().getConfiguration().smallestScreenWidthDp;
        float scale = smallest_dp > 0 && smallest_dp < 340 ? 0.88f : smallest_dp >= 600 ? 1.12f : 1.0f;
        this.dp = main_activity.getResources().getDisplayMetrics().density * scale;
    }

    /** A LinearLayout no wider than max_width (pixels, 0 for no limit), and if height_fraction is
     *  set, exactly that share of the height its parent offers: panels stay a comfortable size
     *  on tablets and in landscape, and follow the screen when it rotates. */
    static class BoundedLinearLayout extends LinearLayout {
        int max_width;
        float height_fraction;

        BoundedLinearLayout(Context context) {
            super(context);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(boundWidth(widthMeasureSpec, max_width), boundHeight(heightMeasureSpec, height_fraction));
        }
    }

    /** As BoundedLinearLayout, for a FrameLayout. */
    static class BoundedFrameLayout extends FrameLayout {
        int max_width;

        BoundedFrameLayout(Context context) {
            super(context);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(boundWidth(widthMeasureSpec, max_width), heightMeasureSpec);
        }
    }

    private static int boundWidth(int spec, int max_width) {
        int mode = View.MeasureSpec.getMode(spec);
        if( max_width <= 0 || mode == View.MeasureSpec.UNSPECIFIED || View.MeasureSpec.getSize(spec) <= max_width )
            return spec;
        return View.MeasureSpec.makeMeasureSpec(max_width, mode);
    }

    private static int boundHeight(int spec, float fraction) {
        if( fraction <= 0.0f || View.MeasureSpec.getMode(spec) == View.MeasureSpec.UNSPECIFIED )
            return spec;
        return View.MeasureSpec.makeMeasureSpec((int)(View.MeasureSpec.getSize(spec) * fraction), View.MeasureSpec.EXACTLY);
    }

    private int dp(float v) {
        return (int)(v * dp + 0.5f);
    }

    private String str(int id) {
        return main_activity.getString(id);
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
        buildMore();
        buildMenu();
        buildSheet();

        overlay.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                insets_top = insets.getSystemWindowInsetTop();
                insets_bottom = insets.getSystemWindowInsetBottom();
                // in landscape, a camera cutout or the navigation bar can be at a side
                insets_left = insets.getSystemWindowInsetLeft();
                insets_right = insets.getSystemWindowInsetRight();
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

        back_callback = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                if( sheet_open )
                    closeSheet();
                else if( sharp_open )
                    setSharpnessOpen(false);
                else if( menu_open )
                    closeMenu();
                else if( more_open )
                    closeMore();
                updateBackCallback();
            }
        };
        main_activity.getOnBackPressedDispatcher().addCallback(main_activity, back_callback);
    }

    private void updateBackCallback() {
        if( back_callback != null )
            back_callback.setEnabled(sheet_open || sharp_open || menu_open || more_open);
    }

    public void onResume() {
        resumed = true;
        modes_key = zoom_key = flash_key = pill_key = null;
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    public void onPause() {
        resumed = false;
        handler.removeCallbacks(tick);
        if( sheet_open )
            closeSheet();
        if( menu_open )
            closeMenu();
        if( more_open )
            closeMore();
    }

    private void applyInsets() {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)top_bar.getLayoutParams();
        lp.height = insets_top + dp(56);
        top_bar.setLayoutParams(lp);
        top_bar.setPadding(dp(12) + insets_left, insets_top, dp(12) + insets_right, 0);
        lp = (FrameLayout.LayoutParams)stability.getLayoutParams();
        lp.topMargin = insets_top + dp(56 + 12);
        lp.rightMargin = dp(16) + insets_right;
        stability.setLayoutParams(lp);
        bottom.setPadding(insets_left, 0, insets_right, insets_bottom);
        menu_panel.setPadding(dp(20), insets_top + dp(14), dp(20), dp(22));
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
        top_bar.setBackgroundColor(Color.BLACK);
        top_bar.setClickable(true); // taps on the bar don't reach the camera below
        top_bar.setPadding(dp(12), 0, dp(12), 0);
        overlay.addView(top_bar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56), Gravity.TOP));

        flash_button = circleIcon(R.drawable.flash_off, 44, 10, Color.TRANSPARENT);
        flash_button.setContentDescription(str(R.string.flash_mode));
        flash_button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                main_activity.clickedCycleFlash(null);
                flash_key = null;
                refresh();
            }
        });
        top_bar.addView(flash_button, new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START | Gravity.CENTER_VERTICAL));

        // the active feature: ELS mode in video, HDR / Night etc in photo. Tap to change or clear.
        els_pill = label("", 13, true, GOLD);
        els_pill.setLetterSpacing(0.04f);
        els_pill.setGravity(Gravity.CENTER_VERTICAL);
        els_pill.setPadding(dp(12), 0, dp(12), 0);
        els_pill.setCompoundDrawablePadding(dp(6));
        els_pill.setClickable(true);
        els_pill.setContentDescription(str(R.string.els_ui_change_els_mode));
        els_pill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                clickedFeaturePill();
            }
        });
        els_pill.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                openSheet();
                return true;
            }
        });
        top_bar.addView(els_pill, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36), Gravity.CENTER));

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

        menu_button = circleIcon(R.drawable.els_ic_menu, 44, 11, Color.TRANSPARENT);
        menu_button.setContentDescription(str(R.string.els_ui_menu));
        menu_button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( menu_open )
                    closeMenu();
                else
                    openMenu();
            }
        });
        top_bar.addView(menu_button, new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END | Gravity.CENTER_VERTICAL));

        sharp_button = circleIcon(R.drawable.els_ic_sharpness, 44, 12, Color.TRANSPARENT);
        sharp_button.setContentDescription(str(R.string.els_ui_sharpness));
        sharp_button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setSharpnessOpen(!sharp_open);
            }
        });
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END | Gravity.CENTER_VERTICAL);
        slp.rightMargin = dp(46);
        top_bar.addView(sharp_button, slp);
    }

    /** The sharpness slider: shown over the zoom pills when the sharpness button is pressed. */
    private void buildSharpnessPanel() {
        sharp_panel = new LinearLayout(main_activity);
        sharp_panel.setOrientation(LinearLayout.VERTICAL);
        sharp_panel.setPadding(dp(16), dp(10), dp(16), dp(6));
        sharp_panel.setBackground(round(0x99000000, dp(18)));
        sharp_panel.setClickable(true); // taps on it don't focus the camera below
        sharp_label = label("", 12, true, GOLD);
        sharp_label.setLetterSpacing(0.04f);
        sharp_label.setGravity(Gravity.CENTER);
        sharp_panel.addView(sharp_label, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sharp_bar = new SeekBar(main_activity);
        sharp_bar.setMax(ElsRenderer.SHARPNESS_MAX);
        sharp_bar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        sharp_bar.setProgressBackgroundTintList(ColorStateList.valueOf(0x66FFFFFF));
        sharp_bar.setThumbTintList(ColorStateList.valueOf(GOLD));
        sharp_bar.setContentDescription(str(R.string.els_ui_sharpness));
        sharp_bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean from_user) {
                if( !from_user )
                    return;
                prefs().edit().putInt(ElsRenderer.PREF_SHARPNESS, progress).apply();
                updateSharpnessLabel(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
        sharp_panel.addView(sharp_bar, blp);
        sharp_panel.setVisibility(View.GONE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(300), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        lp.bottomMargin = dp(10);
        bottom.addView(sharp_panel, lp);
    }

    private void updateSharpnessLabel(int level) {
        sharp_label.setText((str(R.string.els_ui_sharpness) + "  " + level + " · " + ElsRenderer.sharpnessName(level)).toUpperCase(Locale.getDefault()));
    }

    private void setSharpnessOpen(boolean open) {
        sharp_open = open;
        updateBackCallback();
        if( open ) {
            int level = ElsRenderer.sharpnessFromPrefs(prefs());
            sharp_bar.setProgress(level);
            updateSharpnessLabel(level);
        }
        show(sharp_panel, open);
        if( sharp_button != null ) {
            if( open )
                sharp_button.setColorFilter(GOLD, PorterDuff.Mode.SRC_IN);
            else
                sharp_button.clearColorFilter();
        }
    }

    /** A ring around the gallery button that fills while a video is being saved. */
    static class SaveRing extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private final float stroke, outset;
        private float progress;
        private boolean running;
        private ValueAnimator anim;
        private final Runnable timeout = new Runnable() {
            @Override
            public void run() {
                finish();
            }
        };

        SaveRing(Context context, float stroke, float outset) {
            super(context);
            this.stroke = stroke;
            this.outset = outset;
            track.setStyle(Paint.Style.STROKE);
            track.setStrokeWidth(stroke);
            track.setColor(0x40FFFFFF);
            arc.setStyle(Paint.Style.STROKE);
            arc.setStrokeWidth(stroke);
            arc.setStrokeCap(Paint.Cap.ROUND);
            arc.setColor(GOLD);
            setAlpha(0.0f);
        }

        /** Starts filling towards nearly full (the real end comes with finish()). */
        void start() {
            running = true;
            removeCallbacks(timeout);
            if( anim != null )
                anim.cancel();
            animate().cancel();
            progress = 0.0f;
            setAlpha(1.0f);
            anim = ValueAnimator.ofFloat(0.0f, 0.9f);
            anim.setDuration(2500);
            anim.setInterpolator(new DecelerateInterpolator(1.5f));
            anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator a) {
                    progress = (Float)a.getAnimatedValue();
                    invalidate();
                }
            });
            anim.start();
            postDelayed(timeout, 8000); // never left spinning
        }

        boolean isRunning() {
            return running;
        }

        /** Completes the ring, then fades it out. */
        void finish() {
            if( !running )
                return;
            running = false;
            removeCallbacks(timeout);
            if( anim != null )
                anim.cancel();
            anim = ValueAnimator.ofFloat(progress, 1.0f);
            anim.setDuration(250);
            anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator a) {
                    progress = (Float)a.getAnimatedValue();
                    invalidate();
                }
            });
            anim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator a) {
                    animate().alpha(0.0f).setDuration(300).start();
                }
            });
            anim.start();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if( getAlpha() <= 0.0f )
                return;
            float half = stroke / 2.0f;
            oval.set(-outset + half, -outset + half, getWidth() + outset - half, getHeight() + outset - half);
            canvas.drawOval(oval, track);
            canvas.drawArc(oval, -90.0f, 360.0f * progress, false, arc);
        }
    }

    private void buildStabilityMeter() {
        stability = new LinearLayout(main_activity);
        stability.setOrientation(LinearLayout.VERTICAL);
        stability.setGravity(Gravity.END);
        stability.setPadding(dp(9), dp(7), dp(9), dp(7));
        stability.setBackground(round(0x8C000000, dp(8)));
        stability.setContentDescription(str(R.string.els_ui_stability));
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
        blp.gravity = Gravity.END;
        stability.addView(bars, blp);
        stability_bars_row = bars;

        // the recording's frame rate and the phone's temperature, under the bars
        hud_text = new TextView(main_activity);
        hud_text.setTextColor(Color.WHITE);
        hud_text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        hud_text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        hud_text.setSingleLine(true);
        hud_text.setGravity(Gravity.END);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.gravity = Gravity.END;
        stability.addView(hud_text, hlp);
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
        zoom_row.setPadding(dp(3), dp(3), dp(3), dp(3));
        zoom_row.setBackground(round(0x59000000, dp(22)));
        LinearLayout.LayoutParams zlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        zlp.gravity = Gravity.CENTER_HORIZONTAL;
        zlp.bottomMargin = dp(10);
        buildSharpnessPanel();
        bottom.addView(zoom_row, zlp);

        // Video / Photo / Pro / More, over the bottom of the preview
        mode_scroll = new HorizontalScrollView(main_activity);
        mode_scroll.setHorizontalScrollBarEnabled(false);
        mode_scroll.setFillViewport(true);
        mode_strip = new LinearLayout(main_activity);
        mode_strip.setOrientation(LinearLayout.HORIZONTAL);
        mode_strip.setGravity(Gravity.CENTER);
        mode_strip.setPadding(dp(12), dp(6), dp(12), dp(10));
        mode_scroll.addView(mode_strip, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bottom.addView(mode_scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout panel = new LinearLayout(main_activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.BLACK);
        panel.setClickable(true); // taps on the panel don't focus the camera below
        bottom.addView(panel, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // gallery / shutter / switch camera: on wide screens (tablets, landscape) kept together in
        // the middle rather than spread to the far edges
        BoundedFrameLayout row = new BoundedFrameLayout(main_activity);
        row.max_width = dp(440);
        row.setPadding(dp(40), dp(16), dp(40), dp(24));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(124));
        rlp.gravity = Gravity.CENTER_HORIZONTAL;
        panel.addView(row, rlp);

        thumb_frame = new FrameLayout(main_activity);
        thumb_frame.setBackground(roundStroke(0xFF2C2C2E, 24, 0xCCFFFFFF, 1.5f));
        thumb_frame.setPadding(dp(2), dp(2), dp(2), dp(2));
        thumb = new ImageView(main_activity);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        thumb.setClipToOutline(true);
        thumb_frame.addView(thumb, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // drawn over the frame's border (the padding), so let it draw there
        thumb_frame.setClipChildren(false);
        thumb_frame.setClipToPadding(false);
        save_ring = new SaveRing(main_activity, dp(3), dp(2));
        save_ring.setContentDescription(str(R.string.els_ui_saving_video));
        thumb_frame.addView(save_ring, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        thumb_frame.setClickable(true);
        thumb_frame.setContentDescription(str(R.string.gallery));
        thumb_frame.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                main_activity.clickedGallery(null);
            }
        });
        row.addView(thumb_frame, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START | Gravity.CENTER_VERTICAL));

        pause_button = circleIcon(R.drawable.ic_pause_circle_outline_white_48dp, 48, 8, ROUND_BTN);
        pause_button.setContentDescription(str(R.string.pause_video));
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
        shutter.setContentDescription(str(R.string.take_photo));
        shutter.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if( sheet_open || menu_open )
                    return;
                if( more_open )
                    closeMore();
                main_activity.clickedTakePhoto(null);
                refresh();
            }
        });
        row.addView(shutter, new FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER));

        switch_button = circleIcon(R.drawable.switch_camera, 48, 11, ROUND_BTN);
        switch_button.setContentDescription(str(R.string.switch_to_front_camera));
        switch_button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                main_activity.clickedSwitchCamera(null);
                zoom_key = null;
            }
        });
        row.addView(switch_button, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END | Gravity.CENTER_VERTICAL));

        snapshot_button = circleIcon(R.drawable.ic_photo_camera_white_48dp, 48, 11, ROUND_BTN);
        snapshot_button.setContentDescription(str(R.string.take_photo));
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

    /** Short name of a mode for the pill and the menu. */
    private String shortModeName(int mode) {
        switch( mode ) {
            case -1: return str(R.string.els_ui_off);
            case ElsStabilizeMode.AUTO: return str(R.string.els_ui_mode_auto);
            case ElsStabilizeMode.WALK: return str(R.string.els_ui_mode_walk);
            case ElsStabilizeMode.PAN: return str(R.string.els_ui_mode_pan);
            case ElsStabilizeMode.SUPER_STEADY: return str(R.string.els_ui_mode_steady);
            case ElsStabilizeMode.LOCK: return str(R.string.els_ui_mode_lock);
            default: return str(R.string.els_ui_mode_standard);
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
        if( recording && (menu_open || more_open) ) {
            if( menu_open )
                closeMenu();
            if( more_open )
                closeMore();
        }

        refreshFlash(preview);
        refreshPill(preview, video, recording);
        show(menu_button, !recording);
        show(sharp_button, video && !recording);
        if( sharp_open && (!video || recording || more_open || menu_open) )
            setSharpnessOpen(false);
        if( was_recording && !recording && save_ring != null )
            save_ring.start(); // a video is being saved: fill the ring until its thumbnail arrives
        was_recording = recording;
        refreshStability(preview, recording);
        refreshZoom(preview);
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

    // ---------------------------------------------------------------- extra features (More)

    /** One extra feature: a photo mode, or a video capture rate (time-lapse / slow motion). */
    private static class Feature {
        final int name, icon;
        final MyApplicationInterface.PhotoMode photo_mode; // null for video features
        final float capture_rate; // video features only
        Feature(int name, int icon, MyApplicationInterface.PhotoMode photo_mode, float capture_rate) {
            this.name = name;
            this.icon = icon;
            this.photo_mode = photo_mode;
            this.capture_rate = capture_rate;
        }
    }

    private static String photoModePref(MyApplicationInterface.PhotoMode mode) {
        switch( mode ) {
            case DRO: return "preference_photo_mode_dro";
            case HDR: return "preference_photo_mode_hdr";
            case ExpoBracketing: return "preference_photo_mode_expo_bracketing";
            case FocusBracketing: return "preference_photo_mode_focus_bracketing";
            case FastBurst: return "preference_photo_mode_fast_burst";
            case NoiseReduction: return "preference_photo_mode_noise_reduction";
            case Panorama: return "preference_photo_mode_panorama";
            default: return "preference_photo_mode_std";
        }
    }

    private List<Feature> photoFeatures() {
        List<Feature> list = new ArrayList<>();
        if( main_activity.supportsHDR() )
            list.add(new Feature(R.string.els_ui_hdr, R.drawable.ic_hdr_on_white_48dp, MyApplicationInterface.PhotoMode.HDR, 0));
        if( main_activity.supportsNoiseReduction() )
            list.add(new Feature(R.string.els_ui_night, R.drawable.baseline_bedtime_white_48, MyApplicationInterface.PhotoMode.NoiseReduction, 0));
        if( main_activity.supportsDRO() )
            list.add(new Feature(R.string.els_ui_dro, R.drawable.dro_icon, MyApplicationInterface.PhotoMode.DRO, 0));
        if( main_activity.supportsPanorama() )
            list.add(new Feature(R.string.els_ui_panorama, R.drawable.baseline_panorama_horizontal_white_48, MyApplicationInterface.PhotoMode.Panorama, 0));
        if( main_activity.supportsFastBurst() )
            list.add(new Feature(R.string.els_ui_burst, R.drawable.ic_burst_mode_white_48dp, MyApplicationInterface.PhotoMode.FastBurst, 0));
        if( main_activity.supportsExpoBracketing() )
            list.add(new Feature(R.string.els_ui_expo_stack, R.drawable.ic_exposure_white_48dp, MyApplicationInterface.PhotoMode.ExpoBracketing, 0));
        if( main_activity.supportsFocusBracketing() )
            list.add(new Feature(R.string.els_ui_focus_stack, R.drawable.els_mode_focus_bracketing, MyApplicationInterface.PhotoMode.FocusBracketing, 0));
        return list;
    }

    private List<Feature> videoFeatures() {
        List<Feature> list = new ArrayList<>();
        List<Float> rates = main_activity.getApplicationInterface().getSupportedVideoCaptureRates();
        float timelapse = 0, slowmo = 0;
        for(float r : rates) {
            if( r > 1.0f + 1.0e-5f ) {
                // prefer 4x for time-lapse, else the nearest
                if( timelapse == 0 || Math.abs(r - 4.0f) < Math.abs(timelapse - 4.0f) )
                    timelapse = r;
            }
            else if( r < 1.0f - 1.0e-5f ) {
                if( slowmo == 0 || r < slowmo )
                    slowmo = r;
            }
        }
        if( timelapse > 0 )
            list.add(new Feature(R.string.els_ui_timelapse, R.drawable.ic_timelapse_white_48dp, null, timelapse));
        if( slowmo > 0 )
            list.add(new Feature(R.string.els_ui_slowmo, R.drawable.ic_slow_motion_video_white_48dp, null, slowmo));
        return list;
    }

    private String captureRateKey() {
        return PreferenceKeys.getVideoCaptureRatePreferenceKey(main_activity.getPreview().getCameraId(), main_activity.getApplicationInterface().getCameraIdSPhysicalPref());
    }

    private float currentCaptureRate() {
        return prefs().getFloat(captureRateKey(), 1.0f);
    }

    private boolean isActive(Feature f) {
        if( f.photo_mode != null )
            return main_activity.getApplicationInterface().getPhotoMode() == f.photo_mode;
        return Math.abs(currentCaptureRate() - f.capture_rate) < 1.0e-4f;
    }

    /** The photo feature or video feature in use, or null. */
    private Feature activeFeature(boolean video) {
        // cheap checks first: this runs on every refresh
        if( video && Math.abs(currentCaptureRate() - 1.0f) < 1.0e-4f )
            return null;
        if( !video && main_activity.getApplicationInterface().getPhotoMode() == MyApplicationInterface.PhotoMode.Standard )
            return null;
        for(Feature f : video ? videoFeatures() : photoFeatures()) {
            if( isActive(f) )
                return f;
        }
        return null;
    }

    /** Turns a feature on (or off, if it is on), switching between photo and video if needed. */
    private void chooseFeature(Feature f) {
        Preview preview = main_activity.getPreview();
        if( preview.isVideoRecording() ) {
            preview.showToast(null, str(R.string.els_ui_next_recording));
            return;
        }
        boolean turn_off = isActive(f);
        SharedPreferences.Editor editor = prefs().edit();
        String toast;
        if( f.photo_mode != null ) {
            editor.putString(PreferenceKeys.PhotoModePreferenceKey, turn_off ? "preference_photo_mode_std" : photoModePref(f.photo_mode));
            toast = turn_off ? main_activity.getString(R.string.els_ui_feature_off, str(f.name)) : str(f.name);
        }
        else {
            editor.putFloat(captureRateKey(), turn_off ? 1.0f : f.capture_rate);
            toast = turn_off ? main_activity.getString(R.string.els_ui_feature_off, str(f.name)) : str(f.name);
        }
        editor.apply();
        main_activity.getApplicationInterface().getDrawPreview().updateSettings(); // the photo mode is cached
        boolean want_video = f.photo_mode == null;
        if( want_video != preview.isVideo() ) {
            switchPhotoVideo();
            preview.showToast(null, toast);
        }
        else {
            main_activity.updateForSettings(true, toast, false, true);
        }
        pill_key = modes_key = null;
        closeMore();
        refresh();
    }

    private void clickedFeaturePill() {
        Preview preview = main_activity.getPreview();
        if( !preview.isVideo() ) {
            // photo: the pill shows the active feature; tap turns it off
            Feature f = activeFeature(false);
            if( f != null )
                chooseFeature(f);
            return;
        }
        Feature f = activeFeature(true);
        if( f != null ) {
            chooseFeature(f);
            return;
        }
        cycleElsMode();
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
        Feature feature = activeFeature(video);
        boolean on = stabilizeOn();
        String key = video + ":" + on + ":" + stabilizeMode() + ":" + (feature == null ? "" : str(feature.name));
        if( key.equals(pill_key) )
            return;
        pill_key = key;
        String text;
        int colour;
        int icon;
        if( feature != null ) {
            text = str(feature.name).toUpperCase(Locale.getDefault()) + "  ✕";
            colour = GOLD;
            icon = feature.icon;
        }
        else if( video ) {
            text = "ELS " + shortModeName(on ? stabilizeMode() : -1).toUpperCase(Locale.getDefault());
            colour = on ? GOLD : Color.WHITE;
            icon = on ? R.drawable.els_stabilize_on : R.drawable.els_stabilize_off;
        }
        else {
            show(els_pill, false);
            return;
        }
        show(els_pill, true);
        els_pill.setText(text);
        els_pill.setTextColor(colour);
        els_pill.setBackground(null);
        Drawable d = main_activity.getResources().getDrawable(icon, main_activity.getTheme()).mutate();
        d.setBounds(0, 0, dp(18), dp(18));
        d.setColorFilter(colour, PorterDuff.Mode.SRC_IN);
        els_pill.setCompoundDrawables(d, null, null, null);
    }

    private void refreshStability(Preview preview, boolean recording) {
        CameraController controller = preview.getCameraController();
        CameraController.ElsStatus status = recording && controller != null ? controller.getElsStatus() : null;
        boolean bars_visible = status != null && status.stabilizing;
        boolean hud_visible = recording && !preview.isVideoRecordingPaused()
                && prefs().getBoolean(ElsRenderer.PREF_HUD, true) && refreshHud(status);
        show(stability, bars_visible || hud_visible);
        show(hud_text, hud_visible);
        show(stability_bars_row, bars_visible);
        if( !bars_visible )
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

    /** Sets the text under the stability bars: the recording frame rate and the phone's
     *  (battery) temperature. Returns false if there is nothing to show. */
    private boolean refreshHud(CameraController.ElsStatus status) {
        long now = System.currentTimeMillis();
        if( hud_temperature_time == 0 || now < hud_temperature_time || now > hud_temperature_time + 10000 ) {
            hud_temperature_time = now;
            hud_temperature = null;
            try {
                android.content.Intent battery = main_activity.registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
                int t = battery == null ? -1 : battery.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, -1);
                if( t > 0 )
                    hud_temperature = String.format(Locale.US, "%.0f\u00B0C", t / 10.0f);
            }
            catch(RuntimeException e) {
                // no temperature
            }
        }
        StringBuilder sb = new StringBuilder();
        if( status != null && status.fps > 0.0f )
            sb.append(String.format(Locale.US, "%.0f fps", status.fps));
        if( hud_temperature != null ) {
            if( sb.length() > 0 )
                sb.append(" \u00B7 ");
            sb.append(hud_temperature);
        }
        if( sb.length() == 0 )
            return false;
        setText(hud_text, sb.toString());
        return true;
    }

    private void refreshZoom(Preview preview) {
        if( !preview.supportsZoom() || more_open ) {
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
            TextView t = label(text, 11, true, on ? GOLD : Color.WHITE);
            t.setGravity(Gravity.CENTER);
            t.setBackground(round(on ? 0x99000000 : 0x00000000, dp(18)));
            t.setClickable(true);
            t.setContentDescription(str(R.string.els_ui_zoom) + " " + formatZoom(stop));
            t.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    zoomToRatio(stop);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(36), dp(36));
            lp.gravity = Gravity.CENTER_VERTICAL;
            if( i > 0 )
                lp.leftMargin = dp(4);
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

    private void refreshModes(final boolean video, boolean recording) {
        show(mode_scroll, !recording);
        if( recording )
            return;
        final boolean pro_available = main_activity.supportsExposureButton();
        boolean pro_open = main_activity.getMainUI().isExposureUIOpen();
        String key = video + ":" + pro_available + ":" + pro_open + ":" + more_open;
        if( key.equals(modes_key) )
            return;
        modes_key = key;
        mode_strip.removeAllViews();
        addMode(str(R.string.els_ui_video), video && !pro_open && !more_open, new Runnable() {
            @Override
            public void run() {
                closeMore();
                closePro();
                if( !main_activity.getPreview().isVideo() )
                    switchPhotoVideo();
            }
        });
        addMode(str(R.string.els_ui_photo), !video && !pro_open && !more_open, new Runnable() {
            @Override
            public void run() {
                closeMore();
                closePro();
                if( main_activity.getPreview().isVideo() )
                    switchPhotoVideo();
            }
        });
        if( pro_available ) {
            addMode(str(R.string.els_ui_pro), pro_open && !more_open, new Runnable() {
                @Override
                public void run() {
                    closeMore();
                    // manual exposure (ISO, shutter speed, exposure) over the current mode
                    main_activity.clickedExposure(null);
                    modes_key = null;
                    refresh();
                }
            });
        }
        addMode(str(R.string.els_ui_more), more_open, new Runnable() {
            @Override
            public void run() {
                if( more_open )
                    closeMore();
                else {
                    closePro();
                    openMore();
                }
            }
        });
    }

    private void closePro() {
        if( main_activity.getMainUI().isExposureUIOpen() )
            main_activity.clickedExposure(null);
    }

    private void switchPhotoVideo() {
        try {
            main_activity.clickedSwitchVideo(null);
        }
        catch(RuntimeException e) {
            Log.e(TAG, "switching photo/video failed: " + e);
            net.sourceforge.opencamera.ElsDiagnostics.error("switching photo/video failed", e);
            main_activity.getPreview().showToast(null, str(R.string.els_ui_switch_failed));
        }
        modes_key = pill_key = null;
        try {
            refresh();
        }
        catch(RuntimeException e) {
            net.sourceforge.opencamera.ElsDiagnostics.error("camera screen refresh after switching failed", e);
        }
    }

    private void addMode(String text, boolean selected, final Runnable action) {
        TextView t = label(text, 14, selected, selected ? GOLD : Color.WHITE);
        t.setPadding(dp(12), dp(8), dp(12), dp(8));
        t.setShadowLayer(dp(3), 0, 0, 0x99000000);
        t.setClickable(true);
        t.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if( mode_strip.getChildCount() > 0 )
            lp.leftMargin = dp(6);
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
            if( bitmap != last_thumb && bitmap != null && save_ring.isRunning() )
                save_ring.finish(); // the saved video's thumbnail is here
            last_thumb = bitmap;
            if( bitmap != null ) {
                thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                thumb.setPadding(0, 0, 0, 0);
                thumb.setImageBitmap(bitmap);
            }
            else {
                thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
                thumb.setPadding(dp(10), dp(10), dp(10), dp(10));
                thumb.setImageResource(R.drawable.baseline_photo_library_white_48);
            }
        }
    }

    // ---------------------------------------------------------------- the More panel

    private void buildMore() {
        // a dimmed layer under the bars: tapping the camera closes the panel
        more = new FrameLayout(main_activity);
        more.setBackgroundColor(0x99000000);
        more.setClickable(true);
        more.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeMore();
            }
        });
        more.setVisibility(View.GONE);
        overlay.addView(more, 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // the panel itself sits in the bottom bar, just above the mode strip
        BoundedLinearLayout bounded_more = new BoundedLinearLayout(main_activity);
        bounded_more.max_width = dp(560);
        more_panel = bounded_more;
        more_panel.setOrientation(LinearLayout.VERTICAL);
        more_panel.setClickable(true);
        more_panel.setPadding(dp(16), dp(18), dp(16), dp(6));
        more_panel.setBackground(round(0xE6161618, dp(24)));
        more_panel.setVisibility(View.GONE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(12);
        lp.rightMargin = dp(12);
        lp.bottomMargin = dp(6);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        bottom.addView(more_panel, 0, lp);
    }

    private void openMore() {
        if( more_open )
            return;
        if( menu_open )
            closeMenu();
        more_open = true;
        buildMoreContent();
        more.setVisibility(View.VISIBLE);
        more.setAlpha(0.0f);
        more.animate().alpha(1.0f).setDuration(160).setListener(null);
        more_panel.setVisibility(View.VISIBLE);
        more_panel.setAlpha(0.0f);
        more_panel.setTranslationY(dp(24));
        more_panel.animate().alpha(1.0f).translationY(0.0f).setDuration(180);
        modes_key = zoom_key = null;
        updateBackCallback();
        refresh();
    }

    private void closeMore() {
        if( !more_open )
            return;
        more_open = false;
        more_panel.setVisibility(View.GONE);
        more.animate().alpha(0.0f).setDuration(160).setListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if( !more_open )
                    more.setVisibility(View.GONE);
            }
        });
        modes_key = zoom_key = null;
        updateBackCallback();
        refresh();
    }

    private void buildMoreContent() {
        more_panel.removeAllViews();
        addFeatureSection(str(R.string.els_ui_photo_features), photoFeatures());
        addFeatureSection(str(R.string.els_ui_video_features), videoFeatures());

        // the full set of camera controls (white balance, scene, ISO, focus...)
        List<View> extra = new ArrayList<>();
        extra.add(roundButton(R.drawable.els_ic_apps, str(R.string.els_ui_all_controls), false, new Runnable() {
            @Override
            public void run() {
                closeMore();
                main_activity.clickedPopupSettings(null);
            }
        }));
        extra.add(roundButton(R.drawable.els_ic_tune, str(R.string.els_ui_controls), false, new Runnable() {
            @Override
            public void run() {
                closeMore();
                openSheet();
            }
        }));
        addButtonRows(more_panel, extra);
    }

    private void addFeatureSection(String title, List<Feature> features) {
        if( features.isEmpty() )
            return;
        TextView t = label(title, 12, false, 0xFF8E8E93);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = dp(10);
        tlp.topMargin = more_panel.getChildCount() > 0 ? dp(14) : 0;
        more_panel.addView(t, tlp);
        List<View> buttons = new ArrayList<>();
        for(final Feature f : features) {
            buttons.add(roundButton(f.icon, str(f.name), isActive(f), new Runnable() {
                @Override
                public void run() {
                    chooseFeature(f);
                }
            }));
        }
        addButtonRows(more_panel, buttons);
    }

    /** A round icon button with a label under it, as in the menu and the More panel. */
    private View roundButton(int icon, String text, boolean on, final Runnable action) {
        LinearLayout box = new LinearLayout(main_activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setClickable(true);
        box.setContentDescription(text);
        box.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
        ImageView i = new ImageView(main_activity);
        i.setImageResource(icon);
        i.setScaleType(ImageView.ScaleType.FIT_CENTER);
        i.setPadding(dp(13), dp(13), dp(13), dp(13));
        i.setBackground(on ? round(GOLD, dp(26)) : roundStroke(ROUND_BTN, 26, 0x33FFFFFF, 1));
        i.setColorFilter(on ? Color.BLACK : Color.WHITE, PorterDuff.Mode.SRC_IN);
        i.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        box.addView(i, new LinearLayout.LayoutParams(dp(52), dp(52)));
        TextView t = label(text, 12, false, on ? GOLD : 0xFFE5E5EA);
        t.setGravity(Gravity.CENTER);
        t.setMaxLines(2);
        t.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        box.addView(t, lp);
        return box;
    }

    /** Lays buttons out four to a row. */
    private void addButtonRows(LinearLayout parent, List<View> buttons) {
        final int per_row = 4;
        for(int start = 0; start < buttons.size(); start += per_row) {
            LinearLayout row = new LinearLayout(main_activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for(int i = 0; i < per_row; i++) {
                View b = start + i < buttons.size() ? buttons.get(start + i) : new View(main_activity);
                row.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(14);
            parent.addView(row, lp);
        }
    }

    // ---------------------------------------------------------------- the menu

    private void buildMenu() {
        menu = new FrameLayout(main_activity);
        menu.setClickable(true); // tapping the camera below the menu closes it
        menu.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeMenu();
            }
        });
        menu.setVisibility(View.GONE);
        overlay.addView(menu, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        BoundedLinearLayout bounded_menu = new BoundedLinearLayout(main_activity);
        bounded_menu.max_width = dp(560);
        menu_panel = bounded_menu;
        menu_panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.BLACK);
        float r = dp(28);
        bg.setCornerRadii(new float[]{0, 0, 0, 0, r, r, r, r});
        menu_panel.setBackground(bg);
        menu_panel.setElevation(dp(8));
        menu_panel.setClickable(true);
        menu_panel.setPadding(dp(20), dp(14), dp(20), dp(22));
        menu.addView(menu_panel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
    }

    private void openMenu() {
        if( main_activity.getPreview().isVideoRecording() )
            return;
        if( more_open )
            closeMore();
        main_activity.closePopup();
        menu_open = true;
        buildMenuContent();
        menu.setVisibility(View.VISIBLE);
        menu.setAlpha(0.0f);
        menu.animate().alpha(1.0f).setDuration(150).setListener(null);
        menu_panel.setTranslationY(-dp(60));
        menu_panel.animate().translationY(0.0f).setDuration(200);
        updateBackCallback();
    }

    private void closeMenu() {
        if( !menu_open )
            return;
        menu_open = false;
        menu.animate().alpha(0.0f).setDuration(150).setListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if( !menu_open )
                    menu.setVisibility(View.GONE);
            }
        });
        updateBackCallback();
        pill_key = null;
        refresh();
    }

    private void buildMenuContent() {
        menu_panel.removeAllViews();
        final Preview preview = main_activity.getPreview();
        final boolean video = preview.isVideo();
        final SharedPreferences sp = prefs();

        // first row: video resolution, or the photo timer
        if( video ) {
            addVideoResolutions(preview);
            addFrameRates(preview);
        }
        else
            addTimerChoice(sp);

        List<View> buttons = new ArrayList<>();
        buttons.add(roundButton(R.drawable.settings, str(R.string.els_ui_settings), false, new Runnable() {
            @Override
            public void run() {
                closeMenu();
                main_activity.clickedSettings(null);
            }
        }));
        if( video ) {
            final boolean on = stabilizeOn();
            buttons.add(roundButton(on ? R.drawable.els_stabilize_on : R.drawable.els_stabilize_off,
                    str(R.string.els_ui_stabilise) + "\n" + shortModeName(on ? stabilizeMode() : -1), on, new Runnable() {
                @Override
                public void run() {
                    cycleElsMode();
                    buildMenuContent();
                }
            }));
        }
        String grid = sp.getString(PreferenceKeys.ShowGridPreferenceKey, "preference_grid_none");
        final boolean grid_on = !"preference_grid_none".equals(grid);
        buttons.add(roundButton(R.drawable.els_ic_grid, str(R.string.els_ui_gridlines), grid_on, new Runnable() {
            @Override
            public void run() {
                sp.edit().putString(PreferenceKeys.ShowGridPreferenceKey, grid_on ? "preference_grid_none" : "preference_grid_3x3").apply();
                main_activity.getApplicationInterface().getDrawPreview().updateSettings();
                buildMenuContent();
            }
        }));
        if( video ) {
            final String timer = sp.getString(PreferenceKeys.TimerPreferenceKey, "0");
            buttons.add(roundButton(R.drawable.ic_timer_white_48dp, timerLabel(timer), !"0".equals(timer), new Runnable() {
                @Override
                public void run() {
                    int i = indexOf(TIMER_VALUES, timer);
                    String next = TIMER_VALUES[(i + 1) % TIMER_VALUES.length];
                    sp.edit().putString(PreferenceKeys.TimerPreferenceKey, next).apply();
                    buildMenuContent();
                }
            }));
        }
        buttons.add(roundButton(R.drawable.els_ic_tune, str(R.string.els_ui_controls), false, new Runnable() {
            @Override
            public void run() {
                closeMenu();
                openSheet();
            }
        }));
        View spacer = new View(main_activity);
        menu_panel.addView(spacer, new LinearLayout.LayoutParams(1, dp(18)));
        addButtonRows(menu_panel, buttons);
    }

    private String timerLabel(String value) {
        if( "0".equals(value) )
            return str(R.string.els_ui_timer);
        return str(R.string.els_ui_timer) + " " + value + "s";
    }

    /** A segmented pill: the chosen option is gold. Labels may have two lines. */
    private LinearLayout pillChooser(String [] labels, int selected, final Pick pick) {
        LinearLayout seg = new LinearLayout(main_activity);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(dp(4), dp(4), dp(4), dp(4));
        seg.setBackground(round(0xFF1C1C1E, dp(26)));
        for(int i = 0; i < labels.length; i++) {
            final int index = i;
            boolean on = i == selected;
            TextView t = label(labels[i], labels.length > 4 ? 11 : 12, true, on ? Color.BLACK : Color.WHITE);
            t.setGravity(Gravity.CENTER);
            t.setLineSpacing(dp(1), 1.0f);
            t.setBackground(on ? round(GOLD, dp(22)) : null);
            t.setClickable(true);
            t.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    pick.pick(index);
                }
            });
            seg.addView(t, new LinearLayout.LayoutParams(0, dp(44), 1.0f));
        }
        return seg;
    }

    private void addTimerChoice(final SharedPreferences sp) {
        String timer = sp.getString(PreferenceKeys.TimerPreferenceKey, "0");
        String [] labels = {str(R.string.els_ui_off), "3s", "10s"};
        int selected = Math.max(0, indexOf(TIMER_VALUES, timer));
        TextView title = label(str(R.string.els_ui_timer), 12, false, 0xFF8E8E93);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = dp(8);
        tlp.leftMargin = dp(4);
        menu_panel.addView(title, tlp);
        menu_panel.addView(pillChooser(labels, selected, new Pick() {
            @Override
            public void pick(int index) {
                sp.edit().putString(PreferenceKeys.TimerPreferenceKey, TIMER_VALUES[index]).apply();
                buildMenuContent();
            }
        }), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /** "1920x1080 HD" -> "1080P". */
    private static String resolutionLabel(String description) {
        try {
            String size = description.split(" ")[0];
            int x = size.indexOf('x');
            int w = Integer.parseInt(size.substring(0, x));
            int h = Integer.parseInt(size.substring(x + 1));
            int s = Math.min(w, h);
            if( s >= 2160 )
                return "4K";
            return s + "P";
        }
        catch(RuntimeException e) {
            return description;
        }
    }

    /** The width and height in a size description ("1920x1440 ..."), or null. */
    private static int [] sizeOf(String description) {
        try {
            String size = description.split(" ")[0];
            int x = size.indexOf('x');
            return new int[]{Integer.parseInt(size.substring(0, x)), Integer.parseInt(size.substring(x + 1))};
        }
        catch(RuntimeException e) {
            return null;
        }
    }

    /** A short name for a size's shape: "4:3", "1:1", "WIDE" (wider than 16:9) or "TALL". */
    private static String shapeName(int w, int h) {
        double r = Math.max(w, h) / (double)Math.min(w, h);
        if( Math.abs(r - 4.0 / 3.0) < 0.02 )
            return "4:3";
        if( Math.abs(r - 1.0) < 0.02 )
            return "1:1";
        if( Math.abs(r - 3.0 / 2.0) < 0.02 )
            return "3:2";
        return r > 16.0 / 9.0 ? "WIDE" : "";
    }

    /** Whether a size description ("1920x1080 ...") is 16:9. */
    private static boolean isWide(String description) {
        try {
            String size = description.split(" ")[0];
            int x = size.indexOf('x');
            int w = Integer.parseInt(size.substring(0, x));
            int h = Integer.parseInt(size.substring(x + 1));
            return Math.abs(Math.max(w, h) / (double)Math.min(w, h) - 16.0 / 9.0) < 0.02;
        }
        catch(RuntimeException e) {
            return false;
        }
    }

    /** A 30 / 60 FPS choice, when the current video size can record at 60 fps. */
    private void addFrameRates(final Preview preview) {
        String fps_pref = main_activity.getApplicationInterface().getVideoFPSPref();
        if( !"default".equals(fps_pref) && !"30".equals(fps_pref) && !"60".equals(fps_pref) )
            return; // another rate chosen in Settings (or slow motion): leave it there
        if( preview.fpsIsHighSpeed("60") )
            return; // 60 fps only as high speed video: not for normal recording
        String current = preview.getVideoQualityHander().getCurrentVideoQuality();
        if( current == null || !preview.getSupportedVideoQuality("60").contains(current) || !cameraRuns60(preview) ) {
            if( "60".equals(fps_pref) && current != null && preview.getCameraController() != null && !cameraRuns60(preview) ) {
                // set here before, but the camera can't actually run at 60 (e.g. the Redmi 12C lists
                // 1440p at 60 fps but its exposure never goes past 30): back to the normal rate
                net.sourceforge.opencamera.ElsDiagnostics.event("60 fps isn't possible on this camera, back to the normal frame rate");
                prefs().edit().putString(PreferenceKeys.getVideoFPSPreferenceKey(preview.getCameraId(),
                        main_activity.getApplicationInterface().getCameraIdSPhysicalPref()), "default").apply();
                main_activity.updateForSettings(true, "", false, false);
            }
            return;
        }
        final boolean sixty = "60".equals(fps_pref);
        menu_panel.addView(pillChooser(new String[]{"30 FPS", "60 FPS"}, sixty ? 1 : 0, new Pick() {
            @Override
            public void pick(int index) {
                if( (index == 1) == sixty )
                    return;
                prefs().edit().putString(PreferenceKeys.getVideoFPSPreferenceKey(preview.getCameraId(),
                        main_activity.getApplicationInterface().getCameraIdSPhysicalPref()), index == 1 ? "60" : "default").apply();
                main_activity.updateForSettings(true, "", false, false);
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if( menu_open )
                            buildMenuContent();
                    }
                }, 600);
            }
        }), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /** Whether the camera's exposure can run at 60 fps (a normal, not high speed, frame rate
     *  range reaching 60). Some phones list sizes as 60 fps capable without one. */
    private static boolean cameraRuns60(Preview preview) {
        net.sourceforge.opencamera.cameracontroller.CameraController controller = preview.getCameraController();
        if( controller == null )
            return false;
        List<int []> ranges = controller.getSupportedPreviewFpsRange();
        if( ranges == null )
            return false;
        for(int [] r : ranges) {
            if( r != null && r.length >= 2 && r[1] >= 59000 )
                return true;
        }
        return false;
    }

    private void addVideoResolutions(final Preview preview) {
        String fps_pref = main_activity.getApplicationInterface().getVideoFPSPref();
        List<String> qualities = preview.getSupportedVideoQuality(fps_pref);
        if( qualities.isEmpty() )
            qualities = preview.getVideoQualityHander().getSupportedVideoQuality();
        if( qualities.isEmpty() )
            return;
        // sorted high to low: show up to four distinct 16:9 sizes (720P, 1080P, 1440P, 4K),
        // smallest first. Other shapes stay in Settings. If there are no 16:9 sizes, the largest
        // three of any shape
        final List<String> shown = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for(int pass = 0; pass < 2 && shown.isEmpty(); pass++) {
            for(String q : qualities) {
                String description = preview.getCamcorderProfileDescriptionShort(q);
                if( pass == 0 && !isWide(description) )
                    continue;
                String l = resolutionLabel(description);
                if( !labels.contains(l) ) {
                    labels.add(l);
                    shown.add(q);
                }
                if( shown.size() == (pass == 0 ? 4 : 3) )
                    break;
            }
        }
        Collections.reverse(shown);
        Collections.reverse(labels);
        // ELS: the sizes between 1080p and 1440p of other shapes (e.g. 1920x1440 4:3 and
        // 2480x1080 on the Redmi 12C): more detail than 1080p for less work than 1440p
        for(String q : qualities) {
            String description = preview.getCamcorderProfileDescriptionShort(q);
            int [] size = sizeOf(description);
            if( size == null || isWide(description) )
                continue;
            long pixels = size[0] * (long)size[1];
            if( pixels <= 1920L * 1088L || pixels >= 2560L * 1440L )
                continue;
            String l = resolutionLabel(description) + " " + shapeName(size[0], size[1]);
            if( labels.contains(l) )
                continue;
            // in order of size among the others
            int at = 0;
            while( at < shown.size() ) {
                int [] other = sizeOf(preview.getCamcorderProfileDescriptionShort(shown.get(at)));
                if( other != null && other[0] * (long)other[1] > pixels )
                    break;
                at++;
            }
            shown.add(at, q);
            labels.add(at, l);
        }
        String fps = "default".equals(fps_pref) ? "30" : fps_pref;
        String current = preview.getVideoQualityHander().getCurrentVideoQuality();
        int selected = shown.indexOf(current);
        String [] arr = new String[labels.size()];
        for(int i = 0; i < arr.length; i++) {
            String shown_fps = fps + "FPS";
            if( "default".equals(fps_pref) ) {
                // sizes this phone records at 24 fps with ELS (see Preview.elsRecordsAt24()), or
                // that proved too slow for it with ELS
                try {
                    android.media.CamcorderProfile profile = preview.getCamcorderProfile(shown.get(i));
                    if( preview.elsRecordsAt24(profile.videoFrameWidth, profile.videoFrameHeight) )
                        shown_fps = "24FPS";
                    else if( preview.elsTooSlowAt(profile.videoFrameWidth, profile.videoFrameHeight) )
                        shown_fps = "SLOW";
                }
                catch(RuntimeException e) {
                    // keep the normal rate
                }
            }
            String l = labels.get(i);
            int space = l.indexOf(' ');
            if( space > 0 ) // another shape: "1440P" over "4:3 30" (the pills are narrow)
                arr[i] = l.substring(0, space) + "\n" + l.substring(space + 1) + " " + shown_fps.replace("FPS", "");
            else
                arr[i] = l + "\n" + shown_fps;
        }
        menu_panel.addView(pillChooser(arr, selected, new Pick() {
            @Override
            public void pick(int index) {
                String quality = shown.get(index);
                prefs().edit().putString(PreferenceKeys.getVideoQualityPreferenceKey(preview.getCameraId(),
                        main_activity.getApplicationInterface().getCameraIdSPhysicalPref(),
                        main_activity.getApplicationInterface().fpsIsHighSpeed()), quality).apply();
                main_activity.updateForSettings(true, "", false, false);
                // the camera reopens: rebuild once the new size is in use
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if( menu_open )
                            buildMenuContent();
                    }
                }, 600);
            }
        }), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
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
        pill_key = null;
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

        BoundedLinearLayout bounded_sheet = new BoundedLinearLayout(main_activity);
        bounded_sheet.max_width = dp(600);
        bounded_sheet.height_fraction = 0.86f; // of the screen, whichever way up it is
        sheet_panel = bounded_sheet;
        sheet_panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SHEET_BG);
        float r = dp(22);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        sheet_panel.setBackground(bg);
        sheet_panel.setClickable(true); // don't let taps fall through to close
        sheet_panel.setPadding(dp(18), dp(10), dp(18), dp(24));
        sheet.addView(sheet_panel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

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
        if( menu_open )
            closeMenu();
        if( more_open )
            closeMore();
        sheet_open = true;
        sheet_needs_reopen = false;
        updateBackCallback();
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
        updateBackCallback();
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
        pill_key = modes_key = null;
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
        // look and sharpening: the sharpness slider on the camera screen (the button at the top)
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
