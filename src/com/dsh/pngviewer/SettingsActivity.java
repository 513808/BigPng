package com.dsh.pngviewer;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.ImageButton;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.Locale;

public class SettingsActivity extends Activity {
    private static final String PREFS = "settings";
    private static final String KEY_KEEP_AWAKE = "keep_awake";
    private static final String KEY_DOUBLE_TAP = "double_tap";
    private static final String KEY_HIGH_DETAIL = "high_detail";
    private static final String KEY_MAX_ZOOM = "max_zoom_factor";
    private static final float DEFAULT_MAX_ZOOM = 32f;

    private TextView cacheSize;
    private File cacheRoot;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        cacheRoot = new File(getCacheDir(), "bigpng");

        ImageButton back = (ImageButton) findViewById(R.id.back_button);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        final SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        Switch keepAwake = (Switch) findViewById(R.id.keep_awake_switch);
        keepAwake.setChecked(sp.getBoolean(KEY_KEEP_AWAKE, true));
        keepAwake.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                sp.edit().putBoolean(KEY_KEEP_AWAKE, isChecked).apply();
            }
        });

        Switch doubleTap = (Switch) findViewById(R.id.double_tap_switch);
        doubleTap.setChecked(sp.getBoolean(KEY_DOUBLE_TAP, true));
        doubleTap.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                sp.edit().putBoolean(KEY_DOUBLE_TAP, isChecked).apply();
            }
        });

        Switch highDetail = (Switch) findViewById(R.id.high_detail_switch);
        highDetail.setChecked(sp.getBoolean(KEY_HIGH_DETAIL, true));
        highDetail.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                sp.edit().putBoolean(KEY_HIGH_DETAIL, isChecked).apply();
            }
        });

        final TextView zoom16 = (TextView) findViewById(R.id.zoom_16);
        final TextView zoom32 = (TextView) findViewById(R.id.zoom_32);
        final TextView zoom64 = (TextView) findViewById(R.id.zoom_64);
        final float[] values = {16f, 32f, 64f};
        final TextView[] buttons = {zoom16, zoom32, zoom64};
        selectZoom(buttons, sp.getFloat(KEY_MAX_ZOOM, DEFAULT_MAX_ZOOM));
        for (int i = 0; i < buttons.length; i++) {
            final float value = values[i];
            buttons[i].setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    sp.edit().putFloat(KEY_MAX_ZOOM, value).apply();
                    selectZoom(buttons, value);
                }
            });
        }

        cacheSize = (TextView) findViewById(R.id.cache_size);
        updateCacheSize();
        Button clear = (Button) findViewById(R.id.clear_cache_button);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                deleteRecursive(cacheRoot);
                updateCacheSize();
                Toast.makeText(SettingsActivity.this, "缓存已清除", Toast.LENGTH_SHORT).show();
            }
        });

        TextView version = (TextView) findViewById(R.id.version_text);
        try {
            version.setText("版本 " + getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName);
        } catch (Exception ignored) {
        }
    }

    private void updateCacheSize() {
        cacheSize.setText("当前占用 " + formatSize(dirSize(cacheRoot)));
    }

    private static void selectZoom(TextView[] buttons, float current) {
        for (int i = 0; i < buttons.length; i++) {
            float value = i == 0 ? 16f : (i == 1 ? 32f : 64f);
            buttons[i].setSelected(value == current);
        }
    }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) {
            return 0;
        }
        if (f.isFile()) {
            return f.length();
        }
        long total = 0;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File kid : kids) {
                total += dirSize(kid);
            }
        }
        return total;
    }

    private static String formatSize(long bytes) {
        if (bytes <= 0) {
            return "0 MB";
        }
        double mb = bytes / 1048576.0;
        if (mb >= 1.0) {
            return String.format(Locale.US, "%.1f MB", mb);
        }
        return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File kid : kids) {
                    deleteRecursive(kid);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
