package net.sourceforge.opencamera;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** ELS diagnostics: shows the log of recent app runs (see ElsDiagnostics), and copies, shares
 *  or saves it to Downloads, so what happened under the hood can be looked at elsewhere.
 */
public class ElsDiagnosticsActivity extends Activity {
    private static final String TAG = "ElsDiagnosticsActivity";
    /** What is shown and exported: the newest runs, up to about this many characters. */
    private static final int MAX_CHARS = 1500000;
    /** Sharing as text (when it can't be shared as a file) is limited by Android. */
    private static final int MAX_SHARE_TEXT = 200000;

    private TextView text_view;
    private String log = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.els_diagnostics);
        int padding = (int)(12 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(padding, padding, padding, padding);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        addButton(buttons, R.string.els_capability_copy, new Runnable() {
            @Override
            public void run() {
                copyLog();
            }
        });
        addButton(buttons, R.string.els_capability_share, new Runnable() {
            @Override
            public void run() {
                shareLog();
            }
        });
        addButton(buttons, R.string.els_diagnostics_save, new Runnable() {
            @Override
            public void run() {
                Uri uri = saveToDownloads();
                if( uri != null )
                    Toast.makeText(ElsDiagnosticsActivity.this, R.string.els_diagnostics_saved, Toast.LENGTH_LONG).show();
            }
        });
        addButton(buttons, R.string.els_diagnostics_clear, new Runnable() {
            @Override
            public void run() {
                ElsDiagnostics.clear(ElsDiagnosticsActivity.this);
                load();
            }
        });
        root.addView(buttons);

        ScrollView scroll_view = new ScrollView(this);
        text_view = new TextView(this);
        text_view.setTypeface(android.graphics.Typeface.MONOSPACE);
        text_view.setTextSize(10);
        text_view.setTextIsSelectable(true);
        scroll_view.addView(text_view);
        root.addView(scroll_view, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        setContentView(root);
        load();
    }

    private void addButton(LinearLayout row, int text, final Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
        row.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
    }

    private void load() {
        text_view.setText(R.string.els_capability_collecting);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String result = ElsDiagnostics.readAll(ElsDiagnosticsActivity.this, MAX_CHARS);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        log = result;
                        text_view.setText(result.isEmpty() ? getString(R.string.els_diagnostics_empty) : result);
                    }
                });
            }
        }).start();
    }

    private void copyLog() {
        if( log.isEmpty() )
            return;
        ClipboardManager clipboard = (ClipboardManager)getSystemService(Context.CLIPBOARD_SERVICE);
        // the clipboard is also limited in size: the newest part
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.els_diagnostics), log.length() > MAX_SHARE_TEXT ? log.substring(0, MAX_SHARE_TEXT) : log));
        Toast.makeText(this, R.string.els_capability_copied, Toast.LENGTH_SHORT).show();
    }

    private void shareLog() {
        if( log.isEmpty() )
            return;
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, getString(R.string.els_diagnostics));
        Uri uri = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? saveToDownloads() : null;
        if( uri != null ) {
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        else {
            intent.putExtra(Intent.EXTRA_TEXT, log.length() > MAX_SHARE_TEXT ? log.substring(0, MAX_SHARE_TEXT) : log);
        }
        startActivity(Intent.createChooser(intent, getString(R.string.els_capability_share)));
    }

    /** Saves the log as a text file in Downloads (Android 10+). Returns its uri, or null. */
    private Uri saveToDownloads() {
        if( log.isEmpty() )
            return null;
        if( Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ) {
            Toast.makeText(this, R.string.els_diagnostics_save_old_android, Toast.LENGTH_LONG).show();
            return null;
        }
        String name = "els-diagnostics-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        ContentResolver resolver = getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ELS");
        Uri uri = null;
        try {
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if( uri == null )
                throw new RuntimeException("no uri");
            try( OutputStream out = resolver.openOutputStream(uri) ) {
                if( out == null )
                    throw new RuntimeException("no stream");
                out.write(log.getBytes(StandardCharsets.UTF_8));
            }
            return uri;
        }
        catch(Exception e) {
            Log.e(TAG, "failed to save diagnostics: " + e);
            if( uri != null ) {
                try {
                    resolver.delete(uri, null, null);
                }
                catch(RuntimeException ignored) {
                }
            }
            Toast.makeText(this, R.string.els_diagnostics_save_failed, Toast.LENGTH_LONG).show();
            return null;
        }
    }
}
