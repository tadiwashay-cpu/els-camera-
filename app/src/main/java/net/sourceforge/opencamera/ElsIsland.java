package net.sourceforge.opencamera;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

/** ELS: short notices in a black pill at the top of the camera screen (instead of toasts), for
 *  what ELS changes: the picture profile it picked, exposure leaned for the sky or the night,
 *  ELS turning on or off. One view, shown and faded with a view animation: no cost while hidden.
 *  How a recording performed is not shown here: that stays in the diagnostics log.
 */
public class ElsIsland {
    private static final String TAG_VIEW = "els_island";
    private static final long FADE_MS = 180;
    /** The pending hide of the pill; only used on the UI thread. */
    private static Runnable pendingHide;

    /** Shows message (one or two short lines). Any thread. */
    public static void show(final Activity activity, final String message) {
        if( activity == null || message == null || message.isEmpty() )
            return;
        Runnable r = new Runnable() {
            @Override
            public void run() {
                try {
                    showNow(activity, message);
                }
                catch(RuntimeException e) {
                    android.util.Log.e("ElsIsland", "failed to show: " + e);
                }
            }
        };
        if( Looper.myLooper() == Looper.getMainLooper() )
            r.run();
        else
            activity.runOnUiThread(r);
    }

    private static int dp(Activity activity, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, activity.getResources().getDisplayMetrics()));
    }

    private static void showNow(Activity activity, String message) {
        if( activity.isFinishing() )
            return;
        ViewGroup content = activity.findViewById(android.R.id.content);
        if( content == null )
            return;
        TextView pill = content.findViewWithTag(TAG_VIEW);
        if( pill == null ) {
            pill = new TextView(activity);
            pill.setTag(TAG_VIEW);
            pill.setTextColor(Color.WHITE);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            pill.setGravity(Gravity.CENTER);
            pill.setMaxLines(3);
            pill.setMaxWidth(dp(activity, 340));
            pill.setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.BLACK);
            bg.setCornerRadius(dp(activity, 22));
            pill.setBackground(bg);
            pill.setElevation(dp(activity, 6));
            pill.setAlpha(0.0f);
            pill.setVisibility(View.GONE);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            // below the status bar / cutout
            int top = dp(activity, 10);
            if( android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && content.getRootWindowInsets() != null )
                top += content.getRootWindowInsets().getSystemWindowInsetTop();
            lp.topMargin = top;
            content.addView(pill, lp);
        }
        final TextView view = pill;
        view.setText(message);
        view.bringToFront();
        view.animate().cancel();
        if( pendingHide != null )
            view.removeCallbacks(pendingHide);
        view.setVisibility(View.VISIBLE);
        view.setScaleX(0.92f);
        view.setScaleY(0.92f);
        view.animate().alpha(1.0f).scaleX(1.0f).scaleY(1.0f).setDuration(FADE_MS).start();
        Runnable hide = new Runnable() {
            @Override
            public void run() {
                view.animate().alpha(0.0f).scaleX(0.92f).scaleY(0.92f).setDuration(FADE_MS).withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        view.setVisibility(View.GONE);
                    }
                }).start();
            }
        };
        pendingHide = hide;
        // long enough to read: about 2.2 s plus a little per character
        view.postDelayed(hide, Math.min(6000, 2200 + 35L * message.length()));
    }

    /** For code with only a Context (the camera controller): shows it if that is an Activity. */
    public static void show(android.content.Context context, String message) {
        if( context instanceof Activity )
            show((Activity)context, message);
    }

    private ElsIsland() {
    }
}
