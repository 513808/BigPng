package com.dsh.pngviewer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Baseline TIFF decoder: strips only, single IFD, 8/16-bit RGB/RGBA/gray,
 * palette and 1/4-bit bilevel/gray. Compression: none, LZW, Deflate, PackBits.
 * Tiled TIFF, JPEG-in-TIFF (handled through preview extraction) and CCITT fax
 * compression are not supported.
 */
public final class TiffDecoder {
    public interface RowSink {
        void onRgbRow(int y, byte[] rgb, int width);

        void onProgress(int percent);
    }

    public static final class Info {
        public int width;
        public int height;
        public int rotation;
    }

    private static final int T_WIDTH = 256;
    private static final int T_HEIGHT = 257;
    private static final int T_BITS = 258;
    private static final int T_COMPRESSION = 259;
    private static final int T_PHOTOMETRIC = 262;
    private static final int T_STRIP_OFFSETS = 273;
    private static final int T_ORIENTATION = 274;
    private static final int T_SAMPLES = 277;
    private static final int T_ROWS_PER_STRIP = 278;
    private static final int T_STRIP_COUNTS = 279;
    private static final int T_PLANAR = 284;
    private static final int T_PREDICTOR = 317;
    private static final int T_COLORMAP = 320;
    private static final int T_EXTRA_SAMPLES = 338;

    private static final Set<Integer> WANTED = new HashSet<Integer>(Arrays.asList(
            T_WIDTH, T_HEIGHT, T_BITS, T_COMPRESSION, T_PHOTOMETRIC, T_STRIP_OFFSETS,
            T_ORIENTATION, T_SAMPLES, T_ROWS_PER_STRIP, T_STRIP_COUNTS, T_PLANAR,
            T_PREDICTOR, T_COLORMAP, T_EXTRA_SAMPLES));

    private TiffDecoder() {
    }

    public static Info readInfo(File file) throws IOException {
        Params p = parse(file);
        if (p == null) {
            return null;
        }
        Info i = new Info();
        i.width = p.width;
        i.height = p.height;
        i.rotation = p.rotation;
        return i;
    }

    public static boolean decode(File file, RowSink sink) throws IOException {
        final Params p = parse(file);
        if (p == null) {
            return false;
        }
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            byte[] rgb = new byte[p.width * 3];
            long stripsNeeded = (p.height + p.rowsPerStrip - 1) / p.rowsPerStrip;
            int lastPct = -1;
            for (int strip = 0; strip < stripsNeeded; strip++) {
                int firstRow = (int) (strip * p.rowsPerStrip);
                int rowsInStrip = (int) Math.min(p.rowsPerStrip, (long) p.height - firstRow);
                long rawSizeL = (long) p.rowBytes * rowsInStrip;
                if (rawSizeL > 256L * 1024L * 1024L) {
                    throw new IOException("TIFF 条带过大，无法解码");
                }
                int rawSize = (int) rawSizeL;
                byte[] data = readStrip(raf, p, strip, rawSize);
                if (data.length < rawSize) {
                    throw new IOException("TIFF 条带数据不完整");
                }
                if (p.predictor == 2) {
                    applyPredictor(data, p, rowsInStrip);
                }
                for (int r = 0; r < rowsInStrip; r++) {
                    int y = firstRow + r;
                    convertRow(data, r * p.rowBytes, rgb, p);
                    sink.onRgbRow(y, rgb, p.width);
                    int pct = (int) ((long) (y + 1) * 100L / p.height);
                    if (pct != lastPct) {
                        lastPct = pct;
                        sink.onProgress(pct);
                    }
                }
            }
        } finally {
            raf.close();
        }
        return true;
    }

    private static byte[] readStrip(RandomAccessFile raf, Params p, int strip, int expected)
            throws IOException {
        long off = p.stripOffsets[strip];
        long cntL = p.stripCounts[strip];
        if (off <= 0 || cntL <= 0 || cntL > 512L * 1024L * 1024L || off + cntL > raf.length()) {
            throw new IOException("TIFF 条带范围异常");
        }
        byte[] comp = new byte[(int) cntL];
        raf.seek(off);
        raf.readFully(comp);
        switch (p.compression) {
            case 1:
                return comp;
            case 5:
                return lzwDecode(comp, expected);
            case 8:
            case 32946:
                try {
                    return inflate(comp, expected, false);
                } catch (IOException e) {
                    return inflate(comp, expected, true);
                }
            case 32773:
                return packBits(comp, expected);
            default:
                throw new IOException("不支持的 TIFF 压缩方式: " + p.compression);
        }
    }

    private static void applyPredictor(byte[] data, Params p, int rows) {
        int spp = p.samples;
        int w = p.width;
        if (p.bits == 8) {
            for (int r = 0; r < rows; r++) {
                int base = r * p.rowBytes;
                for (int i = spp; i < p.rowBytes; i++) {
                    data[base + i] = (byte) (data[base + i] + data[base + i - spp]);
                }
            }
        } else if (p.bits == 16) {
            int count = w * spp;
            for (int r = 0; r < rows; r++) {
                int base = r * p.rowBytes;
                for (int k = spp; k < count; k++) {
                    int v = (read16(data, base + k * 2, p.littleEndian)
                            + read16(data, base + (k - spp) * 2, p.littleEndian)) & 0xFFFF;
                    write16(data, base + k * 2, v, p.littleEndian);
                }
            }
        }
    }

    private static int read16(byte[] b, int o, boolean le) {
        if (le) {
            return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
        }
        return ((b[o] & 0xff) << 8) | (b[o + 1] & 0xff);
    }

    private static void write16(byte[] b, int o, int v, boolean le) {
        if (le) {
            b[o] = (byte) v;
            b[o + 1] = (byte) (v >> 8);
        } else {
            b[o] = (byte) (v >> 8);
            b[o + 1] = (byte) v;
        }
    }

    private static int comp(int c, int a, boolean premul) {
        if (premul) {
            return c + (255 * (255 - a) + 127) / 255;
        }
        return (c * a + 255 * (255 - a) + 127) / 255;
    }

    private static void convertRow(byte[] data, int rs, byte[] rgb, Params p) {
        int w = p.width;
        int bits = p.bits;
        int spp = p.samples;
        int photo = p.photo;
        int o = 0;
        if (bits == 8) {
            if (photo == 3) {
                int[] cm = p.colorMap;
                int n = 256;
                for (int x = 0; x < w; x++) {
                    int idx = data[rs + x] & 0xff;
                    rgb[o++] = (byte) (cm[idx] >> 8);
                    rgb[o++] = (byte) (cm[n + idx] >> 8);
                    rgb[o++] = (byte) (cm[2 * n + idx] >> 8);
                }
            } else if (photo == 2) {
                boolean alpha = spp == 4;
                for (int x = 0; x < w; x++) {
                    int q = rs + x * spp;
                    int r = data[q] & 0xff;
                    int g = data[q + 1] & 0xff;
                    int b = data[q + 2] & 0xff;
                    if (alpha) {
                        int a = data[q + 3] & 0xff;
                        r = comp(r, a, p.premul);
                        g = comp(g, a, p.premul);
                        b = comp(b, a, p.premul);
                    }
                    rgb[o++] = (byte) r;
                    rgb[o++] = (byte) g;
                    rgb[o++] = (byte) b;
                }
            } else {
                boolean alpha = spp == 2;
                for (int x = 0; x < w; x++) {
                    int q = rs + x * spp;
                    int g = data[q] & 0xff;
                    if (photo == 0) {
                        g = 255 - g;
                    }
                    if (alpha) {
                        g = comp(g, data[q + 1] & 0xff, p.premul);
                    }
                    rgb[o++] = (byte) g;
                    rgb[o++] = (byte) g;
                    rgb[o++] = (byte) g;
                }
            }
        } else if (bits == 16) {
            if (photo == 2) {
                boolean alpha = spp == 4;
                for (int x = 0; x < w; x++) {
                    int q = rs + x * spp * 2;
                    int r = read16(data, q, p.littleEndian) >> 8;
                    int g = read16(data, q + 2, p.littleEndian) >> 8;
                    int b = read16(data, q + 4, p.littleEndian) >> 8;
                    if (alpha) {
                        int a = read16(data, q + 6, p.littleEndian) >> 8;
                        r = comp(r, a, p.premul);
                        g = comp(g, a, p.premul);
                        b = comp(b, a, p.premul);
                    }
                    rgb[o++] = (byte) r;
                    rgb[o++] = (byte) g;
                    rgb[o++] = (byte) b;
                }
            } else {
                boolean alpha = spp == 2;
                for (int x = 0; x < w; x++) {
                    int q = rs + x * spp * 2;
                    int g = read16(data, q, p.littleEndian) >> 8;
                    if (photo == 0) {
                        g = 255 - g;
                    }
                    if (alpha) {
                        g = comp(g, read16(data, q + 2, p.littleEndian) >> 8, p.premul);
                    }
                    rgb[o++] = (byte) g;
                    rgb[o++] = (byte) g;
                    rgb[o++] = (byte) g;
                }
            }
        } else if (bits == 1) {
            if (photo == 3) {
                int[] cm = p.colorMap;
                for (int x = 0; x < w; x++) {
                    int idx = (data[rs + (x >> 3)] >> (7 - (x & 7))) & 1;
                    rgb[o++] = (byte) (cm[idx] >> 8);
                    rgb[o++] = (byte) (cm[2 + idx] >> 8);
                    rgb[o++] = (byte) (cm[4 + idx] >> 8);
                }
            } else {
                for (int x = 0; x < w; x++) {
                    int bit = (data[rs + (x >> 3)] >> (7 - (x & 7))) & 1;
                    int v = photo == 0 ? (1 - bit) * 255 : bit * 255;
                    rgb[o++] = (byte) v;
                    rgb[o++] = (byte) v;
                    rgb[o++] = (byte) v;
                }
            }
        } else { // 4-bit gray or palette
            if (photo == 3) {
                int[] cm = p.colorMap;
                for (int x = 0; x < w; x++) {
                    int b = data[rs + (x >> 1)] & 0xff;
                    int idx = (x & 1) == 0 ? (b >> 4) : (b & 15);
                    rgb[o++] = (byte) (cm[idx] >> 8);
                    rgb[o++] = (byte) (cm[16 + idx] >> 8);
                    rgb[o++] = (byte) (cm[32 + idx] >> 8);
                }
            } else {
                for (int x = 0; x < w; x++) {
                    int b = data[rs + (x >> 1)] & 0xff;
                    int v = (x & 1) == 0 ? (b >> 4) : (b & 15);
                    v *= 17;
                    if (photo == 0) {
                        v = 255 - v;
                    }
                    rgb[o++] = (byte) v;
                    rgb[o++] = (byte) v;
                    rgb[o++] = (byte) v;
                }
            }
        }
    }

    // ------------------------------------------------------------- decompressors

    private static int readBits(byte[] data, int bitPos, int count) {
        long v = 0;
        for (int i = 0; i < count; i++) {
            int p = bitPos + i;
            if ((p >> 3) >= data.length) {
                return -1;
            }
            v = (v << 1) | ((data[p >> 3] >> (7 - (p & 7))) & 1);
        }
        return (int) v;
    }

    private static byte[] lzwDecode(byte[] input, int expected) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(
                expected > 0 && expected < (1 << 28) ? expected : 1 << 16);
        int[] prefix = new int[4096];
        byte[] suffix = new byte[4096];
        byte[] stack = new byte[4096];
        for (int i = 0; i < 256; i++) {
            prefix[i] = -1;
            suffix[i] = (byte) i;
        }
        int next = 258;
        int bits = 9;
        int bitPos = 0;
        int prev = -1;
        while (true) {
            int code = readBits(input, bitPos, bits);
            if (code < 0) {
                break;
            }
            bitPos += bits;
            if (code == 256) {
                next = 258;
                bits = 9;
                prev = -1;
                continue;
            }
            if (code == 257) {
                break;
            }
            int sp = 0;
            int cur = code;
            if (cur >= next) {
                if (cur > next || prev < 0) {
                    break;
                }
                int c = prev;
                while (prefix[c] >= 0) {
                    c = prefix[c];
                }
                stack[sp++] = suffix[c];
                cur = prev;
            }
            while (cur >= 0 && sp < stack.length) {
                stack[sp++] = suffix[cur];
                cur = prefix[cur];
            }
            int first = sp > 0 ? (stack[sp - 1] & 0xff) : 0;
            for (int i = sp - 1; i >= 0; i--) {
                out.write(stack[i]);
            }
            if (prev >= 0 && next < 4096) {
                prefix[next] = prev;
                suffix[next] = (byte) first;
                next++;
                if (next == (1 << bits) - 1 && bits < 12) {
                    bits++;
                }
            }
            prev = code;
        }
        byte[] result = out.toByteArray();
        if (expected > 0 && result.length > expected) {
            byte[] trimmed = new byte[expected];
            System.arraycopy(result, 0, trimmed, 0, expected);
            return trimmed;
        }
        return result;
    }

    private static byte[] inflate(byte[] input, int expected, boolean raw) throws IOException {
        Inflater inf = new Inflater(raw);
        inf.setInput(input);
        byte[] out = new byte[Math.max(expected > 0 ? expected : 0, 1024) + 64];
        int total = 0;
        try {
            while (!inf.finished()) {
                if (total == out.length) {
                    if (expected > 0 && total >= expected) {
                        break;
                    }
                    byte[] nb = new byte[out.length * 2];
                    System.arraycopy(out, 0, nb, 0, total);
                    out = nb;
                }
                int n = inf.inflate(out, total, out.length - total);
                total += n;
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) {
                        break;
                    }
                }
            }
        } catch (DataFormatException e) {
            throw new IOException("Deflate 数据损坏");
        } finally {
            inf.end();
        }
        byte[] result = new byte[total];
        System.arraycopy(out, 0, result, 0, total);
        return result;
    }

    private static byte[] packBits(byte[] in, int expected) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(expected > 0 ? expected : 1024);
        int i = 0;
        while (i < in.length && (expected <= 0 || out.size() < expected)) {
            int n = in[i++];
            if (n >= 0) {
                int cnt = n + 1;
                for (int k = 0; k < cnt && i < in.length; k++) {
                    out.write(in[i++]);
                }
            } else if (n != -128) {
                int cnt = 1 - n;
                if (i >= in.length) {
                    break;
                }
                int b = in[i++];
                for (int k = 0; k < cnt; k++) {
                    out.write(b);
                }
            }
        }
        byte[] result = out.toByteArray();
        if (expected > 0 && result.length > expected) {
            byte[] trimmed = new byte[expected];
            System.arraycopy(result, 0, trimmed, 0, expected);
            return trimmed;
        }
        return result;
    }

    // ------------------------------------------------------------------ parsing

    private static final class Params {
        int width;
        int height;
        int rotation;
        int bits;
        int samples;
        int photo;
        int compression;
        int predictor;
        int rowBytes;
        int rowsPerStrip; // clamped to height
        boolean littleEndian;
        boolean premul;
        long[] stripOffsets;
        long[] stripCounts;
        int[] colorMap;
    }

    private static Params parse(File file) throws IOException {
        Tiff t = new Tiff(file);
        try {
            int compression = (int) t.scalar(T_COMPRESSION, 1);
            if (compression != 1 && compression != 5 && compression != 8
                    && compression != 32946 && compression != 32773) {
                return null;
            }
            long w = t.scalar(T_WIDTH, -1);
            long h = t.scalar(T_HEIGHT, -1);
            if (w <= 0 || h <= 0 || w > 60000 || h > 60000) {
                return null;
            }
            long[] bitsArr = t.longs(T_BITS);
            if (bitsArr == null || bitsArr.length == 0) {
                return null;
            }
            int bits = (int) bitsArr[0];
            for (long b : bitsArr) {
                if (b != bits) {
                    return null;
                }
            }
            if (bits != 1 && bits != 4 && bits != 8 && bits != 16) {
                return null;
            }
            int samples = (int) t.scalar(T_SAMPLES, 1);
            if (samples < 1 || samples > 4) {
                return null;
            }
            int photo = (int) t.scalar(T_PHOTOMETRIC, -1);
            if (photo != 0 && photo != 1 && photo != 2 && photo != 3) {
                return null;
            }
            if (photo == 2) {
                if (samples != 3 && samples != 4) {
                    return null;
                }
                if (bits != 8 && bits != 16) {
                    return null;
                }
            } else if (photo == 3) {
                if (samples != 1) {
                    return null;
                }
            } else {
                if (samples > 2) {
                    return null;
                }
                if (bits != 8 && bits != 16 && samples == 2) {
                    return null;
                }
            }
            if (bits < 8 && samples != 1) {
                return null;
            }
            if ((int) t.scalar(T_PLANAR, 1) != 1) {
                return null;
            }
            int predictor = (int) t.scalar(T_PREDICTOR, 1);
            if (predictor != 1 && predictor != 2) {
                return null;
            }
            if (predictor == 2 && bits != 8 && bits != 16) {
                return null;
            }
            long[] so = t.longs(T_STRIP_OFFSETS);
            long[] sc = t.longs(T_STRIP_COUNTS);
            if (so == null || sc == null || so.length == 0 || so.length != sc.length) {
                return null;
            }
            long rps = t.scalar(T_ROWS_PER_STRIP, h);
            if (rps <= 0) {
                rps = h;
            }
            if (rps > h) {
                rps = h;
            }
            long need = (h + rps - 1) / rps;
            if (so.length < need) {
                return null;
            }
            long rowBytesL = (w * samples * bits + 7) / 8;
            if (rowBytesL <= 0 || rowBytesL > Integer.MAX_VALUE) {
                return null;
            }
            Params p = new Params();
            p.width = (int) w;
            p.height = (int) h;
            p.bits = bits;
            p.samples = samples;
            p.photo = photo;
            p.compression = compression;
            p.predictor = predictor;
            p.rowBytes = (int) rowBytesL;
            p.rowsPerStrip = (int) rps;
            p.stripOffsets = so;
            p.stripCounts = sc;
            p.littleEndian = t.order == ByteOrder.LITTLE_ENDIAN;

            long[] extra = t.longs(T_EXTRA_SAMPLES);
            p.premul = extra != null && extra.length > 0 && extra[0] == 1;

            if (photo == 3) {
                long[] cm = t.longs(T_COLORMAP);
                int n = 1 << bits;
                if (cm == null || cm.length < 3 * n) {
                    return null;
                }
                p.colorMap = new int[3 * n];
                for (int i = 0; i < 3 * n; i++) {
                    p.colorMap[i] = (int) cm[i];
                }
            }

            int orientation = (int) t.scalar(T_ORIENTATION, 1);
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
                throw new IOException("不是 TIFF 文件");
            }
            if (num(head, 2, 2) != 42) {
                throw new IOException("不支持的 TIFF 版本");
            }
            long ifd = num(head, 4, 4);
            if (ifd <= 0 || ifd + 2 > len) {
                throw new IOException("TIFF 目录损坏");
            }
            raf.seek(ifd);
            byte[] cnt = new byte[2];
            raf.readFully(cnt);
            int n = (int) num(cnt, 0, 2);
            if (n <= 0 || n > 4096) {
                throw new IOException("TIFF 目录损坏");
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
                if (count <= 0 || bytes > (1L << 24)) {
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

        void close() {
            try {
                raf.close();
            } catch (IOException ignored) {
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
