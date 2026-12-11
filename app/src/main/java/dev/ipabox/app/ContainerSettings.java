// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;

/**
 * Persisted container runtime, GPU, and developer debugging bridge settings.
 */
public final class ContainerSettings {
    static final int DEV_BRIDGE_PORT = 8765;
    public static final int THEME_SYSTEM = 0;
    public static final int THEME_LIGHT = 1;
    public static final int THEME_DARK = 2;

    private static final String PREFS = "ipabox_settings";
    private static final String KEY_GPU = "gpu_enabled";
    private static final String KEY_HZ = "high_refresh_enabled";
    private static final String KEY_DISABLE_BACKDROP = "disable_backdrop_compute";
    private static final String KEY_DEV_BRIDGE = "dev_bridge_enabled";
    private static final String KEY_DEV_LAN = "dev_bridge_lan";
    private static final String KEY_DEV_TOKEN = "dev_bridge_token";
    private static final String KEY_KEEP_ALIVE = "container_keep_alive";
    private static final String KEY_AUTO_PREWARM = "auto_prewarm";
    private static final String KEY_AUTO_CHECK_UPDATE = "auto_check_update";
    private static final String KEY_FLOATING_BAR = "container_floating_bar";
    private static final String KEY_FILL_SCREEN = "fill_screen";
    private static final String KEY_SHOW_SYSTEM_TOOLS = "show_system_tools";
    private static final String KEY_THEME_MODE = "theme_mode";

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

    static boolean isDevBridgeEnabled(Context c) {
        return prefs(c).getBoolean(KEY_DEV_BRIDGE, false);
    }

    static void setDevBridgeEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_DEV_BRIDGE, enabled).apply();
    }

    static boolean isDevBridgeLanAllowed(Context c) {
        return prefs(c).getBoolean(KEY_DEV_LAN, false);
    }

    static void setDevBridgeLanAllowed(Context c, boolean allowed) {
        prefs(c).edit().putBoolean(KEY_DEV_LAN, allowed).apply();
    }

    static boolean isKeepAliveEnabled(Context c) {
        return prefs(c).getBoolean(KEY_KEEP_ALIVE, true);
    }

    static void setKeepAliveEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_KEEP_ALIVE, enabled).apply();
    }

    static boolean isAutoPrewarmEnabled(Context c) {
        return prefs(c).getBoolean(KEY_AUTO_PREWARM, true);
    }

    static void setAutoPrewarmEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_AUTO_PREWARM, enabled).apply();
    }

    static boolean isAutoCheckUpdateEnabled(Context c) {
        return prefs(c).getBoolean(KEY_AUTO_CHECK_UPDATE, true);
    }

    static void setAutoCheckUpdateEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_AUTO_CHECK_UPDATE, enabled).apply();
    }

    static boolean isFloatingBarEnabled(Context c) {
        return prefs(c).getBoolean(KEY_FLOATING_BAR, true);
    }

    static void setFloatingBarEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_FLOATING_BAR, enabled).apply();
    }

    static boolean isFillScreenEnabled(Context c) {
        return prefs(c).getBoolean(KEY_FILL_SCREEN, true);
    }

    static void setFillScreenEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_FILL_SCREEN, enabled).apply();
    }

    static boolean isShowSystemToolsEnabled(Context c) {
        return prefs(c).getBoolean(KEY_SHOW_SYSTEM_TOOLS, true);
    }

    static void setShowSystemToolsEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_SHOW_SYSTEM_TOOLS, enabled).apply();
    }

    public static int getThemeMode(Context c) {
        int mode = prefs(c).getInt(KEY_THEME_MODE, THEME_SYSTEM);
        return (mode == THEME_LIGHT || mode == THEME_DARK) ? mode : THEME_SYSTEM;
    }

    public static void setThemeMode(Context c, int mode) {
        int clean = (mode == THEME_LIGHT || mode == THEME_DARK) ? mode : THEME_SYSTEM;
        prefs(c).edit().putInt(KEY_THEME_MODE, clean).apply();
    }

    static synchronized String getDevBridgeToken(Context c) {
        String existing = prefs(c).getString(KEY_DEV_TOKEN, null);
        if (existing != null && existing.length() == 16) return existing;
        return regenerateDevBridgeToken(c);
    }

    static synchronized String regenerateDevBridgeToken(Context c) {
        byte[] raw = new byte[8];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(16);
        for (byte b : raw) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        String token = sb.toString();
        prefs(c).edit().putString(KEY_DEV_TOKEN, token).apply();
        return token;
    }
}
