package net.sourceforge.opencamera;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.preference.ListPreference;
import android.preference.Preference;
import android.preference.PreferenceGroup;
import android.preference.PreferenceManager;
import android.util.Log;

import net.sourceforge.opencamera.cameracontroller.ElsFrameMemory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PreferenceSubVideo extends PreferenceSubScreen {
    private static final String TAG = "PreferenceSubVideo";

    @Override
    public void onCreate(Bundle savedInstanceState) {
        if( MyDebug.LOG )
            Log.d(TAG, "onCreate");
        super.onCreate(savedInstanceState);
        addPreferencesFromResource(R.xml.preferences_sub_video);

        final Bundle bundle = getArguments();

        final SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this.getActivity());

        final int cameraId = bundle.getInt("cameraId");
        if( MyDebug.LOG )
            Log.d(TAG, "cameraId: " + cameraId);
        final String cameraIdSPhysical = bundle.getString("cameraIdSPhysical");
        if( MyDebug.LOG )
            Log.d(TAG, "cameraIdSPhysical: " + cameraIdSPhysical);

        final boolean camera_open = bundle.getBoolean("camera_open");
        if( MyDebug.LOG )
            Log.d(TAG, "camera_open: " + camera_open);

        final String [] video_quality = bundle.getStringArray("video_quality");
        final String [] video_quality_string = bundle.getStringArray("video_quality_string");

        final int [] video_fps = bundle.getIntArray("video_fps");
        final boolean [] video_fps_high_speed = bundle.getBooleanArray("video_fps_high_speed");

        String fps_preference_key = PreferenceKeys.getVideoFPSPreferenceKey(cameraId, cameraIdSPhysical);
        if( MyDebug.LOG )
            Log.d(TAG, "fps_preference_key: " + fps_preference_key);
        String fps_value = sharedPreferences.getString(fps_preference_key, "default");
        if( MyDebug.LOG )
            Log.d(TAG, "fps_value: " + fps_value);

        final boolean supports_tonemap_curve = bundle.getBoolean("supports_tonemap_curve");
        if( MyDebug.LOG )
            Log.d(TAG, "supports_tonemap_curve: " + supports_tonemap_curve);

        final boolean supports_video_stabilization = bundle.getBoolean("supports_video_stabilization");
        if( MyDebug.LOG )
            Log.d(TAG, "supports_video_stabilization: " + supports_video_stabilization);

        final boolean supports_force_video_4k = bundle.getBoolean("supports_force_video_4k");
        if( MyDebug.LOG )
            Log.d(TAG, "supports_force_video_4k: " + supports_force_video_4k);

		/* Set up video resolutions.
		   Note that this will be the resolutions for either standard or high speed frame rate (where
		   the latter may also include being in slow motion mode), depending on the current setting when
		   this settings fragment is launched. A limitation is that if the user changes the fps value
		   within the settings, this list won't update until the user exits and re-enters the settings.
		   This could be fixed by setting a setOnPreferenceChangeListener for the preference_video_fps
		   ListPreference and updating, but we must not assume that the preview will be non-null (since
		   if the application is being recreated, MyPreferenceFragment.onCreate() is called via
		   MainActivity.onCreate()->super.onCreate() before the preview is created! So we still need to
		   read the info via a bundle, and only update when fps changes if the preview is non-null.
		 */
        if( video_quality != null && video_quality_string != null ) {
            CharSequence [] entries = new CharSequence[video_quality.length];
            CharSequence [] values = new CharSequence[video_quality.length];
            for(int i=0;i<video_quality.length;i++) {
                entries[i] = video_quality_string[i];
                values[i] = video_quality[i];
            }
            ListPreference lp = (ListPreference)findPreference("preference_video_quality");
            lp.setEntries(entries);
            lp.setEntryValues(values);
            String video_quality_preference_key = bundle.getString("video_quality_preference_key");
            if( MyDebug.LOG )
                Log.d(TAG, "video_quality_preference_key: " + video_quality_preference_key);
            String video_quality_value = sharedPreferences.getString(video_quality_preference_key, "");
            if( MyDebug.LOG )
                Log.d(TAG, "video_quality_value: " + video_quality_value);
            // set the key, so we save for the correct cameraId and high-speed setting
            // this must be done before setting the value (otherwise the video resolutions preference won't be
            // updated correctly when this is called from the callback when the user switches between
            // normal and high speed frame rates
            lp.setKey(video_quality_preference_key);
            lp.setValue(video_quality_value);

            boolean is_high_speed = bundle.getBoolean("video_is_high_speed");
            String title = is_high_speed ? getResources().getString(R.string.video_quality) + " [" + getResources().getString(R.string.high_speed) + "]" : getResources().getString(R.string.video_quality);
            lp.setTitle(title);
            lp.setDialogTitle(title);
        }
        else {
            Preference pref = findPreference("preference_video_quality");
            //PreferenceGroup pg = (PreferenceGroup)this.findPreference("preference_screen_video_settings");
            PreferenceGroup pg = (PreferenceGroup)this.findPreference("preferences_root");
            pg.removePreference(pref);
        }

        if( video_fps != null ) {
            // build video fps settings
            CharSequence [] entries = new CharSequence[video_fps.length+1];
            CharSequence [] values = new CharSequence[video_fps.length+1];
            int i=0;
            // default:
            entries[i] = getResources().getString(R.string.preference_video_fps_default);
            values[i] = "default";
            i++;
            final String high_speed_append = " [" + getResources().getString(R.string.high_speed) + "]";
            for(int k=0;k<video_fps.length;k++) {
                int fps = video_fps[k];
                if( video_fps_high_speed != null && video_fps_high_speed[k] ) {
                    entries[i] = fps + high_speed_append;
                }
                else {
                    entries[i] = String.valueOf(fps);
                }
                values[i] = String.valueOf(fps);
                i++;
            }

            ListPreference lp = (ListPreference)findPreference("preference_video_fps");
            lp.setEntries(entries);
            lp.setEntryValues(values);
            lp.setValue(fps_value);
            // now set the key, so we save for the correct cameraId
            lp.setKey(fps_preference_key);
        }

        if( !supports_tonemap_curve && ( camera_open || sharedPreferences.getString(PreferenceKeys.VideoLogPreferenceKey, "off").equals("off") ) ) {
            // if camera not open, we'll think this setting isn't supported - but should only remove
            // this preference if it's set to the default (otherwise if user sets to a non-default
            // value that causes camera to not open, user won't be able to put it back to the
            // default!)
            // (needed for Pixel 6 Pro where setting to sRGB causes camera to fail to open when in video mode)
            Preference pref = findPreference(PreferenceKeys.VideoLogPreferenceKey);
            //PreferenceGroup pg = (PreferenceGroup)this.findPreference("preference_screen_video_settings");
            PreferenceGroup pg = (PreferenceGroup)this.findPreference("preferences_root");
            pg.removePreference(pref);

            pref = findPreference(PreferenceKeys.VideoProfileGammaPreferenceKey);
            //pg = (PreferenceGroup)this.findPreference("preference_screen_video_settings");
            pg = (PreferenceGroup)this.findPreference("preferences_root");
            pg.removePreference(pref);
        }

        if( !supports_video_stabilization ) {
            Preference pref = findPreference("preference_video_stabilization");
            //PreferenceGroup pg = (PreferenceGroup)this.findPreference("preference_screen_video_settings");
            PreferenceGroup pg = (PreferenceGroup)this.findPreference("preferences_root");
            pg.removePreference(pref);
        }

        if( !supports_force_video_4k || video_quality == null ) {
            Preference pref = findPreference("preference_force_video_4k");
            PreferenceGroup pg = (PreferenceGroup)this.findPreference("preference_category_video_debugging");
            pg.removePreference(pref);
        }

        if( Build.VERSION.SDK_INT < Build.VERSION_CODES.N ) {
            MyPreferenceFragment.filterArrayEntry((ListPreference)findPreference("preference_video_output_format"), "preference_video_output_format_mpeg4_hevc");
        }

        {
            ListPreference pref = (ListPreference)findPreference("preference_record_audio_src");

            if( Build.VERSION.SDK_INT < Build.VERSION_CODES.N ) {
                // some values require at least Android 7
                pref.setEntries(R.array.preference_record_audio_src_entries_preandroid7);
                pref.setEntryValues(R.array.preference_record_audio_src_values_preandroid7);
            }
        }

        setupDependencies();

        try {
            setupElsFrameMemory(video_quality_string, video_fps, video_fps_high_speed);
        }
        catch(RuntimeException e) {
            Log.e(TAG, "failed to set up ELS memory setting: " + e);
            Preference pref = findPreference(ElsFrameMemory.PREF);
            PreferenceGroup pg = (PreferenceGroup)this.findPreference("preferences_root");
            if( pref != null && pg != null )
                pg.removePreference(pref);
        }

        try {
            // ELS: what this phone's hardware can run (the camera's level is checked when recording)
            long ram = net.sourceforge.opencamera.cameracontroller.ElsDeviceCheck.ram(getActivity());
            int gles = net.sourceforge.opencamera.cameracontroller.ElsDeviceCheck.glEsVersion(getActivity());
            String reason = net.sourceforge.opencamera.cameracontroller.ElsDeviceCheck.reason(ram, gles, -1);
            if( reason != null ) {
                Preference pref = findPreference(net.sourceforge.opencamera.cameracontroller.ElsRenderer.PREF_STABILIZE);
                if( pref != null ) {
                    pref.setEnabled(false);
                    pref.setSummary("Not available: " + reason);
                }
            }
        }
        catch(RuntimeException e) {
            Log.e(TAG, "failed to check the phone for ELS: " + e);
        }

        if( MyDebug.LOG )
            Log.d(TAG, "onCreate done");
    }

    /** Programmatically set up dependencies for preference types (e.g., ListPreference) that don't
     *  support this in xml (such as SwitchPreference and CheckBoxPreference), or where this depends
     *  on the device (e.g., Android version).
     */
    private void setupDependencies() {
        // set up dependency for preference_video_profile_gamma on preference_video_log
        ListPreference pref = (ListPreference)findPreference("preference_video_log");
        if( pref != null ) { // may be null if preference not supported
            pref.setOnPreferenceChangeListener(new Preference.OnPreferenceChangeListener() {
                @Override
                public boolean onPreferenceChange(Preference arg0, Object newValue) {
                    String value = newValue.toString();
                    setVideoProfileGammaDependency(value);
                    return true;
                }
            });
            setVideoProfileGammaDependency(pref.getValue()); // ensure dependency is enabled/disabled as required for initial value
        }

        if( !MyApplicationInterface.mediastoreSupportsVideoSubtitles() ) {
            // video subtitles only supported with SAF on Android 11+
            // since these preferences are entirely in separate sub-screens (and one isn't the parent of the other), we don't need
            // a dependency (and indeed can't use one, as the preference_using_saf won't exist here as a Preference)
            pref = (ListPreference)findPreference("preference_video_subtitle");
            if( pref != null ) {
                boolean using_saf = false;
                // n.b., not safe to call main_activity.getApplicationInterface().getStorageUtils().isUsingSAF() if fragment
                // is being recreated
                {
                    SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this.getActivity());
                    if( sharedPreferences.getBoolean(PreferenceKeys.UsingSAFPreferenceKey, false) ) {
                        using_saf = true;
                    }
                }
                if( MyDebug.LOG )
                    Log.d(TAG, "using_saf: " + using_saf);

                //pref.setDependency("preference_using_saf");
                if( using_saf ) {
                    pref.setEnabled(true);
                }
                else {
                    pref.setEnabled(false);
                }
            }
        }
    }

    private void setVideoProfileGammaDependency(String newValue) {
        Preference dependent = findPreference("preference_video_profile_gamma");
        if( dependent != null ) { // just in case
            boolean enable_dependent = "gamma".equals(newValue);
            if( MyDebug.LOG )
                Log.d(TAG, "clicked video log: " + newValue + " enable_dependent: " + enable_dependent);
            dependent.setEnabled(enable_dependent);
        }
    }

    // ---------------------------------------------------------------- ELS memory

    /** Recordings to describe each memory choice by, smallest need first: {height, fps}. */
    private static final int [][] ELS_MEMORY_CASES = {{1440, 30}, {1440, 60}, {2160, 30}, {2160, 60}};

    private String elsCaseName(int [] c) {
        return (c[0] >= 2160 ? "4K" : c[0] + "p") + " " + c[1] + " fps";
    }

    /** What a memory budget is enough for. */
    private String elsCoverage(long bytes) {
        int covered = -1;
        for(int i = 0; i < ELS_MEMORY_CASES.length; i++) {
            if( ElsFrameMemory.bestNeed(ELS_MEMORY_CASES[i][0], ELS_MEMORY_CASES[i][1]) <= bytes )
                covered = i;
        }
        if( covered < 0 )
            return getString(R.string.preference_els_frame_memory_short);
        if( covered == ELS_MEMORY_CASES.length - 1 && bytes >= 2 * ElsFrameMemory.bestNeed(ELS_MEMORY_CASES[covered][0], ELS_MEMORY_CASES[covered][1]) )
            return getString(R.string.preference_els_frame_memory_all);
        return getString(R.string.preference_els_frame_memory_up_to, elsCaseName(ELS_MEMORY_CASES[covered]));
    }

    private static String elsSize(long bytes) {
        long mb = bytes / ElsFrameMemory.MB;
        if( mb >= 1024 )
            return mb % 1024 == 0 ? (mb / 1024) + " GB" : String.format(Locale.US, "%.1f GB", mb / 1024.0);
        return mb + " MB";
    }

    /** ELS memory (see ElsFrameMemory): the choices up to what this phone allows, each with what
     *  it is enough for, and the best one for the biggest recording this camera offers marked. */
    private void setupElsFrameMemory(String [] qualities, int [] fps, boolean [] fps_high_speed) {
        final ListPreference lp = (ListPreference)findPreference(ElsFrameMemory.PREF);
        if( lp == null )
            return;
        final long total = ElsFrameMemory.totalRam(getActivity());
        final long auto = ElsFrameMemory.autoBudget(total);
        long max = ElsFrameMemory.maxBudget(total);

        // the biggest recording on offer
        int max_height = 1080;
        if( qualities != null ) {
            Pattern pattern = Pattern.compile("(\\d{3,4})\\s*[x\u00d7]\\s*(\\d{3,4})");
            for(String q : qualities) {
                if( q == null )
                    continue;
                Matcher m = pattern.matcher(q);
                if( m.find() )
                    max_height = Math.max(max_height, Math.min(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))));
            }
        }
        boolean has_60 = false;
        if( fps != null ) {
            for(int k = 0; k < fps.length; k++) {
                if( fps[k] >= 60 && (fps_high_speed == null || k >= fps_high_speed.length || !fps_high_speed[k]) )
                    has_60 = true;
            }
        }
        final int [] best_case = {max_height >= 2160 ? 2160 : 1440, has_60 ? 60 : 30};
        long best_need = ElsFrameMemory.bestNeed(best_case[0], best_case[1]);

        final List<CharSequence> entries = new ArrayList<>();
        final List<CharSequence> values = new ArrayList<>();
        final List<String> short_names = new ArrayList<>();
        entries.add(getString(R.string.preference_els_frame_memory_auto, elsSize(auto), elsCoverage(auto)));
        values.add(ElsFrameMemory.PREF_AUTO);
        short_names.add(getString(R.string.preference_els_frame_memory_auto_short, elsSize(auto)));
        int best = auto >= best_need ? 0 : -1;
        for(int mb : ElsFrameMemory.OPTIONS_MB) {
            long bytes = mb * ElsFrameMemory.MB;
            if( bytes > max )
                break;
            entries.add(elsSize(bytes) + ": " + elsCoverage(bytes));
            values.add(String.valueOf(mb));
            short_names.add(elsSize(bytes));
            if( best < 0 && bytes >= best_need )
                best = values.size() - 1;
        }
        if( best < 0 )
            best = values.size() - 1; // as much as this phone allows
        if( ElsFrameMemory.isLowRam(total) )
            best = 0; // a 3 GB phone: more than Auto risks Android closing the app mid-recording
        entries.set(best, entries.get(best) + " " + getString(R.string.preference_els_frame_memory_best));
        final int best_index = best;

        lp.setEntries(entries.toArray(new CharSequence[0]));
        lp.setEntryValues(values.toArray(new CharSequence[0]));
        if( lp.getValue() == null || lp.findIndexOfValue(lp.getValue()) < 0 )
            lp.setValue(ElsFrameMemory.PREF_AUTO);
        final String best_case_name = elsCaseName(best_case);
        setElsFrameMemorySummary(lp, short_names, best_index, best_case_name, lp.getValue());
        lp.setOnPreferenceChangeListener(new Preference.OnPreferenceChangeListener() {
            @Override
            public boolean onPreferenceChange(Preference preference, Object newValue) {
                String value = newValue.toString();
                setElsFrameMemorySummary(lp, short_names, best_index, best_case_name, value);
                if( ElsFrameMemory.budget(value, total) > auto )
                    showCloseAppsDialog(total);
                return true;
            }
        });
    }

    private void setElsFrameMemorySummary(ListPreference lp, List<String> short_names, int best_index, String best_case_name, String value) {
        int index = lp.findIndexOfValue(value);
        String now = index >= 0 ? short_names.get(index) : value;
        android.app.ActivityManager.MemoryInfo info = ElsFrameMemory.memoryInfo(getActivity());
        long free_mb = info != null ? info.availMem / ElsFrameMemory.MB : 0;
        lp.setSummary(getString(R.string.preference_els_frame_memory_summary, now, short_names.get(best_index), best_case_name, free_mb));
    }

    /** More memory than Auto: ask the user to close the apps in the background (Android doesn't
     *  let one app close others). */
    private void showCloseAppsDialog(long total) {
        android.app.ActivityManager.MemoryInfo info = ElsFrameMemory.memoryInfo(getActivity());
        long free_mb = info != null ? info.availMem / ElsFrameMemory.MB : 0;
        new AlertDialog.Builder(getActivity())
                .setTitle(R.string.els_close_apps_title)
                .setMessage(getString(R.string.els_close_apps, free_mb, total / 1.0e9))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }
}
