package com.tvcam;

import android.content.Context;
import android.content.SharedPreferences;

public class Prefs {
    public static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("tvcam", Context.MODE_PRIVATE);
    }
    public static boolean enabled(Context c) { return sp(c).getBoolean("enabled", true); }
    public static void setEnabled(Context c, boolean v) { sp(c).edit().putBoolean("enabled", v).apply(); }
    public static int get(Context c, String k, int d) { return sp(c).getInt(k, d); }
    public static void put(Context c, String k, int v) { sp(c).edit().putInt(k, v).apply(); }
}
