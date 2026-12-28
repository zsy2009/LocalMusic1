package org.musiccloud.android;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.os.Build;
import android.util.SparseIntArray;

import androidx.core.graphics.ColorUtils;

final class ThemeColors {
    static final String SYSTEM = "system";

    static ThemeColors current(Context context) {
        var prefs = context.getSharedPreferences("native_preferences", Context.MODE_PRIVATE);
        String prior = context.getSharedPreferences("MainActivity", Context.MODE_PRIVATE)
                .getString("theme_color", SYSTEM);
        return new ThemeColors(context, prefs.getString("theme", prior));
    }

    private final Context context;
    private final SparseIntArray overrides = new SparseIntArray();

    ThemeColors(Context context, String choice) {
        this.context = context;
        int accent = Color.TRANSPARENT;
        if (SYSTEM.equals(choice)) accent = readSystemColor(context);
        else if (isHexColor(choice)) accent = Color.parseColor(choice);
        if (accent == Color.TRANSPARENT) return;

        boolean dark = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        blend(R.color.music_surface, accent, dark ? 0xff101115 : 0xfffafafa, dark ? .055f : .065f);
        blend(R.color.music_surface_low, accent, dark ? 0xff17181c : 0xfff4f4f6, .075f);
        blend(R.color.music_surface_high, accent, dark ? 0xff292a30 : 0xffe9e9ed, .13f);
        blend(R.color.music_on_surface, accent, dark ? 0xfff1f2f5 : 0xff141519, dark ? .07f : .065f);
        blend(R.color.music_on_variant, accent, dark ? 0xffd5d8de : 0xff383b42, dark ? .115f : .10f);
        blend(R.color.music_outline, accent, dark ? 0xff9a9da7 : 0xff626771, .16f);
        blend(R.color.music_primary, accent, dark ? 0xfff0f2f6 : 0xff050710, dark ? .31f : .40f);
        overrides.put(R.color.music_on_primary, dark ? 0xff141519 : Color.WHITE);
        blend(R.color.music_primary_container, accent, dark ? 0xff222328 : 0xfffafafa, dark ? .225f : .26f);
        blend(R.color.music_on_primary_container, accent, dark ? 0xffeceef0 : 0xff17191f, dark ? .11f : .14f);
        blend(R.color.music_secondary_container, accent, dark ? 0xff272a30 : 0xffeef1f4, dark ? .15f : .14f);
        blend(R.color.music_on_secondary_container, accent, dark ? 0xffe9ebef : 0xff1c2028, dark ? .095f : .105f);
    }

    private static boolean isHexColor(String value) {
        return value != null && value.matches("#[a-fA-F0-9]{6}");
    }

    private static int readSystemColor(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return Color.TRANSPARENT;
        try {
            return context.getColor(android.R.color.system_accent1_500);
        } catch (Resources.NotFoundException unavailable) {
            return Color.TRANSPARENT;
        }
    }

    private void blend(int role, int accent, int base, float amount) {
        overrides.put(role, ColorUtils.blendARGB(base, accent, amount));
    }

    int color(int role) {
        int index = overrides.indexOfKey(role);
        return index < 0 ? context.getColor(role) : overrides.valueAt(index);
    }

}
