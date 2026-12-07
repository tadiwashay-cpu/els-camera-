package net.sourceforge.opencamera;

import android.preference.CheckBoxPreference;
import android.preference.DialogPreference;
import android.preference.ListPreference;
import android.preference.Preference;
import android.preference.PreferenceCategory;
import android.preference.PreferenceFragment;
import android.preference.PreferenceGroup;
import android.preference.PreferenceScreen;
import android.preference.TwoStatePreference;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ListView;
import android.widget.TextView;

/** Gives every settings page the ELS look: a back arrow with a large title on top, plain rows
 *  (no icons, no dividers), section labels, pill switches instead of tick boxes and a chevron on
 *  rows that open something.
 *  Call apply() from onViewCreated(), before the list is bound.
 */
public class ElsPreferenceStyle {
    public static final String ARG_TITLE = "els_settings_title";

    private ElsPreferenceStyle() {
    }

    public static void apply(final PreferenceFragment fragment, View view) {
        PreferenceScreen screen = fragment.getPreferenceScreen();
        if( screen != null ) {
            ElsSettingsTrim.hide(screen); // settings ELS doesn't need
            styleGroup(screen);
        }

        View list_view = view.findViewById(android.R.id.list);
        if( list_view instanceof ListView ) {
            ListView list = (ListView)list_view;
            list.setDivider(null);
            list.setDividerHeight(0);
            list.setSelector(android.R.color.transparent);
            list.setPadding(0, 0, 0, 0);
            list.setClipToPadding(false);
            list.setBackgroundColor(fragment.getResources().getColor(R.color.els_settings_bg));

            View header = LayoutInflater.from(fragment.getActivity()).inflate(R.layout.els_settings_header, list, false);
            TextView title = header.findViewById(R.id.els_settings_title);
            CharSequence text = null;
            if( fragment.getArguments() != null )
                text = fragment.getArguments().getCharSequence(ARG_TITLE);
            if( text == null || text.length() == 0 )
                text = fragment.getString(R.string.els_settings_title);
            title.setText(text);
            header.findViewById(R.id.els_settings_back).setOnClickListener(v -> {
                if( fragment.getActivity() != null )
                    fragment.getActivity().onBackPressed();
            });
            list.addHeaderView(header, null, false);
        }
        view.setBackgroundColor(fragment.getResources().getColor(R.color.els_settings_bg));
    }

    /** Restyles a group and everything in it, including nested screens that open as dialogs. */
    public static void styleGroup(PreferenceGroup group) {
        for(int i=0;i<group.getPreferenceCount();i++) {
            Preference pref = group.getPreference(i);
            stylePreference(pref);
            if( pref instanceof PreferenceGroup ) {
                styleGroup((PreferenceGroup)pref);
            }
        }
    }

    private static void stylePreference(Preference pref) {
        pref.setIcon(null);
        if( pref instanceof PreferenceCategory ) {
            pref.setLayoutResource(R.layout.els_pref_category);
            return;
        }
        pref.setLayoutResource(R.layout.els_pref_item);
        if( pref instanceof CheckBoxPreference ) {
            pref.setWidgetLayoutResource(R.layout.els_pref_switch);
        }
        else if( pref instanceof TwoStatePreference ) {
            // SwitchPreference keeps its own switch, which picks up the ELS switch style from the theme
        }
        else if( pref instanceof ListPreference ) {
            pref.setWidgetLayoutResource(R.layout.els_pref_updown);
        }
        else if( pref instanceof DialogPreference ) {
            pref.setWidgetLayoutResource(R.layout.els_pref_updown);
        }
        else if( pref instanceof PreferenceScreen || pref.getFragment() != null || pref.getIntent() != null ) {
            pref.setWidgetLayoutResource(R.layout.els_pref_chevron);
        }
        else {
            pref.setWidgetLayoutResource(R.layout.els_pref_chevron);
        }
    }
}
