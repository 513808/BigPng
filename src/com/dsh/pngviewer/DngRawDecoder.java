package com.dsh.pngviewer;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Lightweight DNG RAW decoder for uncompressed 8/16-bit Bayer CFA images.
 * Pipeline: black level -> linearization -> white balance -> bilinear demosaic
 * -> color matrix -> sRGB gamma. Orientation is reported to the caller; pixels
 * are written in the stored (unrotated) orientation.
 */
public final class DngRawDecoder {
    public interface RowSink {
        void onRgbRow(int y, byte[] rgb, int width);

        void onProgress(int percent);
    }

    public static final class Info {
        public int width;
        public int height;
        public int rotation;
    }

    private static final int TAG_WIDTH = 256;
    private static final int TAG_HEIGHT = 257;
    private static final int TAG_BITS = 258;
    private static final int TAG_COMPRESSION = 259;
    private static final int TAG_PHOTOMETRIC = 262;
    private static final int TAG_STRIP_OFFSETS = 273;
    private static final int TAG_ORIENTATION = 274;
    private static final int TAG_SAMPLES = 277;
    private static final int TAG_ROWS_PER_STRIP = 278;
    private static final int TAG_STRIP_COUNTS = 279;
    private static final int TAG_PLANAR = 284;
    private static final int TAG_CFA_REPEAT = 33421;
    private static final int TAG_CFA_PATTERN = 33422;
    private static final int TAG_CFA_PLANE_COLOR = 50710;
    private static final int TAG_CFA_LAYOUT = 50711;
    private static final int TAG_LINEARIZATION = 50712;
    private static final int TAG_BLACK_REPEAT = 50713;
    private static final int TAG_BLACK_LEVEL = 50714;
    private static final int TAG_WHITE_LEVEL = 50717;
    private static final int TAG_CROP_ORIGIN = 50719;
    private static final int TAG_CROP_SIZE = 50720;
    private static final int TAG_COLOR_MATRIX1 = 50721;
    private static final int TAG_COLOR_MATRIX2 = 50722;
    private static final int TAG_AS_SHOT_NEUTRAL = 50728;
    private static final int TAG_BASELINE_EXPOSURE = 50730;
    private static final int TAG_CALIB_ILLUMINANT1 = 50778;
    private static final int TAG_CALIB_ILLUMINANT2 = 50779;
    private static final int TAG_FORWARD_MATRIX1 = 50964;
    private static final int TAG_FORWARD_MATRIX2 = 50965;

    private static final Set<Integer> WANTED = new HashSet<Integer>(Arrays.asList(
            TAG_WIDTH, TAG_HEIGHT, TAG_BITS, TAG_COMPRESSION, TAG_PHOTOMETRIC,
            TAG_STRIP_OFFSETS, TAG_ORIENTATION, TAG_SAMPLES, TAG_ROWS_PER_STRIP,
            TAG_STRIP_COUNTS, TAG_PLANAR, TAG_CFA_REPEAT, TAG_CFA_PATTERN,
            TAG_CFA_PLANE_COLOR, TAG_CFA_LAYOUT, TAG_LINEARIZATION, TAG_BLACK_REPEAT,
            TAG_BLACK_LEVEL, TAG_WHITE_LEVEL, TAG_CROP_ORIGIN, TAG_CROP_SIZE,
            TAG_COLOR_MATRIX1, TAG_COLOR_MATRIX2, TAG_AS_SHOT_NEUTRAL,
            TAG_BASELINE_EXPOSURE, TAG_CALIB_ILLUMINANT1, TAG_CALIB_ILLUMINANT2,
            TAG_FORWARD_MATRIX1, TAG_FORWARD_MATRIX2));

    /** XYZ (D50) to linear sRGB, Bradford adapted. */
    private static final double[] XYZ_TO_SRGB_D50 = {
            3.1338561, -1.6168667, -0.4906146,
            -0.9787684, 1.9161415, 0.0334540,
            0.0719453, -0.2289914, 1.4052427
    };

    private DngRawDecoder() {
    }

    public static Info readInfo(File file) throws IOException {
        Params p = parse(file);
        if (p == null) {
            return null;
        }
        Info info = new Info();
        info.width = p.outW;
        info.height = p.outH;
        info.rotation = p.rotation;
        return info;
    }

    public static boolean decode(File file, RowSink sink) throws IOException {
        final Params p = parse(file);
        if (p == null) {
            return false;
        }
        final int rw = p.rawW;
        final int rh = p.rawH;
        // Camera-like look: mild contrast+brightness baked into the gamma LUT,
        // saturation applied per pixel. This approximates how phone galleries
        // render RAW (linear RAW otherwise looks flat and desaturated).
        final float contrast = 1.12f;
        final float brightness = 1.06f;
        final float saturation = 1.35f;
        final byte[] gamma = new byte[4096];
        for (int i = 0; i < 4096; i++) {
            double lin = i / 4095.0;
            double s = lin <= 0.0031308 ? 12.92 * lin : 1.055 * Math.pow(lin, 1.0 / 2.4) - 0.055;
            double v0 = s * 255.0;
            double v1 = 127.5 + contrast * (v0 - 127.5);
            v1 *= brightness;
            int v = (int) Math.round(v1);
            gamma[i] = (byte) (v < 0 ? 0 : (v > 255 ? 255 : v));
        }

        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            byte[] rowBuf = new byte[rw * p.bytesPerSample];
            float[] prev = new float[rw];
            float[] cur = new float[rw];
            float[] next = new float[rw];
            int y0 = p.cropY;
            readRow(raf, p, clamp(y0 - 1, 0, rh - 1), prev, rowBuf);
            readRow(raf, p, clamp(y0, 0, rh - 1), cur, rowBuf);
            readRow(raf, p, clamp(y0 + 1, 0, rh - 1), next, rowBuf);

            byte[] rgb = new byte[p.outW * 3];
            float[] m = p.matrix;
            int lastPct = -1;
            for (int y = 0; y < p.outH; y++) {
                int ry = y0 + y;
                int xoff = p.cropX;
                for (int x = 0; x < p.outW; x++) {
                    int rx = xoff + x;
                    int l = rx > 0 ? rx - 1 : rx;
                    int r = rx < rw - 1 ? rx + 1 : rx;
                    int pos = ((ry & 1) << 1) | (rx & 1);
                    int c = p.cfaRgb[pos];
                    float R, G, B;
                    if (c == 0) {
                        R = cur[rx];
                        G = 0.25f * (cur[l] + cur[r] + prev[rx] + next[rx]);
                        B = 0.25f * (prev[l] + prev[r] + next[l] + next[r]);
                    } else if (c == 2) {
                        B = cur[rx];
                        G = 0.25f * (cur[l] + cur[r] + prev[rx] + next[rx]);
                        R = 0.25f * (prev[l] + prev[r] + next[l] + next[r]);
                    } else {
                        G = cur[rx];
                        int hc = p.cfaRgb[((ry & 1) << 1) | ((rx & 1) ^ 1)];
                        if (hc == 0) {
                            R = 0.5f * (cur[l] + cur[r]);
                            B = 0.5f * (prev[rx] + next[rx]);
                        } else {
                            R = 0.5f * (prev[rx] + next[rx]);
                            B = 0.5f * (cur[l] + cur[r]);
                        }
                    }
                    float rr = m[0] * R + m[1] * G + m[2] * B;
                    float gg = m[3] * R + m[4] * G + m[5] * B;
                    float bb = m[6] * R + m[7] * G + m[8] * B;
                    float fr = gamma[lutIndex(rr)] & 0xff;
                    float fg = gamma[lutIndex(gg)] & 0xff;
                    float fb = gamma[lutIndex(bb)] & 0xff;
                    float luma = 0.299f * fr + 0.587f * fg + 0.114f * fb;
                    fr = luma + saturation * (fr - luma);
                    fg = luma + saturation * (fg - luma);
                    fb = luma + saturation * (fb - luma);
                    int o = x * 3;
                    rgb[o] = toByte(fr);
                    rgb[o + 1] = toByte(fg);
                    rgb[o + 2] = toByte(fb);
                }
                sink.onRgbRow(y, rgb, p.outW);
                int pct = (int) ((long) (y + 1) * 100L / p.outH);
                if (pct != lastPct) {
                    lastPct = pct;
                    sink.onProgress(pct);
                }
                if (y + 1 < p.outH) {
                    float[] tmp = prev;
                    prev = cur;
                    cur = next;
                    next = tmp;
                    readRow(raf, p, clamp(y0 + y + 2, 0, rh - 1), next, rowBuf);
                }
            }
        } finally {
            raf.close();
        }
        return true;
    }

    private static int lutIndex(float v) {
        if (v <= 0f) {
            return 0;
        }
        if (v >= 1f) {
            return 4095;
        }
        return (int) (v * 4095f);
    }

    private static byte toByte(float v) {
        int i = (int) (v + 0.5f);
        return (byte) (i < 0 ? 0 : (i > 255 ? 255 : i));
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static void readRow(RandomAccessFile raf, Params p, int rawRow,
                                float[] out, byte[] rowBuf) throws IOException {
        long strip = rawRow / p.rowsPerStrip;
        long rowInStrip = rawRow % p.rowsPerStrip;
        if (strip < 0 || strip >= p.stripOffsets.length) {
            throw new IOException("DNG 条带索引异常");
        }
        long rowBytes = (long) p.rawW * p.bytesPerSample;
        long stripStart = p.stripOffsets[(int) strip];
        long pos = stripStart + rowInStrip * rowBytes;
        long stripEnd = stripStart + p.stripCounts[(int) strip];
        if (pos < 0 || pos + rowBytes > stripEnd) {
            throw new IOException("DNG 条带范围异常");
        }
        raf.seek(pos);
        raf.readFully(rowBuf, 0, (int) rowBytes);
        int k = 0;
        for (int x = 0; x < p.rawW; x++) {
            int raw;
            if (p.bytesPerSample == 2) {
                if (p.littleEndian) {
                    raw = (rowBuf[k] & 0xff) | ((rowBuf[k + 1] & 0xff) << 8);
                } else {
                    raw = ((rowBuf[k] & 0xff) << 8) | (rowBuf[k + 1] & 0xff);
                }
                k += 2;
            } else {
                raw = rowBuf[k++] & 0xff;
            }
            if (p.linTable != null && raw < p.linTable.length) {
                raw = p.linTable[raw];
            }
            int pos2 = ((rawRow & 1) << 1) | (x & 1);
            double denom = p.white - p.black[pos2];
            float v = denom > 0 ? (float) ((raw - p.black[pos2]) / denom) : 0f;
            if (v < 0f) {
                v = 0f;
            } else if (v > 1f) {
                v = 1f;
            }
            int c = p.cfaRgb[pos2];
            out[x] = v * p.gains[c];
        }
    }

    // ------------------------------------------------------------------ parsing

    private static final class Params {
        int rawW;
        int rawH;
        int outW;
        int outH;
        int cropX;
        int cropY;
        int rotation;
        int bytesPerSample;
        long rowsPerStrip;
        boolean littleEndian;
        long[] stripOffsets;
        long[] stripCounts;
        int[] cfaRgb = new int[4];
        double[] black = new double[4];
        double white;
        float[] gains = new float[3];
        float[] matrix = new float[9];
        int[] linTable;
    }

    private static Params parse(File file) throws IOException {
        Tiff t = new Tiff(file);
        try {
            if (t.scalar(TAG_COMPRESSION, 1) != 1) {
                return null;
            }
            if (t.scalar(TAG_PHOTOMETRIC, -1) != 32803) {
                return null;
            }
            if (t.scalar(TAG_SAMPLES, 1) != 1) {
                return null;
            }
            if (t.scalar(TAG_PLANAR, 1) != 1) {
                return null;
            }
            long w = t.scalar(TAG_WIDTH, -1);
            long h = t.scalar(TAG_HEIGHT, -1);
            if (w <= 0 || h <= 0 || w > 60000 || h > 60000) {
                return null;
            }
            long bits = t.scalar(TAG_BITS, 16);
            if (bits != 16 && bits != 8) {
                return null;
            }
            long[] repeat = t.longs(TAG_CFA_REPEAT);
            byte[] pattern = t.bytes(TAG_CFA_PATTERN);
            if (repeat == null || repeat.length < 2 || repeat[0] != 2 || repeat[1] != 2
                    || pattern == null || pattern.length < 4) {
                return null;
            }
            long layout = t.scalar(TAG_CFA_LAYOUT, 1);
            if (layout != 1) {
                return null;
            }
            long[] plane = t.longs(TAG_CFA_PLANE_COLOR);
            Params p = new Params();
            for (int i = 0; i < 4; i++) {
                int idx = pattern[i] & 0xff;
                int color;
                if (plane != null) {
                    if (idx >= plane.length) {
                        return null;
                    }
                    color = (int) plane[idx];
                } else {
                    color = idx;
                }
                if (color < 0 || color > 2) {
                    return null;
                }
                p.cfaRgb[i] = color;
            }
            long[] so = t.longs(TAG_STRIP_OFFSETS);
            long[] sc = t.longs(TAG_STRIP_COUNTS);
            if (so == null || sc == null || so.length == 0 || so.length != sc.length) {
                return null;
            }
            long rps = t.scalar(TAG_ROWS_PER_STRIP, h);
            if (rps <= 0) {
                rps = h;
            }
            long need = (h + rps - 1) / rps;
            if (so.length < need) {
                return null;
            }
            p.rawW = (int) w;
            p.rawH = (int) h;
            p.bytesPerSample = (int) (bits / 8);
            p.rowsPerStrip = rps;
            p.stripOffsets = so;
            p.stripCounts = sc;
            p.littleEndian = t.order == ByteOrder.LITTLE_ENDIAN;

            p.cropX = 0;
            p.cropY = 0;
            p.outW = p.rawW;
            p.outH = p.rawH;
            long[] co = t.longs(TAG_CROP_ORIGIN);
            long[] cs = t.longs(TAG_CROP_SIZE);
            if (co != null && cs != null && co.length >= 2 && cs.length >= 2
                    && co[0] >= 0 && co[1] >= 0 && cs[0] > 0 && cs[1] > 0
                    && co[0] + cs[0] <= w && co[1] + cs[1] <= h) {
                p.cropX = (int) co[0];
                p.cropY = (int) co[1];
                p.outW = (int) cs[0];
                p.outH = (int) cs[1];
            }

            long[] lin = t.longs(TAG_LINEARIZATION);
            if (lin != null && lin.length > 1) {
                p.linTable = new int[lin.length];
                for (int i = 0; i < lin.length; i++) {
                    p.linTable[i] = (int) lin[i];
                }
            }

            double[] whiteArr = t.rationals(TAG_WHITE_LEVEL);
            p.white = (whiteArr != null && whiteArr.length > 0 && whiteArr[0] > 0)
                    ? whiteArr[0] : ((1L << bits) - 1);
            double[] blackVals = t.rationals(TAG_BLACK_LEVEL);
            for (int i = 0; i < 4; i++) {
                p.black[i] = (blackVals != null && blackVals.length > 0) ? blackVals[0] : 0;
            }
            if (blackVals != null && blackVals.length > 1) {
                long[] br = t.longs(TAG_BLACK_REPEAT);
                long brx = (br != null && br.length >= 2 && br[0] > 0) ? br[0] : 1;
                long bry = (br != null && br.length >= 2 && br[1] > 0) ? br[1] : 1;
                for (int pos = 0; pos < 4; pos++) {
                    int row = (pos >> 1) % (int) bry;
                    int col = (pos & 1) % (int) brx;
                    int idx = row * (int) brx + col;
                    if (idx < blackVals.length) {
                        p.black[pos] = blackVals[idx];
                    }
                }
            }
            if (p.white <= 0) {
                return null;
            }

            for (int i = 0; i < 3; i++) {
                p.gains[i] = 1f;
            }
            double[] neutral = t.rationals(TAG_AS_SHOT_NEUTRAL);
            if (neutral != null && neutral.length >= 3
                    && neutral[0] > 0 && neutral[1] > 0 && neutral[2] > 0) {
                p.gains[0] = (float) (1.0 / neutral[0]);
                p.gains[1] = (float) (1.0 / neutral[1]);
                p.gains[2] = (float) (1.0 / neutral[2]);
            }
            double[] be = t.rationals(TAG_BASELINE_EXPOSURE);
            if (be != null && be.length >= 1 && be[0] > -4 && be[0] < 4) {
                float f = (float) Math.pow(2.0, be[0]);
                p.gains[0] *= f;
                p.gains[1] *= f;
                p.gains[2] *= f;
            }

            double[] cam = chooseCameraMatrix(t, neutral);
            if (cam == null || cam.length != 9) {
                return null;
            }
            p.matrix = multiply3x3(XYZ_TO_SRGB_D50, cam);

            int orientation = (int) t.scalar(TAG_ORIENTATION, 1);
            if (orientation == 6) {
                p.rotation = 90;
            } else if (orientation == 8) {
                p.rotation = 270;
            } else if (orientation == 3) {
                p.rotation = 180;
            } else {
                p.rotation = 0;
            }
            return p;
        } finally {
            t.close();
        }
    }

    private static float[] multiply3x3(double[] a, double[] b) {
        float[] out = new float[9];
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                double s = 0;
                for (int k = 0; k < 3; k++) {
                    s += a[r * 3 + k] * b[k * 3 + c];
                }
                out[r * 3 + c] = (float) s;
            }
        }
        return out;
    }

    /**
     * Pick the camera RGB -> XYZ matrix. When both calibration illuminants and
     * their matrices are present, blend ForwardMatrix1/2 by the AsShotNeutral
     * position (interpolated in reciprocal-neutral space) instead of always
     * using the first matrix, which shifts colours under non-daylight light.
     */
    private static double[] chooseCameraMatrix(Tiff t, double[] neutral) {
        double[] fm1 = t.rationals(TAG_FORWARD_MATRIX1);
        double[] fm2 = t.rationals(TAG_FORWARD_MATRIX2);
        double[] cm1 = t.rationals(TAG_COLOR_MATRIX1);
        double[] cm2 = t.rationals(TAG_COLOR_MATRIX2);
        double[] chosen = (fm1 != null && fm1.length == 9) ? fm1 : null;
        if (fm1 != null && fm1.length == 9 && fm2 != null && fm2.length == 9
                && cm1 != null && cm1.length == 9 && cm2 != null && cm2.length == 9
                && neutral != null && neutral.length >= 3
                && neutral[0] > 0 && neutral[1] > 0 && neutral[2] > 0) {
            double[] w1 = illuminantWhite((int) t.scalar(TAG_CALIB_ILLUMINANT1, -1));
            double[] w2 = illuminantWhite((int) t.scalar(TAG_CALIB_ILLUMINANT2, -1));
            if (w1 != null && w2 != null) {
                double[] invCm1 = invert3x3(cm1);
                double[] invCm2 = invert3x3(cm2);
                if (invCm1 != null && invCm2 != null) {
                    double[] n1 = multiplyMatVec(invCm1, w1);
                    double[] n2 = multiplyMatVec(invCm2, w2);
                    if (n1 != null && n2 != null
                            && n1[0] > 0 && n1[1] > 0 && n1[2] > 0
                            && n2[0] > 0 && n2[1] > 0 && n2[2] > 0) {
                        double[] invAs = {1.0 / neutral[0], 1.0 / neutral[1], 1.0 / neutral[2]};
                        double[] invN1 = {1.0 / n1[0], 1.0 / n1[1], 1.0 / n1[2]};
                        double[] invN2 = {1.0 / n2[0], 1.0 / n2[1], 1.0 / n2[2]};
                        double num = 0;
                        double den = 0;
                        for (int k = 0; k < 3; k++) {
                            double d = invN2[k] - invN1[k];
                            num += (invAs[k] - invN1[k]) * d;
                            den += d * d;
                        }
                        if (den > 1e-12) {
                            double w = num / den;
                            if (w < 0) {
                                w = 0;
                            } else if (w > 1) {
                                w = 1;
                            }
                            chosen = new double[9];
                            for (int i = 0; i < 9; i++) {
                                chosen[i] = fm1[i] * (1.0 - w) + fm2[i] * w;
                            }
                        }
                    }
                }
            }
        }
        if (chosen == null) {
            chosen = t.rationals(TAG_COLOR_MATRIX1);
        }
        return chosen;
    }

    private static double[] illuminantWhite(int code) {
        switch (code) {
            case 17: // Standard Light A
            case 3:  // Tungsten
                return new double[]{1.09850, 1.0, 0.35585};
            case 21: // D65
            case 1:  // Daylight
            case 4:  // Flash
            case 6:  // Cloudy
            case 7:  // Shade
                return new double[]{0.95047, 1.0, 1.08883};
            case 20: // D55
            case 5:  // Fine weather
                return new double[]{0.95682, 1.0, 0.92149};
            case 22: // D75
                return new double[]{0.94972, 1.0, 1.22638};
            case 23: // D50
                return new double[]{0.96422, 1.0, 0.82521};
            default:
                return null;
        }
    }

    private static double[] multiplyMatVec(double[] m, double[] v) {
        double[] out = new double[3];
        for (int r = 0; r < 3; r++) {
            out[r] = m[r * 3] * v[0] + m[r * 3 + 1] * v[1] + m[r * 3 + 2] * v[2];
        }
        return out;
    }

    private static double[] invert3x3(double[] m) {
        double a = m[0];
        double b = m[1];
        double c = m[2];
        double d = m[3];
        double e = m[4];
        double f = m[5];
        double g = m[6];
        double h = m[7];
        double i = m[8];
        double det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
        if (Math.abs(det) < 1e-12) {
            return null;
        }
        double[] inv = new double[9];
        inv[0] = (e * i - f * h) / det;
        inv[1] = (c * h - b * i) / det;
        inv[2] = (b * f - c * e) / det;
        inv[3] = (f * g - d * i) / det;
        inv[4] = (a * i - c * g) / det;
        inv[5] = (c * d - a * f) / det;
        inv[6] = (d * h - e * g) / det;
        inv[7] = (b * g - a * h) / det;
        inv[8] = (a * e - b * d) / det;
        return inv;
    }

    private static int typeSize(int type) {
        switch (type) {
            case 1:
            case 2:
            case 6:
            case 7:
                return 1;
            case 3:
            case 8:
                return 2;
            case 5:
            case 10:
                return 8;
            default:
                return 4;
        }
    }

    private static final class Entry {
        final int type;
        final long count;
        final byte[] data;

        Entry(int type, long count, byte[] data) {
            this.type = type;
            this.count = count;
            this.data = data;
        }
    }

    private static final class Tiff {
        final RandomAccessFile raf;
        final ByteOrder order;
        final Map<Integer, Entry> entries = new HashMap<Integer, Entry>();

        Tiff(File file) throws IOException {
            raf = new RandomAccessFile(file, "r");
            long len = raf.length();
            if (len < 8) {
                throw new IOException("文件太小");
            }
            byte[] head = new byte[8];
            raf.seek(0);
            raf.readFully(head);
            if (head[0] == 'I' && head[1] == 'I') {
                order = ByteOrder.LITTLE_ENDIAN;
            } else if (head[0] == 'M' && head[1] == 'M') {
                order = ByteOrder.BIG_ENDIAN;
            } else {
                throw new IOException("不是 TIFF/DNG 文件");
            }
            if (num(head, 2, 2) != 42) {
                throw new IOException("不支持的 TIFF 版本");
            }
            readIfd(num(head, 4, 4), len);
        }

        void close() {
            try {
                raf.close();
            } catch (IOException ignored) {
            }
        }

        void readIfd(long ifd, long len) throws IOException {
            if (ifd <= 0 || ifd + 2 > len) {
                return;
            }
            raf.seek(ifd);
            byte[] cnt = new byte[2];
            raf.readFully(cnt);
            int n = (int) num(cnt, 0, 2);
            if (n <= 0 || n > 4096) {
                return;
            }
            byte[] all = new byte[n * 12];
            raf.seek(ifd + 2);
            raf.readFully(all);
            for (int i = 0; i < n; i++) {
                int p = i * 12;
                int tag = (int) num(all, p, 2);
                if (!WANTED.contains(tag)) {
                    continue;
                }
                int type = (int) num(all, p + 2, 2);
                long count = num(all, p + 4, 4);
                int es = typeSize(type);
                long bytes = es * count;
                if (count <= 0 || bytes > (1L << 22)) {
                    continue;
                }
                byte[] data;
                if (bytes <= 4) {
                    data = new byte[(int) bytes];
                    System.arraycopy(all, p + 8, data, 0, (int) bytes);
                } else {
                    long vo = num(all, p + 8, 4);
                    if (vo <= 0 || vo + bytes > len) {
                        continue;
                    }
                    data = new byte[(int) bytes];
                    raf.seek(vo);
                    raf.readFully(data);
                }
                entries.put(tag, new Entry(type, count, data));
            }
        }

        long[] longs(int tag) {
            Entry e = entries.get(tag);
            if (e == null) {
                return null;
            }
            int n = (int) e.count;
            int es = typeSize(e.type);
            long[] out = new long[n];
            for (int i = 0; i < n; i++) {
                out[i] = num(e.data, i * es, es);
            }
            return out;
        }

        long scalar(int tag, long def) {
            long[] v = longs(tag);
            return (v == null || v.length == 0) ? def : v[0];
        }

        byte[] bytes(int tag) {
            Entry e = entries.get(tag);
            return e == null ? null : e.data;
        }

        double[] rationals(int tag) {
            Entry e = entries.get(tag);
            if (e == null) {
                return null;
            }
            int n = (int) e.count;
            double[] out = new double[n];
            if (e.type == 5 || e.type == 10) {
                for (int i = 0; i < n; i++) {
                    int p = i * 8;
                    long numerator;
                    if (e.type == 10) {
                        numerator = (int) num(e.data, p, 4);
                    } else {
                        numerator = num(e.data, p, 4);
                    }
                    long den = num(e.data, p + 4, 4);
                    out[i] = den == 0 ? 0 : (double) numerator / den;
                }
            } else {
                int es = typeSize(e.type);
                for (int i = 0; i < n; i++) {
                    out[i] = (double) num(e.data, i * es, es);
                }
            }
            return out;
        }

        long num(byte[] b, int off, int len) {
            long v = 0;
            if (order == ByteOrder.LITTLE_ENDIAN) {
                for (int i = len - 1; i >= 0; i--) {
                    v = (v << 8) | (b[off + i] & 0xffL);
                }
            } else {
                for (int i = 0; i < len; i++) {
                    v = (v << 8) | (b[off + i] & 0xffL);
                }
            }
            return v;
        }
    }
}
