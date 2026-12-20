package com.dsh.pngviewer;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_PICK = 1001;

    private BigImageView imageView;
    private TextView status;
    private WavyProgressBar progress;
    private Button openButton;
    private Button openButtonMain;
    private LinearLayout welcome;
    private LinearLayout bottomBar;
    private ImageButton settingsButton;
    private boolean imageLoaded = false;
    private boolean touching = false;
    private boolean controlsHidden = false;
    private boolean longPressFired = false;
    private float downX;
    private float downY;
    private int longPressSlop;
    private int doubleTapTimeout;
    private boolean gestureStartedHidden = false;
    private boolean gestureMoved = false;
    private long lastTapUpTime = 0;

    private final Runnable autoHideRunnable = new Runnable() {
        @Override
        public void run() {
            if (!touching) {
                hideControls();
            }
        }
    };

    private final Runnable longPressRunnable = new Runnable() {
        @Override
        public void run() {
            if (imageLoaded) {
                enterFullscreen();
                longPressFired = true;
            }
        }
    };

    /** 全屏状态下单击：等双击间隔过去仍无第二次触摸，才恢复控件。 */
    private final Runnable tapShowRunnable = new Runnable() {
        @Override
        public void run() {
            if (imageLoaded && controlsHidden) {
                showControls();
            }
        }
    };

    private final Handler ui = new Handler(Looper.getMainLooper());
    private int generation = 0;
    private long pendingSize = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        imageView = (BigImageView) findViewById(R.id.image_view);
        status = (TextView) findViewById(R.id.status);
        progress = (WavyProgressBar) findViewById(R.id.progress);
        openButton = (Button) findViewById(R.id.open_button);
        openButtonMain = (Button) findViewById(R.id.open_button_main);
        welcome = (LinearLayout) findViewById(R.id.welcome);
        bottomBar = (LinearLayout) findViewById(R.id.bottom_bar);
        longPressSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout();
        View.OnClickListener picker = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickFile();
            }
        };
        openButton.setOnClickListener(picker);
        openButtonMain.setOnClickListener(picker);
        settingsButton = (ImageButton) findViewById(R.id.settings_button);
        settingsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
        TextView versionLabel = (TextView) findViewById(R.id.version_label);
        try {
            versionLabel.setText("v" + getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        android.content.SharedPreferences sp = getSharedPreferences("settings", MODE_PRIVATE);
        boolean keepAwake = sp.getBoolean("keep_awake", true);
        if (keepAwake) {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        imageView.setOptions(
                sp.getBoolean("double_tap", true),
                sp.getFloat("max_zoom_factor", 32f),
                sp.getBoolean("high_detail", true));
        showControls();
    }

    @Override
    protected void onPause() {
        cancelAutoHide();
        cancelLongPress();
        cancelTapShow();
        super.onPause();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            touching = true;
            longPressFired = false;
            gestureStartedHidden = controlsHidden;
            gestureMoved = false;
            downX = ev.getRawX();
            downY = ev.getRawY();
            cancelAutoHide();
            cancelLongPress();
            cancelTapShow();
            ui.postDelayed(longPressRunnable, 1400);
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            gestureMoved = true;
            cancelLongPress();
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (!longPressFired && ev.getPointerCount() == 1) {
                float dx = ev.getRawX() - downX;
                float dy = ev.getRawY() - downY;
                if (dx * dx + dy * dy > (float) longPressSlop * longPressSlop) {
                    gestureMoved = true;
                    cancelLongPress();
                }
            } else if (ev.getPointerCount() > 1) {
                gestureMoved = true;
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            boolean wasLongPress = longPressFired;
            boolean startedHidden = gestureStartedHidden;
            boolean moved = gestureMoved;
            longPressFired = false;
            cancelLongPress();
            touching = false;
            scheduleAutoHide();
            if (!wasLongPress && startedHidden && !moved && action == MotionEvent.ACTION_UP) {
                // 全屏状态下：拖动/缩放保持全屏；单击才恢复控件。
                // 双击缩放时第一次抬起不算单击，避免误弹控件。
                long now = SystemClock.uptimeMillis();
                if (now - lastTapUpTime < doubleTapTimeout) {
                    lastTapUpTime = 0;
                } else {
                    lastTapUpTime = now;
                    ui.removeCallbacks(tapShowRunnable);
                    ui.postDelayed(tapShowRunnable, doubleTapTimeout);
                }
            } else {
                lastTapUpTime = 0;
            }
            if (wasLongPress && action == MotionEvent.ACTION_UP) {
                // 长按触发全屏后吞掉抬起事件，避免误触底部按钮
                return true;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    private void scheduleAutoHide() {
        cancelAutoHide();
        if (imageLoaded && !touching) {
            ui.postDelayed(autoHideRunnable, 2000);
        }
    }

    private void cancelAutoHide() {
        ui.removeCallbacks(autoHideRunnable);
    }

    private void cancelLongPress() {
        ui.removeCallbacks(longPressRunnable);
    }

    private void cancelTapShow() {
        ui.removeCallbacks(tapShowRunnable);
    }

    private void showControls() {
        cancelTapShow();
        controlsHidden = false;
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        if (settingsButton != null) {
            settingsButton.setVisibility(View.VISIBLE);
        }
        if (imageLoaded && bottomBar != null) {
            bottomBar.setVisibility(View.VISIBLE);
        }
        scheduleAutoHide();
    }

    private void hideControls() {
        if (!imageLoaded || touching || controlsHidden) {
            return;
        }
        enterFullscreen();
    }

    private void enterFullscreen() {
        cancelTapShow();
        controlsHidden = true;
        bottomBar.setVisibility(View.GONE);
        settingsButton.setVisibility(View.GONE);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private void pickFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_PICK);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) {
            return;
        }
        Uri uri = data.getData();
        if (uri == null) {
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        queryFileInfo(uri);
        startLoad(uri);
    }

    private void queryFileInfo(Uri uri) {
        pendingSize = -1;
        Cursor c = null;
        try {
            c = getContentResolver().query(uri,
                    new String[]{OpenableColumns.SIZE},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                int sizeIdx = c.getColumnIndex(OpenableColumns.SIZE);
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                    pendingSize = c.getLong(sizeIdx);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                c.close();
            }
        }
    }

    private void startLoad(final Uri uri) {
        final int gen = ++generation;
        final long size = pendingSize;
        imageLoaded = false;
        cancelAutoHide();
        cancelLongPress();
        cancelTapShow();
        controlsHidden = false;
        longPressFired = false;
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        settingsButton.setVisibility(View.VISIBLE);
        openButton.setEnabled(false);
        openButtonMain.setEnabled(false);
        welcome.setVisibility(View.GONE);
        bottomBar.setVisibility(View.VISIBLE);
        progress.setVisibility(View.VISIBLE);
        progress.setProgress(1);
        status.setText("正在读取…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final ImageLoader.Result r = ImageLoader.load(MainActivity.this, uri, size,
                            new ImageLoader.Callback() {
                                @Override
                                public void onHeader(final int w, final int h) {
                                    ui.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (gen == generation) {
                                                status.setText("解码中 · " + w + "×" + h);
                                            }
                                        }
                                    });
                                }

                                @Override
                                public void onProgress(final int percent) {
                                    ui.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (gen == generation) {
                                                progress.setProgress(percent);
                                                status.setText("解码中 " + percent + "%");
                                            }
                                        }
                                    });
                                }
                            });
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (gen != generation) {
                                return;
                            }
                            openButton.setEnabled(true);
                            openButtonMain.setEnabled(true);
                            progress.setVisibility(View.GONE);
                            String sizeText = (size > 0)
                                    ? String.format(Locale.US, "%.1f MB", size / 1048576.0)
                                    : "";
                            boolean rotated = r.rotation == 90 || r.rotation == 270;
                            int dispW = rotated ? r.origHeight : r.origWidth;
                            int dispH = rotated ? r.origWidth : r.origHeight;
                            String text = dispW + "×" + dispH;
                            if (r.format != null && r.format.length() > 0) {
                                text += " · " + r.format;
                            }
                            if (r.width != r.origWidth || r.height != r.origHeight) {
                                int sample = Math.max(1, Math.round((float) r.origWidth / r.width));
                                text += " · 采样1/" + sample;
                            }
                            if (sizeText.length() > 0) {
                                text += " · " + sizeText;
                            }
                            if (r.fromCache) {
                                text += " · 缓存";
                            }
                            status.setText(text);
                            imageView.setImageData(r.width, r.height, r.levels, r.rawFile,
                                    r.rotation);
                            imageLoaded = true;
                            showControls();
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (gen != generation) {
                                return;
                            }
                            openButton.setEnabled(true);
                            openButtonMain.setEnabled(true);
                            progress.setVisibility(View.GONE);
                            String msg = t.getMessage();
                            if (msg == null || msg.length() == 0) {
                                msg = t.toString();
                            }
                            status.setText("打开失败：" + msg);
                            Toast.makeText(MainActivity.this, "打开失败：" + msg,
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }, "png-loader").start();
    }

    @Override
    protected void onDestroy() {
        generation++;
        cancelAutoHide();
        cancelLongPress();
        cancelTapShow();
        if (imageView != null) {
            imageView.release();
        }
        super.onDestroy();
    }
}
