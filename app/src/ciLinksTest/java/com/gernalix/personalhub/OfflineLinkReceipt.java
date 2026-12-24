package com.gernalix.personalhub;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.widget.TextView;

/** Independent Android receiver for exactly one inert test URI. No WebView or requests. */
public final class OfflineLinkReceipt extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Intent incoming = getIntent();
        if (!"com.gernalix.personalhub.qa.test".equals(getPackageName())
                || !("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))
                || !Intent.ACTION_VIEW.equals(incoming.getAction())
                || !incoming.hasCategory(Intent.CATEGORY_BROWSABLE)
                || !"https://workflowy.com/#/000000000001".equals(incoming.getDataString())) {
            finish();
            return;
        }
        TextView receipt = new TextView(this);
        receipt.setText("PH synthetic node received");
        setContentView(receipt);
    }
}
