package com.dsh.pngviewer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.Locale;

/**
 * Decodes an image on a background thread into a pyramid of small bitmaps plus an
 * optional on-disk RGB copy used for detail tiles when zoomed in.
 *
 * PNG files use {@link PngDecoder} for full-quality streaming decode. Other image
 * formats (JPEG, WebP, GIF, BMP, HEIF, ...) go through the platform decoder: either
 * strips via BitmapRegionDecoder, or a sampled full decode if region decoding is
 * not supported. All results are stored in RGB with alpha composited on white.
 */
public final class ImageLoader {
    public interface Callback {
        void onHeader(int width, int height);

        void onProgress(int percent);
    }

    public static final class Result {
        public int origWidth;
        public int origHeight;
        /** dimensions actually stored in the pyramid / raw cache */
        public int width;
        public int height;
        /** index k is the bitmap scaled down by 2^(k+1) */
        public Bitmap[] levels;
        public File rawFile;
        public boolean fromCache;
        public long decodeMillis;
        /** clockwise rotation needed for display: 0 / 90 / 180 / 270 */
        public int rotation;
        /** detected file format label, e.g. PNG / JPG / DNG / PDF */
        public String format;
    }

    private static final int[] SHIFTS = {1, 2, 3, 4, 5, 6};
    private static final int MAX_HEAP_LEVEL = 6;
    private static final long MAX_RAW_BYTES = 1024L * 1024L * 1024L; // 1 GB raw cap
    private static final long MAX_FALLBACK_PIXELS = 16_000_000L;
    private static final int MAX_FALLBACK_DIM = 4096;
    private static final int STRIP_BYTES = 64 * 1024 * 1024;

    private ImageLoader() {
    }

    public static Result load(Context ctx, Uri uri, long fileSize, Callback cb) throws IOException {
        Result r = loadInternal(ctx, uri, fileSize, cb);
        if (r.format == null) {
            r.format = detectFormat(ctx, uri);
        }
        return r;
    }

    private static Result loadInternal(Context ctx, Uri uri, long fileSize, Callback cb)
            throws IOException {
        long started = SystemClock.uptimeMillis();
        if (hasPngSignature(ctx, uri)) {
            PngDecoder.Header h = null;
            try (InputStream in = open(ctx, uri)) {
                h = PngDecoder.readHeader(in);
            } catch (PngDecoder.UnsupportedPngException e) {
                h = null; // 16-bit / interlaced PNG: let the platform decoder try
            }
            if (h != null) {
                cb.onHeader(h.width, h.height);
                Result cached = tryCache(ctx, uri, fileSize, h.width, h.height,
                        h.width, h.height, started);
                if (cached != null) {
                    cb.onProgress(100);
                    return cached;
                }
                try {
                    Result r = loadPng(ctx, uri, fileSize, h, cb, started);
                    cb.onProgress(100);
                    return r;
                } catch (PngDecoder.UnsupportedPngException e) {
                    // rare variant: fall through to the platform decoder
                }
            }
        }
        if (hasPdfSignature(ctx, uri)) {
            return loadPdf(ctx, uri, fileSize, cb, started);
        }
        if (hasIcoSignature(ctx, uri)) {
            return loadIco(ctx, uri, fileSize, cb, started);
        }
        if (isTiffSignature(ctx, uri)) {
            return loadDng(ctx, uri, fileSize, cb, started);
        }
        return loadPlatform(ctx, uri, uri, fileSize, cb, started);
    }

    // ------------------------------------------------------------------ PDF path

    /** Detect a short human readable format label from the file signature / extension. */
    private static String detectFormat(Context ctx, Uri uri) {
        try {
            byte[] head = new byte[12];
            int n = 0;
            try (InputStream in = open(ctx, uri)) {
                while (n < head.length) {
                    int r = in.read(head, n, head.length - n);
                    if (r < 0) {
                        break;
                    }
                    n += r;
                }
            }
            if (n >= 8 && (head[0] & 0xff) == 0x89 && head[1] == 'P' && head[2] == 'N'
                    && head[3] == 'G') {
                return "PNG";
            }
            if (n >= 4 && head[0] == '%' && head[1] == 'P' && head[2] == 'D' && head[3] == 'F') {
                return "PDF";
            }
            if (n >= 4 && head[0] == 0 && head[1] == 0 && head[2] == 1 && head[3] == 0) {
                return "ICO";
            }
            if (n >= 3 && (head[0] & 0xff) == 0xFF && (head[1] & 0xff) == 0xD8) {
                return "JPG";
            }
            if (n >= 12 && head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F'
                    && head[8] == 'W' && head[9] == 'E' && head[10] == 'B' && head[11] == 'P') {
                return "WEBP";
            }
            if (n >= 3 && head[0] == 'G' && head[1] == 'I' && head[2] == 'F') {
                return "GIF";
            }
            if (n >= 2 && head[0] == 'B' && head[1] == 'M') {
                return "BMP";
            }
            if (n >= 4 && ((head[0] == 'I' && head[1] == 'I')
                    || (head[0] == 'M' && head[1] == 'M'))) {
                String ext = extension(ctx, uri);
                return ext != null ? ext : "TIFF";
            }
            if (n >= 12 && head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p') {
                String brand = new String(head, 8, 4, "US-ASCII").trim();
                if (brand.startsWith("avi")) {
                    return "AVIF";
                }
                return "HEIF";
            }
        } catch (Throwable ignored) {
        }
        String ext = extension(ctx, uri);
        return ext != null ? ext : "图片";
    }

    private static String extension(Context ctx, Uri uri) {
        String name = null;
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
            name = new File(uri.getPath()).getName();
        } else {
            android.database.Cursor c = null;
            try {
                c = ctx.getContentResolver().query(uri,
                        new String[]{android.provider.OpenableColumns.DISPLAY_NAME},
                        null, null, null);
                if (c != null && c.moveToFirst()) {
                    int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0 && !c.isNull(idx)) {
                        name = c.getString(idx);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    c.close();
                }
            }
        }
        if (name == null) {
            return null;
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return null;
        }
        String ext = name.substring(dot + 1).toUpperCase(Locale.US);
        if (ext.equals("JPEG")) {
            ext = "JPG";
        } else if (ext.equals("TIF")) {
            ext = "TIFF";
        }
        return ext;
    }

    private static boolean hasPdfSignature(Context ctx, Uri uri) throws IOException {
        byte[] buf = new byte[1024];
        int n = 0;
        try (InputStream in = open(ctx, uri)) {
            while (n < buf.length) {
                int r = in.read(buf, n, buf.length - n);
                if (r < 0) {
                    break;
                }
                n += r;
            }
        }
        for (int i = 0; i + 4 < n; i++) {
            if (buf[i] == '%' && buf[i + 1] == 'P' && buf[i + 2] == 'D' && buf[i + 3] == 'F'
                    && buf[i + 4] == '-') {
                return true;
            }
        }
        return false;
    }

    private static Result loadPdf(Context ctx, Uri uri, long fileSize, Callback cb, long started)
            throws IOException {
        Result cached = tryCacheFromMeta(ctx, uri, fileSize, started);
        if (cached != null) {
            cb.onProgress(100);
            return cached;
        }
        Bitmap page = renderPdfFirstPage(ctx, uri);
        cb.onHeader(page.getWidth(), page.getHeight());
        try {
            return decodeBitmapToCache(ctx, page, 0, uri, fileSize, cb, started);
        } finally {
            page.recycle();
        }
    }

    private static Bitmap renderPdfFirstPage(Context ctx, Uri uri) throws IOException {
        ParcelFileDescriptor pfd = null;
        PdfRenderer renderer = null;
        PdfRenderer.Page page = null;
        try {
            pfd = ctx.getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) {
                throw new IOException("无法打开 PDF 文件");
            }
            renderer = new PdfRenderer(pfd);
            if (renderer.getPageCount() <= 0) {
                throw new IOException("PDF 没有页面");
            }
            page = renderer.openPage(0);
            float pw = page.getWidth();
            float ph = page.getHeight();
            if (pw <= 0 || ph <= 0) {
                throw new IOException("PDF 页面尺寸异常");
            }
            float scale = 3200f / Math.max(pw, ph);
            if (scale > 4f) {
                scale = 4f;
            }
            double cap = Math.sqrt(16_000_000.0 / ((double) pw * ph));
            if (scale > cap) {
                scale = (float) cap;
            }
            if (scale < 0.2f) {
                scale = 0.2f;
            }
            int w = Math.max(1, Math.round(pw * scale));
            int h = Math.max(1, Math.round(ph * scale));
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            return bmp;
        } catch (SecurityException e) {
            throw new IOException("无法读取 PDF（权限不足或文件受保护）");
        } finally {
            if (page != null) {
                page.close();
            }
            if (renderer != null) {
                renderer.close();
            }
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ ICO path

    private static boolean hasIcoSignature(Context ctx, Uri uri) throws IOException {
        byte[] sig = new byte[4];
        int n = 0;
        try (InputStream in = open(ctx, uri)) {
            while (n < sig.length) {
                int r = in.read(sig, n, sig.length - n);
                if (r < 0) {
                    break;
                }
                n += r;
            }
        }
        return n == 4 && sig[0] == 0 && sig[1] == 0 && sig[2] == 1 && sig[3] == 0;
    }

    private static Result loadIco(Context ctx, Uri uri, long fileSize, Callback cb, long started)
            throws IOException {
        Result cached = tryCacheFromMeta(ctx, uri, fileSize, started);
        if (cached != null) {
            cb.onProgress(100);
            return cached;
        }
        byte[] data = readAllBytes(ctx, uri, 64L * 1024L * 1024L);
        Bitmap bmp = IcoDecoder.decode(data);
        if (bmp == null) {
            throw new IOException("无法解析这个 ICO 图标文件");
        }
        cb.onHeader(bmp.getWidth(), bmp.getHeight());
        try {
            return decodeBitmapToCache(ctx, bmp, 0, uri, fileSize, cb, started);
        } finally {
            bmp.recycle();
        }
    }

    private static byte[] readAllBytes(Context ctx, Uri uri, long max) throws IOException {
        try (InputStream in = open(ctx, uri);
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[1 << 16];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > max) {
                    throw new IOException("文件太大");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** Feeds an already decoded bitmap into the pyramid + raw-file cache. */
    private static Result decodeBitmapToCache(Context ctx, Bitmap bmp, int rotation,
                                              Uri cacheKey, long fileSize, Callback cb,
                                              long started) throws IOException {
        final int w = bmp.getWidth();
        final int h = bmp.getHeight();
        File dir = cacheDir(ctx);
        deleteRecursive(dir);
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建缓存目录");
        }
        File rawFile = new File(dir, "raw.rgb");
        File p2File = new File(dir, "p2.jpg");
        File meta = new File(dir, "meta.txt");
        PyramidBuilder builder = null;
        RawWriter raw = null;
        boolean ok = false;
        try {
            builder = new PyramidBuilder(w, h, cb);
            raw = new RawWriter(rawFile);
            int[] pxRow = new int[w];
            byte[] rgbRow = new byte[w * 3];
            int lastPct = -1;
            for (int y = 0; y < h; y++) {
                bmp.getPixels(pxRow, 0, w, 0, y, w, 1);
                toRgbBytes(pxRow, rgbRow, w);
                raw.write(rgbRow, w * 3);
                builder.addRow(y, rgbRow);
                int pct = (int) ((long) (y + 1) * 100L / h);
                if (pct != lastPct) {
                    lastPct = pct;
                    cb.onProgress(pct);
                }
            }
            ok = true;
        } finally {
            if (raw != null) {
                raw.close();
            }
            if (!ok && builder != null) {
                builder.recycle();
            }
        }
        return finish(cacheKey, fileSize, w, h, w, h, rotation, builder, raw,
                dir, rawFile, p2File, meta, started);
    }

    // --------------------------------------------------------------- DNG/TIFF path

    private static Result loadDng(Context ctx, Uri uri, long fileSize,
                                  Callback cb, long started) throws IOException {
        // Fast path: the decoded result for this exact file is still cached.
        Result cached = tryCacheFromMeta(ctx, uri, fileSize, started);
        if (cached != null) {
            cb.onProgress(100);
            return cached;
        }
        File tmp = null;
        File source;
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
            source = new File(uri.getPath());
        } else {
            File base = new File(ctx.getCacheDir(), "bigpng");
            if (!base.exists() && !base.mkdirs()) {
                throw new IOException("无法创建缓存目录");
            }
            tmp = new File(base, "dng_source.tmp");
            copyUriToFile(ctx, uri, tmp);
            source = tmp;
        }
        try {
            File base = new File(ctx.getCacheDir(), "bigpng");
            if (!base.exists() && !base.mkdirs()) {
                throw new IOException("无法创建缓存目录");
            }
            File preview = new File(base, "dng_preview.jpg");
            File extracted = null;
            try {
                extracted = DngExtractor.extractPreviewFromFile(source, preview);
            } catch (IOException ignored) {
                extracted = null;
            }
            if (extracted != null && extracted.length() >= 128) {
                return loadPlatform(ctx, Uri.fromFile(extracted), uri, fileSize, cb, started);
            }
            DngRawDecoder.Info info = DngRawDecoder.readInfo(source);
            if (info != null) {
                cb.onHeader(info.width, info.height);
                return decodeDngRaw(ctx, source, info, uri, fileSize, cb, started);
            }
            TiffDecoder.Info tinfo = TiffDecoder.readInfo(source);
            if (tinfo != null) {
                cb.onHeader(tinfo.width, tinfo.height);
                return decodeTiff(ctx, source, tinfo, uri, fileSize, cb, started);
            }
            throw new IOException("这个 TIFF/DNG 文件没有可用的预览图，图像结构也暂不支持");
        } finally {
            if (tmp != null) {
                tmp.delete();
            }
        }
    }

    private static Result decodeDngRaw(Context ctx, File source,
                                       final DngRawDecoder.Info info, Uri cacheKey,
                                       long fileSize, final Callback cb, long started)
            throws IOException {
        final int w = info.width;
        final int h = info.height;
        File dir = cacheDir(ctx);
        deleteRecursive(dir);
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建缓存目录");
        }
        File rawFile = new File(dir, "raw.rgb");
        File p2File = new File(dir, "p2.jpg");
        File meta = new File(dir, "meta.txt");
        final PyramidBuilder builder = new PyramidBuilder(w, h, cb);
        final RawWriter raw = new RawWriter(rawFile);
        boolean ok = false;
        try {
            boolean decoded = DngRawDecoder.decode(source, new DngRawDecoder.RowSink() {
                @Override
                public void onRgbRow(int y, byte[] rgb, int width) {
                    raw.write(rgb, width * 3);
                    builder.addRow(y, rgb);
                }

                @Override
                public void onProgress(int percent) {
                    cb.onProgress(percent);
                }
            });
            if (!decoded) {
                throw new IOException("无法解码这个 DNG 的 RAW 数据");
            }
            ok = true;
        } finally {
            if (!ok) {
                builder.recycle();
            }
            raw.close();
        }
        return finish(cacheKey, fileSize, w, h, w, h, info.rotation, builder, raw,
                dir, rawFile, p2File, meta, started);
    }

    private static Result decodeTiff(Context ctx, File source,
                                     final TiffDecoder.Info info, Uri cacheKey,
                                     long fileSize, final Callback cb, long started)
            throws IOException {
        final int w = info.width;
        final int h = info.height;
        File dir = cacheDir(ctx);
        deleteRecursive(dir);
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建缓存目录");
        }
        File rawFile = new File(dir, "raw.rgb");
        File p2File = new File(dir, "p2.jpg");
        File meta = new File(dir, "meta.txt");
        final PyramidBuilder builder = new PyramidBuilder(w, h, cb);
        final RawWriter raw = new RawWriter(rawFile);
        boolean ok = false;
        try {
            boolean decoded = TiffDecoder.decode(source, new TiffDecoder.RowSink() {
                @Override
                public void onRgbRow(int y, byte[] rgb, int width) {
                    raw.write(rgb, width * 3);
                    builder.addRow(y, rgb);
                }

                @Override
                public void onProgress(int percent) {
                    cb.onProgress(percent);
                }
            });
            if (!decoded) {
                throw new IOException("无法解码这个 TIFF 图像");
            }
            ok = true;
        } finally {
            if (!ok) {
                builder.recycle();
            }
            raw.close();
        }
        return finish(cacheKey, fileSize, w, h, w, h, info.rotation, builder, raw,
                dir, rawFile, p2File, meta, started);
    }

    private static void copyUriToFile(Context ctx, Uri uri, File dst) throws IOException {
        InputStream raw = ctx.getContentResolver().openInputStream(uri);
        if (raw == null) {
            throw new IOException("无法打开所选文件");
        }
        try (InputStream in = new BufferedInputStream(raw, 1 << 16);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dst), 1 << 16)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
    }

    private static Result tryCacheFromMeta(Context ctx, Uri uri, long fileSize, long started) {
        File dir = cacheDir(ctx);
        File meta = new File(dir, "meta.txt");
        File rawFile = new File(dir, "raw.rgb");
        File p2File = new File(dir, "p2.jpg");
        try {
            String[] lines = readLines(meta);
            if (lines.length < 6
                    || !lines[0].equals(uri.toString())
                    || !lines[1].equals(String.valueOf(fileSize))) {
                return null;
            }
            int origW = Integer.parseInt(lines[2]);
            int origH = Integer.parseInt(lines[3]);
            int decW = Integer.parseInt(lines[4]);
            int decH = Integer.parseInt(lines[5]);
            long expectedRaw = (long) decW * decH * 3L;
            if (!isCacheValid(meta, rawFile, p2File, uri, fileSize,
                    origW, origH, decW, decH, expectedRaw)) {
                return null;
            }
            int rotation = 0;
            if (lines.length >= 7) {
                try {
                    rotation = Integer.parseInt(lines[6]);
                } catch (Exception ignored) {
                }
            }
            return loadFromCache(rawFile, p2File, origW, origH, decW, decH, rotation, started);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ PNG path

    private static Result loadPng(Context ctx, Uri uri, long fileSize, PngDecoder.Header header,
                                  Callback cb, long started) throws IOException {
        final int w = header.width;
        final int h = header.height;
        File dir = cacheDir(ctx);
        deleteRecursive(dir);
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建缓存目录");
        }
        File rawFile = new File(dir, "raw.rgb");
        File p2File = new File(dir, "p2.jpg");
        File meta = new File(dir, "meta.txt");

        final PyramidBuilder builder = new PyramidBuilder(w, h, cb);
        final RawWriter raw = new RawWriter(rawFile);
        boolean ok = false;
        try {
            try (InputStream in = open(ctx, uri)) {
                PngDecoder.decode(in, new PngDecoder.RowSink() {
                    @Override
                    public void onHeader(PngDecoder.Header hd) {
                    }

                    @Override
                    public void onProgress(int done, int total) {
                        cb.onProgress((int) (done * 100L / total));
                    }

                    @Override
                    public void onRgbRow(int y, byte[] rgb, int width) {
                        raw.write(rgb, width * 3);
                        builder.addRow(y, rgb);
                    }
                });
                ok = true;
            }
        } finally {
            if (!ok) {
                builder.recycle();
            }
            raw.close();
        }
        return finish(uri, fileSize, w, h, w, h, 0, builder, raw,
                dir, rawFile, p2File, meta, started);
    }

    // --------------------------------------------------------- platform decoder path

    private static Result loadPlatform(Context ctx, Uri sourceUri, Uri cacheKey, long fileSize,
                                       Callback cb, long started) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = open(ctx, sourceUri)) {
            BitmapFactory.decodeStream(in, null, bounds);
        }
        int origW = bounds.outWidth;
        int origH = bounds.outHeight;
        if (origW <= 0 || origH <= 0) {
            throw new IOException("无法识别这个图片格式，或文件已损坏");
        }
        cb.onHeader(origW, origH);

        long fullRaw = (long) origW * origH * 3L;
        if (fullRaw <= MAX_RAW_BYTES) {
            Result cached = tryCache(ctx, cacheKey, fileSize, origW, origH,
                    origW, origH, started);
            if (cached != null) {
                cb.onProgress(100);
                return cached;
            }
            Result r = tryRegionDecode(ctx, sourceUri, cacheKey, fileSize, origW, origH,
                    cb, started);
            if (r != null) {
                cb.onProgress(100);
                return r;
            }
        }
        Result r = sampledDecode(ctx, sourceUri, cacheKey, fileSize, origW, origH, cb, started);
        cb.onProgress(100);
        return r;
    }

    /**
     * Decode a JPEG/WebP (or platform-supported PNG variant) in horizontal strips at
     * full resolution. Each strip is written to the RGB cache and fed into the pyramid.
     */
    private static Result tryRegionDecode(Context ctx, Uri sourceUri, Uri cacheKey, long fileSize,
                                          int w, int h, Callback cb, long started) {
        BitmapRegionDecoder region = null;
        try (InputStream in = open(ctx, sourceUri)) {
            region = BitmapRegionDecoder.newInstance(in, false);
        } catch (Throwable t) {
            region = null;
        }
        if (region == null) {
            return null;
        }
        File dir = cacheDir(ctx);
        File rawFile = new File(dir, "raw.rgb");
        File p2File = new File(dir, "p2.jpg");
        File meta = new File(dir, "meta.txt");
        PyramidBuilder builder = null;
        RawWriter raw = null;
        try {
            deleteRecursive(dir);
            if (!dir.mkdirs() && !dir.isDirectory()) {
                throw new IOException("无法创建缓存目录");
            }
            builder = new PyramidBuilder(w, h, cb);
            raw = new RawWriter(rawFile);
            BitmapFactory.Options ro = new BitmapFactory.Options();
            ro.inPreferredConfig = Bitmap.Config.ARGB_8888;
            ro.inSampleSize = 1;
            int stripRows = (int) Math.max(1, Math.min((long) h,
                    STRIP_BYTES / ((long) w * 4L)));
            int[] pxRow = new int[w];
            byte[] rgbRow = new byte[w * 3];
            for (int y0 = 0; y0 < h; y0 += stripRows) {
                int y1 = Math.min(h, y0 + stripRows);
                Bitmap strip = region.decodeRegion(new Rect(0, y0, w, y1), ro);
                if (strip == null) {
                    throw new IOException("区域解码失败");
                }
                try {
                    if (strip.getWidth() != w) {
                        throw new IOException("区域解码尺寸异常");
                    }
                    int sh = Math.min(strip.getHeight(), y1 - y0);
                    for (int yy = 0; yy < sh; yy++) {
                        strip.getPixels(pxRow, 0, w, 0, yy, w, 1);
                        int y = y0 + yy;
                        toRgbBytes(pxRow, rgbRow, w);
                        raw.write(rgbRow, w * 3);
                        builder.addRow(y, rgbRow);
                    }
                } finally {
                    strip.recycle();
                }
                cb.onProgress((int) ((long) y1 * 100L / h));
            }
            raw.close();
            return finish(cacheKey, fileSize, w, h, w, h, 0, builder, raw,
                    dir, rawFile, p2File, meta, started);
        } catch (Throwable t) {
            if (builder != null) {
                builder.recycle();
            }
            if (raw != null) {
                raw.close();
            }
            rawFile.delete();
            return null;
        } finally {
            try {
                region.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Whole-image decode with inSampleSize for formats without region decoding. */
    private static Result sampledDecode(Context ctx, Uri sourceUri, Uri cacheKey, long fileSize,
                                        int origW, int origH, Callback cb, long started)
            throws IOException {
        int sample = chooseSample(origW, origH);
        BitmapFactory.Options ob = new BitmapFactory.Options();
        ob.inJustDecodeBounds = true;
        ob.inSampleSize = sample;
        try (InputStream in = open(ctx, sourceUri)) {
            BitmapFactory.decodeStream(in, null, ob);
        }
        int decW = ob.outWidth > 0 ? ob.outWidth : Math.max(1, origW / sample);
        int decH = ob.outHeight > 0 ? ob.outHeight : Math.max(1, origH / sample);

        Result cached = tryCache(ctx, cacheKey, fileSize, origW, origH, decW, decH, started);
        if (cached != null) {
            cb.onProgress(100);
            return cached;
        }

        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp;
        try (InputStream in = open(ctx, sourceUri)) {
            bmp = BitmapFactory.decodeStream(in, null, o);
        }
        if (bmp == null) {
            throw new IOException("系统的图片解码器不支持这种格式");
        }
        int actualW = bmp.getWidth();
        int actualH = bmp.getHeight();
        if (actualW != decW || actualH != decH) {
            decW = actualW;
            decH = actualH;
        }

        File dir = cacheDir(ctx);
        File rawFile = new File(dir, "raw.rgb");
        File p2File = new File(dir, "p2.jpg");
        File meta = new File(dir, "meta.txt");
        deleteRecursive(dir);
        if (!dir.mkdirs() && !dir.isDirectory()) {
            bmp.recycle();
            throw new IOException("无法创建缓存目录");
        }

        PyramidBuilder builder = null;
        RawWriter raw = null;
        boolean ok = false;
        try {
            builder = new PyramidBuilder(decW, decH, cb);
            raw = new RawWriter(rawFile);
            int[] pxRow = new int[decW];
            byte[] rgbRow = new byte[decW * 3];
            int lastPct = -1;
            for (int y = 0; y < decH; y++) {
                bmp.getPixels(pxRow, 0, decW, 0, y, decW, 1);
                toRgbBytes(pxRow, rgbRow, decW);
                raw.write(rgbRow, decW * 3);
                builder.addRow(y, rgbRow);
                int pct = (int) ((long) (y + 1) * 100L / decH);
                if (pct != lastPct) {
                    lastPct = pct;
                    cb.onProgress(pct);
                }
            }
            ok = true;
        } finally {
            bmp.recycle();
            if (raw != null) {
                raw.close();
            }
            if (!ok && builder != null) {
                builder.recycle();
            }
        }
        return finish(cacheKey, fileSize, origW, origH, decW, decH, 0, builder, raw,
                dir, rawFile, p2File, meta, started);
    }

    private static int chooseSample(int w, int h) {
        int sample = 1;
        long pixels = (long) w * h;
        while (sample < 256
                && (pixels / ((long) sample * sample) > MAX_FALLBACK_PIXELS
                || Math.max(w, h) / sample > MAX_FALLBACK_DIM)) {
            sample <<= 1;
        }
        return sample;
    }

    private static int onWhite(int c, int a) {
        return (c * a + 255 * (255 - a) + 127) / 255;
    }

    private static void toRgbBytes(int[] px, byte[] out, int width) {
        int o = 0;
        for (int i = 0; i < width; i++) {
            int c = px[i];
            int a = c >>> 24;
            int r = (c >> 16) & 0xff;
            int g = (c >> 8) & 0xff;
            int b = c & 0xff;
            if (a != 255) {
                r = onWhite(r, a);
                g = onWhite(g, a);
                b = onWhite(b, a);
            }
            out[o++] = (byte) r;
            out[o++] = (byte) g;
            out[o++] = (byte) b;
        }
    }

    // ------------------------------------------------------------------ helpers

    private static boolean hasPngSignature(Context ctx, Uri uri) throws IOException {
        byte[] sig = new byte[8];
        int n = 0;
        try (InputStream in = open(ctx, uri)) {
            while (n < sig.length) {
                int r = in.read(sig, n, sig.length - n);
                if (r < 0) {
                    break;
                }
                n += r;
            }
        }
        return n == 8
                && sig[0] == (byte) 0x89 && sig[1] == 'P' && sig[2] == 'N' && sig[3] == 'G'
                && sig[4] == 0x0d && sig[5] == 0x0a && sig[6] == 0x1a && sig[7] == 0x0a;
    }

    private static boolean isTiffSignature(Context ctx, Uri uri) throws IOException {
        byte[] sig = new byte[4];
        int n = 0;
        try (InputStream in = open(ctx, uri)) {
            while (n < sig.length) {
                int r = in.read(sig, n, sig.length - n);
                if (r < 0) {
                    break;
                }
                n += r;
            }
        }
        if (n < 4) {
            return false;
        }
        boolean le = sig[0] == 'I' && sig[1] == 'I' && sig[2] == 42 && sig[3] == 0;
        boolean be = sig[0] == 'M' && sig[1] == 'M' && sig[2] == 0 && sig[3] == 42;
        return le || be;
    }

    private static InputStream open(Context ctx, Uri uri) throws IOException {
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) {
            throw new IOException("无法打开所选文件");
        }
        return in;
    }

    private static File cacheDir(Context ctx) {
        return new File(new File(ctx.getCacheDir(), "bigpng"), "current");
    }

    private static Result finish(Uri uri, long fileSize, int origW, int origH,
                                 int decW, int decH, int rotation, PyramidBuilder builder,
                                 RawWriter raw,
                                 File dir, File rawFile, File p2File, File meta,
                                 long started) {
        Result r = new Result();
        r.origWidth = origW;
        r.origHeight = origH;
        r.width = decW;
        r.height = decH;
        r.levels = builder.levels;
        r.fromCache = false;
        r.decodeMillis = SystemClock.uptimeMillis() - started;
        r.rotation = rotation;
        long expectedRaw = (long) decW * decH * 3L;
        if (raw.ok && rawFile.length() == expectedRaw) {
            r.rawFile = rawFile;
            try {
                saveCache(dir, p2File, meta, uri, fileSize, origW, origH, decW, decH,
                        rotation,
                        r.levels[0]);
            } catch (Throwable ignored) {
                // cache is optional
            }
        } else {
            rawFile.delete();
            r.rawFile = null;
        }
        return r;
    }

    private static Result tryCache(Context ctx, Uri uri, long fileSize,
                                   int origW, int origH, int decW, int decH, long started) {
        File dir = cacheDir(ctx);
        File meta = new File(dir, "meta.txt");
        File rawFile = new File(dir, "raw.rgb");
        File p2File = new File(dir, "p2.jpg");
        long expectedRaw = (long) decW * decH * 3L;
        if (!isCacheValid(meta, rawFile, p2File, uri, fileSize,
                origW, origH, decW, decH, expectedRaw)) {
            return null;
        }
        int rotation = 0;
        try {
            String[] lines = readLines(meta);
            if (lines.length >= 7) {
                rotation = Integer.parseInt(lines[6]);
            }
        } catch (Throwable ignored) {
        }
        try {
            return loadFromCache(rawFile, p2File, origW, origH, decW, decH, rotation, started);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isCacheValid(File meta, File rawFile, File p2File, Uri uri,
                                        long fileSize, int origW, int origH,
                                        int decW, int decH, long expectedRaw) {
        try {
            if (!rawFile.isFile() || rawFile.length() != expectedRaw) {
                return false;
            }
            if (!p2File.isFile() || p2File.length() < 16) {
                return false;
            }
            if (!meta.isFile()) {
                return false;
            }
            String[] lines = readLines(meta);
            return lines.length >= 6
                    && lines[0].equals(uri.toString())
                    && lines[1].equals(String.valueOf(fileSize))
                    && lines[2].equals(String.valueOf(origW))
                    && lines[3].equals(String.valueOf(origH))
                    && lines[4].equals(String.valueOf(decW))
                    && lines[5].equals(String.valueOf(decH))
                    && lines.length >= 8
                    && "2".equals(lines[7]);
        } catch (Throwable t) {
            return false;
        }
    }

    private static String[] readLines(File f) throws IOException {
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String[] out = new String[8];
            int n = 0;
            while (n < out.length) {
                String line = br.readLine();
                if (line == null) {
                    break;
                }
                out[n++] = line;
            }
            if (n < out.length) {
                String[] copy = new String[n];
                System.arraycopy(out, 0, copy, 0, n);
                return copy;
            }
            return out;
        }
    }

    private static Result loadFromCache(File rawFile, File p2File,
                                        int origW, int origH, int decW, int decH,
                                        int rotation, long started) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap p2 = BitmapFactory.decodeFile(p2File.getAbsolutePath(), opts);
        if (p2 == null) {
            return null;
        }
        int ew = (decW + 1) / 2;
        int eh = (decH + 1) / 2;
        if (p2.getWidth() != ew || p2.getHeight() != eh) {
            return null;
        }
        Bitmap[] levels = new Bitmap[MAX_HEAP_LEVEL];
        levels[0] = p2;
        for (int k = 1; k < MAX_HEAP_LEVEL; k++) {
            int s = 1 << SHIFTS[k];
            int lw = (decW + s - 1) / s;
            int lh = (decH + s - 1) / s;
            levels[k] = Bitmap.createScaledBitmap(levels[k - 1], lw, lh, true);
        }
        Result r = new Result();
        r.origWidth = origW;
        r.origHeight = origH;
        r.width = decW;
        r.height = decH;
        r.levels = levels;
        r.rawFile = rawFile;
        r.fromCache = true;
        r.decodeMillis = SystemClock.uptimeMillis() - started;
        r.rotation = rotation;
        return r;
    }

    private static void saveCache(File dir, File p2File, File meta, Uri uri, long fileSize,
                                  int origW, int origH, int decW, int decH, int rotation,
                                  Bitmap p2)
            throws IOException {
        File tmp = new File(dir, "p2.tmp");
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16)) {
            if (!p2.compress(Bitmap.CompressFormat.JPEG, 88, out)) {
                throw new IOException("JPEG 编码失败");
            }
        }
        if (p2File.exists() && !p2File.delete()) {
            tmp.delete();
            throw new IOException("无法替换缓存");
        }
        if (!tmp.renameTo(p2File)) {
            tmp.delete();
            throw new IOException("无法写入缓存");
        }
        File tmpMeta = new File(dir, "meta.tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmpMeta), "UTF-8")) {
            w.write(uri.toString());
            w.write('\n');
            w.write(String.valueOf(fileSize));
            w.write('\n');
            w.write(String.valueOf(origW));
            w.write('\n');
            w.write(String.valueOf(origH));
            w.write('\n');
            w.write(String.valueOf(decW));
            w.write('\n');
            w.write(String.valueOf(decH));
            w.write('\n');
            w.write(String.valueOf(rotation));
            w.write('\n');
            // 缓存格式版本：RAW 色彩管线升级时递增，旧缓存会自动失效并重新解码
            w.write("2");
            w.write('\n');
        }
        if (meta.exists()) {
            meta.delete();
        }
        if (!tmpMeta.renameTo(meta)) {
            tmpMeta.delete();
            throw new IOException("无法写入缓存元数据");
        }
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

    private static final class RawWriter {
        private OutputStream out;
        boolean ok = true;

        RawWriter(File file) {
            try {
                out = new BufferedOutputStream(new FileOutputStream(file), 1 << 20);
            } catch (IOException e) {
                ok = false;
                out = null;
            }
        }

        void write(byte[] b, int len) {
            if (!ok || out == null) {
                return;
            }
            try {
                out.write(b, 0, len);
            } catch (IOException e) {
                ok = false;
                close();
            }
        }

        void close() {
            if (out != null) {
                try {
                    out.flush();
                    out.close();
                } catch (IOException e) {
                    ok = false;
                }
                out = null;
            }
        }
    }

    private static final class PyramidBuilder {
        final int width;
        final int height;
        final Bitmap[] levels = new Bitmap[MAX_HEAP_LEVEL];
        final int[] levelW = new int[MAX_HEAP_LEVEL];
        final int[][] rowBuf = new int[MAX_HEAP_LEVEL][];

        PyramidBuilder(int width, int height, Callback cb) throws IOException {
            this.width = width;
            this.height = height;
            cb.onProgress(1);
            try {
                for (int k = 0; k < MAX_HEAP_LEVEL; k++) {
                    int s = 1 << SHIFTS[k];
                    int lw = (width + s - 1) / s;
                    int lh = (height + s - 1) / s;
                    levelW[k] = lw;
                    rowBuf[k] = new int[lw];
                    levels[k] = Bitmap.createBitmap(lw, lh, Bitmap.Config.ARGB_8888);
                }
            } catch (OutOfMemoryError e) {
                recycle();
                throw new IOException("内存不足，无法创建缩略图缓存");
            }
        }

        void addRow(int y, byte[] rgb) {
            for (int k = 0; k < MAX_HEAP_LEVEL; k++) {
                int shift = SHIFTS[k];
                int s = 1 << shift;
                if ((y & (s - 1)) != 0) {
                    continue;
                }
                int lw = levelW[k];
                int[] row = rowBuf[k];
                int o = 0;
                int step = 3 * s;
                for (int i = 0; i < lw; i++, o += step) {
                    row[i] = 0xFF000000
                            | ((rgb[o] & 0xff) << 16)
                            | ((rgb[o + 1] & 0xff) << 8)
                            | (rgb[o + 2] & 0xff);
                }
                levels[k].setPixels(row, 0, lw, 0, y >> shift, lw, 1);
            }
        }

        void recycle() {
            for (int k = 0; k < levels.length; k++) {
                levels[k] = null;
            }
        }
    }
}
