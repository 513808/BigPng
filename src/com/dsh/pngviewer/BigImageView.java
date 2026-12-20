package com.dsh.pngviewer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayDeque;
import java.util.HashSet;

public class BigImageView extends View {
    public static final int TILE = 512;
    private static final float RAW_ZOOM_THRESHOLD = 0.75f;

    private Bitmap[] levels;
    private int imageWidth;
    private int imageHeight;
    private int rawWidth;
    private int rawHeight;
    private int rotation = 0;
    private RandomAccessFile raw;
    private long rawLength;

    // 高清瓦片由后台线程加载，绘制线程只使用已经在缓存里的瓦片，
    // 找不到的先由缩略图垫底，加载完成后再自动刷新成清晰瓦片。
    private final Object tileLock = new Object();
    private final ArrayDeque<Long> tileQueue = new ArrayDeque<Long>();
    private final HashSet<Long> pendingTiles = new HashSet<Long>();
    private final HashSet<Long> wantedTiles = new HashSet<Long>();
    private Thread tileWorker;
    private volatile int tileGen = 0;

    private LruCache<Long, Bitmap> tiles;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF dst = new RectF();

    private float zoom = 1f;
    private float offsetX;
    private float offsetY;
    private float fitZoom = 1f;
    private float minZoom = 1f;
    private float maxZoom = 4f;
    private boolean ready = false;
    private boolean pendingFit = false;
    private boolean wasFit = true;
    private boolean doubleTapEnabled = true;
    private float maxZoomFactor = 32f;
    private boolean highDetail = true;

    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private final int touchSlop;
    private int dragPointerId = -1;
    private float lastTouchX;
    private float lastTouchY;
    private float downTouchX;
    private float downTouchY;
    private boolean touching;
    private boolean dragActive;

    public BigImageView(Context context) {
        this(context, null);
    }

    public BigImageView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setFocusable(true);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        paint.setFilterBitmap(true);
        tiles = new LruCache<Long, Bitmap>(48 * 1024 * 1024) {
            @Override
            protected int sizeOf(Long key, Bitmap value) {
                return value.getByteCount();
            }
        };
        scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector d) {
                        return handleScale(d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                    }
                });
        gestureDetector = new GestureDetector(context,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(MotionEvent e) {
                        return true;
                    }

                    @Override
                    public boolean onDoubleTap(MotionEvent e) {
                        handleDoubleTap(e.getX(), e.getY());
                        return true;
                    }
                });
    }

    public void setImageData(int w, int h, Bitmap[] levels, File rawFile, int rotation) {
        release();
        this.rawWidth = w;
        this.rawHeight = h;
        this.rotation = (rotation == 90 || rotation == 180 || rotation == 270) ? rotation : 0;
        if (this.rotation == 90 || this.rotation == 270) {
            this.imageWidth = h;
            this.imageHeight = w;
        } else {
            this.imageWidth = w;
            this.imageHeight = h;
        }
        this.levels = levels;
        if (rawFile != null && rawFile.isFile()) {
            try {
                RandomAccessFile raf = new RandomAccessFile(rawFile, "r");
                if (raf.length() == (long) w * h * 3L) {
                    raw = raf;
                    rawLength = raf.length();
                } else {
                    raf.close();
                }
            } catch (IOException ignored) {
                raw = null;
            }
        }
        ready = true;
        if (getWidth() > 0 && getHeight() > 0) {
            fit();
        } else {
            pendingFit = true;
        }
        invalidate();
    }

    public void setOptions(boolean doubleTapEnabled, float maxZoomFactor, boolean highDetail) {
        this.doubleTapEnabled = doubleTapEnabled;
        this.maxZoomFactor = Math.max(2f, maxZoomFactor);
        boolean detailTurnedOff = this.highDetail && !highDetail;
        this.highDetail = highDetail;
        if (detailTurnedOff) {
            synchronized (tileLock) {
                tileQueue.clear();
                pendingTiles.clear();
                wantedTiles.clear();
            }
            tiles.evictAll();
        }
        if (ready) {
            recomputeMaxZoom();
            if (zoom > maxZoom) {
                zoom = maxZoom;
            }
            clamp();
            invalidate();
        }
    }

    private void recomputeMaxZoom() {
        maxZoom = Math.min(fitZoom * maxZoomFactor, 8f);
        if (maxZoom < fitZoom) {
            maxZoom = fitZoom;
        }
    }

    public void release() {
        synchronized (tileLock) {
            tileGen++;
            tileQueue.clear();
            pendingTiles.clear();
            wantedTiles.clear();
            tileWorker = null;
            tileLock.notifyAll();
        }
        if (raw != null) {
            try {
                raw.close();
            } catch (IOException ignored) {
            }
            raw = null;
        }
        rawLength = 0;
        if (tiles != null) {
            tiles.evictAll();
        }
        levels = null;
        ready = false;
        rotation = 0;
        rawWidth = 0;
        rawHeight = 0;
    }

    private void fit() {
        if (!ready || getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        float vw = getWidth();
        float vh = getHeight();
        fitZoom = Math.min(vw / imageWidth, vh / imageHeight);
        minZoom = fitZoom;
        recomputeMaxZoom();
        zoom = fitZoom;
        offsetX = (vw - imageWidth * zoom) / 2f;
        offsetY = (vh - imageHeight * zoom) / 2f;
        wasFit = true;
        pendingFit = false;
        invalidate();
    }

    private void clamp() {
        float vw = getWidth();
        float vh = getHeight();
        float sw = imageWidth * zoom;
        float sh = imageHeight * zoom;
        if (sw <= vw) {
            offsetX = (vw - sw) / 2f;
        } else {
            if (offsetX > 0) {
                offsetX = 0;
            }
            if (offsetX < vw - sw) {
                offsetX = vw - sw;
            }
        }
        if (sh <= vh) {
            offsetY = (vh - sh) / 2f;
        } else {
            if (offsetY > 0) {
                offsetY = 0;
            }
            if (offsetY < vh - sh) {
                offsetY = vh - sh;
            }
        }
    }

    private boolean handleScale(float factor, float fx, float fy) {
        if (!ready) {
            return false;
        }
        float nz = zoom * factor;
        if (nz < minZoom) {
            nz = minZoom;
        }
        if (nz > maxZoom) {
            nz = maxZoom;
        }
        if (nz == zoom) {
            return true;
        }
        offsetX = fx - (fx - offsetX) * (nz / zoom);
        offsetY = fy - (fy - offsetY) * (nz / zoom);
        zoom = nz;
        wasFit = Math.abs(zoom - fitZoom) < 1e-4f;
        clamp();
        invalidate();
        return true;
    }

    private void zoomAt(float nz, float cx, float cy) {
        if (nz < minZoom) {
            nz = minZoom;
        }
        if (nz > maxZoom) {
            nz = maxZoom;
        }
        offsetX = cx - (cx - offsetX) * (nz / zoom);
        offsetY = cy - (cy - offsetY) * (nz / zoom);
        zoom = nz;
        wasFit = Math.abs(zoom - fitZoom) < 1e-4f;
        clamp();
        invalidate();
    }

    private void handleDoubleTap(float x, float y) {
        if (!ready || !doubleTapEnabled) {
            return;
        }
        if (zoom > fitZoom * 1.25f) {
            zoomAt(fitZoom, x, y);
        } else if (fitZoom < 1f) {
            zoomAt(1f, x, y);
        } else {
            zoomAt(fitZoom * 2f, x, y);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!ready) {
            return false;
        }
        scaleDetector.onTouchEvent(e);
        gestureDetector.onTouchEvent(e);
        int action = e.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                dragPointerId = e.getPointerId(0);
                lastTouchX = e.getX(0);
                lastTouchY = e.getY(0);
                downTouchX = lastTouchX;
                downTouchY = lastTouchY;
                touching = true;
                dragActive = false;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                // 进入双指缩放，暂停单指拖动
                touching = false;
                dragActive = false;
                break;
            case MotionEvent.ACTION_MOVE:
                // 自己做单指拖动，不依赖 GestureDetector.onScroll，
                // 这样长按进入全屏后继续移动手指也能拖动画面。
                if (touching && e.getPointerCount() == 1 && !scaleDetector.isInProgress()) {
                    int idx = e.findPointerIndex(dragPointerId);
                    if (idx >= 0) {
                        float x = e.getX(idx);
                        float y = e.getY(idx);
                        if (!dragActive) {
                            float mx = x - downTouchX;
                            float my = y - downTouchY;
                            if (mx * mx + my * my > (float) touchSlop * touchSlop) {
                                dragActive = true;
                                lastTouchX = x;
                                lastTouchY = y;
                            }
                        } else {
                            float dx = x - lastTouchX;
                            float dy = y - lastTouchY;
                            if (dx != 0f || dy != 0f) {
                                offsetX += dx;
                                offsetY += dy;
                                wasFit = false;
                                clamp();
                                invalidate();
                            }
                            lastTouchX = x;
                            lastTouchY = y;
                        }
                    }
                }
                break;
            case MotionEvent.ACTION_POINTER_UP: {
                int upIdx = e.getActionIndex();
                int remain = (upIdx == 0) ? 1 : 0;
                if (e.getPointerCount() - 1 == 1) {
                    dragPointerId = e.getPointerId(remain);
                    lastTouchX = e.getX(remain);
                    lastTouchY = e.getY(remain);
                    downTouchX = lastTouchX;
                    downTouchY = lastTouchY;
                    touching = true;
                    dragActive = false;
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                touching = false;
                dragActive = false;
                dragPointerId = -1;
                break;
            default:
                break;
        }
        return true;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (ready) {
            if (oldw == 0 || wasFit || pendingFit) {
                fit();
            } else {
                fitZoom = Math.min((float) w / imageWidth, (float) h / imageHeight);
                minZoom = fitZoom;
                recomputeMaxZoom();
                if (zoom < fitZoom) {
                    zoom = fitZoom;
                }
                clamp();
                invalidate();
            }
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!ready) {
            return;
        }
        // 画布不铺纯黑底：保持透明，露出窗口主题背景（浅色/深色跟随系统）
        canvas.save();
        canvas.translate(offsetX, offsetY);
        canvas.scale(zoom, zoom);
        applyRotation(canvas);
        boolean useRaw = highDetail && raw != null && zoom > RAW_ZOOM_THRESHOLD;
        if (useRaw) {
            // 先用缩略图垫底：缩放/拖动期间即使高清瓦片还没来，也有完整画面
            Bitmap base = pickLevel(zoom);
            if (base != null) {
                dst.set(0, 0, rawWidth, rawHeight);
                canvas.drawBitmap(base, null, dst, paint);
            }
            float vx0 = Math.max(0f, -offsetX / zoom);
            float vy0 = Math.max(0f, -offsetY / zoom);
            float vx1 = Math.min((float) imageWidth, (getWidth() - offsetX) / zoom);
            float vy1 = Math.min((float) imageHeight, (getHeight() - offsetY) / zoom);
            int tx0 = 0;
            int tx1 = -1;
            int ty0 = 0;
            int ty1 = -1;
            if (vx1 > vx0 && vy1 > vy0) {
                float rxa;
                float rxb;
                float rya;
                float ryb;
                switch (rotation) {
                    case 90:
                        rxa = vy0;
                        rxb = vy1;
                        rya = rawHeight - vx1;
                        ryb = rawHeight - vx0;
                        break;
                    case 180:
                        rxa = rawWidth - vx1;
                        rxb = rawWidth - vx0;
                        rya = rawHeight - vy1;
                        ryb = rawHeight - vy0;
                        break;
                    case 270:
                        rxa = rawWidth - vy1;
                        rxb = rawWidth - vy0;
                        rya = vx0;
                        ryb = vx1;
                        break;
                    default:
                        rxa = vx0;
                        rxb = vx1;
                        rya = vy0;
                        ryb = vy1;
                        break;
                }
                float rx0 = Math.max(0f, rxa);
                float ry0 = Math.max(0f, rya);
                float rx1 = Math.min((float) rawWidth, rxb);
                float ry1 = Math.min((float) rawHeight, ryb);
                if (rx1 > rx0 && ry1 > ry0) {
                    tx0 = (int) (rx0 / TILE);
                    tx1 = (int) ((rx1 - 0.001f) / TILE);
                    ty0 = (int) (ry0 / TILE);
                    ty1 = (int) ((ry1 - 0.001f) / TILE);
                }
            }
            synchronized (tileLock) {
                wantedTiles.clear();
                for (int ty = ty0; ty <= ty1; ty++) {
                    for (int tx = tx0; tx <= tx1; tx++) {
                        long key = ((long) ty << 20) | (long) tx;
                        wantedTiles.add(key);
                        if (tiles.get(key) == null && pendingTiles.add(key)) {
                            tileQueue.add(key);
                        }
                    }
                }
                if (!tileQueue.isEmpty()) {
                    if (tileWorker == null) {
                        final int gen = tileGen;
                        tileWorker = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                tileLoop(gen);
                            }
                        }, "bigpng-tiles");
                        tileWorker.setDaemon(true);
                        tileWorker.start();
                    }
                    tileLock.notifyAll();
                }
            }
            for (int ty = ty0; ty <= ty1; ty++) {
                for (int tx = tx0; tx <= tx1; tx++) {
                    long key = ((long) ty << 20) | (long) tx;
                    Bitmap b = tiles.get(key);
                    if (b != null) {
                        canvas.drawBitmap(b, (float) tx * TILE, (float) ty * TILE, paint);
                    }
                }
            }
        } else {
            synchronized (tileLock) {
                if (!tileQueue.isEmpty() || !wantedTiles.isEmpty()) {
                    tileQueue.clear();
                    pendingTiles.clear();
                    wantedTiles.clear();
                }
            }
            Bitmap b = pickLevel(zoom);
            if (b != null) {
                dst.set(0, 0, rawWidth, rawHeight);
                canvas.drawBitmap(b, null, dst, paint);
            }
        }
        canvas.restore();
    }

    private void applyRotation(Canvas canvas) {
        switch (rotation) {
            case 90:
                canvas.translate(rawHeight, 0f);
                canvas.rotate(90f);
                break;
            case 180:
                canvas.translate(rawWidth, rawHeight);
                canvas.rotate(180f);
                break;
            case 270:
                canvas.translate(0f, rawWidth);
                canvas.rotate(270f);
                break;
            default:
                break;
        }
    }

    private void tileLoop(int gen) {
        try {
            while (true) {
                long key;
                synchronized (tileLock) {
                    while (gen == tileGen && tileQueue.isEmpty()) {
                        try {
                            tileLock.wait(1000);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    if (gen != tileGen) {
                        return;
                    }
                    Long boxed = tileQueue.poll();
                    if (boxed == null) {
                        continue;
                    }
                    key = boxed;
                }
                int tx = (int) (key & 0xFFFFF);
                int ty = (int) (key >>> 20);
                final Bitmap b = loadTile(tx, ty);
                final long fk = key;
                final int fgen = gen;
                boolean posted = post(new Runnable() {
                    @Override
                    public void run() {
                        synchronized (tileLock) {
                            if (fgen != tileGen) {
                                if (b != null) {
                                    b.recycle();
                                }
                                return;
                            }
                            pendingTiles.remove(fk);
                            if (b != null && wantedTiles.contains(fk)) {
                                tiles.put(fk, b);
                            } else if (b != null) {
                                b.recycle();
                            }
                        }
                        invalidate();
                    }
                });
                if (!posted) {
                    synchronized (tileLock) {
                        if (fgen == tileGen) {
                            pendingTiles.remove(fk);
                        }
                    }
                    if (b != null) {
                        b.recycle();
                    }
                    return;
                }
            }
        } finally {
            synchronized (tileLock) {
                if (gen == tileGen) {
                    tileWorker = null;
                    tileLock.notifyAll();
                }
            }
        }
    }

    private Bitmap pickLevel(float z) {
        if (levels == null) {
            return null;
        }
        int best = -1;
        for (int k = 0; k < levels.length; k++) {
            if (levels[k] == null) {
                continue;
            }
            if (best < 0) {
                best = k;
            }
            float s = 1 << (k + 1);
            if (z * s <= 1.001f) {
                best = k;
            }
        }
        return best >= 0 ? levels[best] : null;
    }

    private Bitmap loadTile(int tx, int ty) {
        RandomAccessFile raf = raw;
        if (raf == null) {
            return null;
        }
        final int w = rawWidth;
        final int h = rawHeight;
        int x0 = tx * TILE;
        int y0 = ty * TILE;
        if (x0 >= w || y0 >= h) {
            return null;
        }
        int tw = Math.min(TILE, w - x0);
        int th = Math.min(TILE, h - y0);
        long rowBytes = (long) w * 3L;
        byte[] row = new byte[tw * 3];
        int[] px = new int[tw * th];
        try {
            for (int y = 0; y < th; y++) {
                raf.seek((long) (y0 + y) * rowBytes + (long) x0 * 3L);
                raf.readFully(row, 0, tw * 3);
                int base = y * tw;
                int o = 0;
                for (int x = 0; x < tw; x++, o += 3) {
                    px[base + x] = 0xFF000000
                            | ((row[o] & 0xff) << 16)
                            | ((row[o + 1] & 0xff) << 8)
                            | (row[o + 2] & 0xff);
                }
            }
        } catch (IOException e) {
            return null;
        }
        try {
            return Bitmap.createBitmap(px, tw, th, Bitmap.Config.ARGB_8888);
        } catch (OutOfMemoryError e) {
            return null;
        }
    }
}
