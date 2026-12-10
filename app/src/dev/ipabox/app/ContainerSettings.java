// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persisted container runtime and GPU toggles.
 */
final class ContainerSettings {
    private static final String PREFS = "ipabox_settings";
    private static final String KEY_GPU = "gpu_enabled";
    private static final String KEY_HZ = "high_refresh_enabled";
    private static final String KEY_DISABLE_BACKDROP = "disable_backdrop_compute";

    private ContainerSettings() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isGpuEnabled(Context c) {
        return prefs(c).getBoolean(KEY_GPU, true);
    }

    static void setGpuEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_GPU, enabled).apply();
    }

    static boolean isHighRefreshEnabled(Context c) {
        return prefs(c).getBoolean(KEY_HZ, true);
    }

    static void setHighRefreshEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_HZ, enabled).apply();
    }

    static boolean isDisableBackdropCompute(Context c) {
        return prefs(c).getBoolean(KEY_DISABLE_BACKDROP, true);
    }

    static void setDisableBackdropCompute(Context c, boolean disabled) {
        prefs(c).edit().putBoolean(KEY_DISABLE_BACKDROP, disabled).apply();
    }
}
