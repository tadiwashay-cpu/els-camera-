package net.sourceforge.opencamera;

import android.content.SharedPreferences;
import android.preference.Preference;
import android.preference.PreferenceCategory;
import android.preference.PreferenceGroup;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** ELS: hides the Open Camera settings that ELS doesn't need, so the settings are shorter.
 *  They are hidden, not removed from the code: once (resetOnce) they go back to their defaults,
 *  so a value changed before can't be left in force where it can no longer be seen.
 */
public class ElsSettingsTrim {
    private static final String DONE_PREF = "els_settings_trim_v1";

    /** The hidden settings, and why. */
    static final Set<String> HIDDEN = new HashSet<>(Arrays.asList(
            // online help: Open Camera's website (ELS stays offline)
            "preference_online_help",
            // colour effects (mono, sepia...): ELS's looks do colour
            "preference_color_effect",
            // the camera's own video stabilization: ELS stabilization replaces it (and is off
            // while it is on)
            "preference_video_stabilization",
            // automatic restarts, subtitles, forcing 4K, low power check, flash blinks while
            // recording: rarely wanted, or debugging
            "preference_video_restart",
            "preference_video_restart_max_filesize",
            "preference_video_subtitle",
            "preference_force_video_4k",
            "preference_video_low_power_check",
            "preference_video_flash",
            // the camera's sharpening and noise reduction: ELS sets these itself
            "preference_edge_mode",
            "preference_noise_reduction_mode",
            // camera screen extras the ELS screen doesn't need
            "preference_ghost_image",
            "ghost_image_alpha",
            "preference_show_angle_line",
            "preference_show_pitch_lines",
            "preference_angle_highlight_color",
            "preference_show_geo_direction",
            "preference_show_geo_direction_lines",
            "preference_show_camera_id",
            "preference_free_memory",
            "preference_crop_guide", // ELS has its own crop guide
            "preference_rotate_preview",
            "preference_take_photo_border",
            // Open Camera's "what's new" pop-up
            "preference_show_whats_new"
    ));

    /** While the colour looks and the light and colour engine are off
     *  (ElsRenderer.COLOUR_LOOKS), their settings and the video picture profiles (grading) are
     *  hidden too, and once go back to their defaults (picture profile Default). */
    static final Set<String> HIDDEN_WITHOUT_LOOKS = new HashSet<>(Arrays.asList(
            "preference_els_look_preview",
            "preference_els_mode", // the sharpness slider on the camera screen replaced it
            "preference_els_adaptive_light",
            "preference_els_highlights",
            "preference_els_highlight_exposure",
            "preference_els_night_lift",
            "preference_els_local_tone",
            "preference_els_noise_reduction",
            "preference_els_skin_sky",
            "preference_els_warmth",
            "preference_els_tint",
            "preference_els_saturation",
            "preference_els_tone",
            "preference_video_log",
            "preference_video_profile_gamma"
    ));
    private static final String LOOKS_DONE_PREF = "els_settings_trim_looks_v1";

    private static boolean hidden(String key) {
        return HIDDEN.contains(key) || (!net.sourceforge.opencamera.cameracontroller.ElsRenderer.COLOUR_LOOKS && HIDDEN_WITHOUT_LOOKS.contains(key));
    }

    private ElsSettingsTrim() {
    }

    /** Once: the hidden settings go back to their defaults. */
    public static void resetOnce(SharedPreferences prefs) {
        if( !net.sourceforge.opencamera.cameracontroller.ElsRenderer.COLOUR_LOOKS && !prefs.getBoolean(LOOKS_DONE_PREF, false) ) {
            SharedPreferences.Editor editor = prefs.edit();
            for(String key : HIDDEN_WITHOUT_LOOKS)
                editor.remove(key);
            // a colour look chosen before becomes the de-sharpen it included
            String mode = prefs.getString(net.sourceforge.opencamera.cameracontroller.ElsRenderer.PREF_MODE, "auto");
            if( !"auto".equals(mode) && !"off".equals(mode) && !"desharpen".equals(mode) )
                editor.putString(net.sourceforge.opencamera.cameracontroller.ElsRenderer.PREF_MODE, "desharpen");
            // what was learned about slow sizes was with the engine's work: learn again without it
            editor.remove(net.sourceforge.opencamera.cameracontroller.ElsRenderer.PREF_24FPS_PIXELS);
            editor.remove(net.sourceforge.opencamera.cameracontroller.ElsRenderer.PREF_SLOW_CAPTURE_PIXELS);
            editor.remove(net.sourceforge.opencamera.cameracontroller.ElsRenderer.PREF_SLOW_SIZE_FPS);
            editor.remove("els_lighter_capture_pixels_v3");
            editor.putBoolean(LOOKS_DONE_PREF, true);
            editor.apply();
        }
        if( prefs.getBoolean(DONE_PREF, false) )
            return;
        SharedPreferences.Editor editor = prefs.edit();
        for(String key : HIDDEN)
            editor.remove(key);
        editor.putBoolean(DONE_PREF, true);
        editor.apply();
    }

    /** Removes the hidden settings from a settings page (and sections left empty). */
    public static void hide(PreferenceGroup group) {
        if( group == null )
            return;
        for(int i = group.getPreferenceCount() - 1; i >= 0; i--) {
            Preference pref = group.getPreference(i);
            if( pref.getKey() != null && hidden(pref.getKey()) ) {
                group.removePreference(pref);
            }
            else if( pref instanceof PreferenceCategory ) {
                PreferenceCategory category = (PreferenceCategory)pref;
                int before = category.getPreferenceCount();
                hide(category);
                if( before > 0 && category.getPreferenceCount() == 0 )
                    group.removePreference(category);
            }
        }
    }
}
