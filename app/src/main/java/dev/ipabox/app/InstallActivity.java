// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Receives shared or opened .ipa files and forwards them to ContainerActivity.
 */
public final class InstallActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        finish();
        if (Setup.needed(this)) {
            Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show();
            return;
        }
        Intent incoming = getIntent();
        if (incoming != null && Intent.ACTION_VIEW.equals(incoming.getAction()) && incoming.getData() != null
                && "itms-services".equalsIgnoreCase(incoming.getData().getScheme())) {
            Intent ota = new Intent(this, LauncherActivity.class)
                    .setAction(OtaInstaller.ACTION_OTA)
                    .setData(incoming.getData())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(ota);
            return;
        }
        ClipData clip = null;
        for (Uri u : files(getIntent())) {
            String name = IpaInstaller.displayName(this, u);
            if (name != null && !name.toLowerCase(Locale.ROOT).endsWith(".ipa")) {
                Toast.makeText(this, getString(R.string.ipa_not_ipa, name), Toast.LENGTH_LONG).show();
                continue;
            }
            if (clip == null) clip = ClipData.newRawUri(null, u);
            else clip.addItem(new ClipData.Item(u));
        }
        if (clip == null) return;
        Intent i = new Intent(this, LauncherActivity.class)
                .setAction(IpaInstaller.ACTION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(clip);
        try {
            startActivity(i);
        } catch (SecurityException e) {
            Toast.makeText(this, getString(R.string.ipa_read_failed, clip.getItemAt(0).getUri()), Toast.LENGTH_LONG).show();
        }
    }

    private static ArrayList<Uri> files(Intent intent) {
        ArrayList<Uri> out = new ArrayList<>();
        String action = intent == null ? null : intent.getAction();
        if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            out.add(intent.getData());
        } else if (Intent.ACTION_SEND.equals(action)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) out.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> us = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (us != null) out.addAll(us);
        }
        return out;
    }
}
