package io.github.abxian.clipboardvault;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.PersistableBundle;

/** Debug-only test fixture that simulates copying in a different foreground activity. */
public final class ClipboardFixtureActivity extends Activity {
    private boolean written;

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (!focus || written) return;
        written = true;
        ClipData clip = ClipData.newPlainText("fixture", getIntent().getStringExtra("text"));
        if (getIntent().getBooleanExtra("sensitive", false)) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
        }
        getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        finish();
    }
}
