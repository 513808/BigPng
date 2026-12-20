package com.dsh.pngviewer;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Streaming PNG decoder. Supports 8-bit, non-interlaced PNG of colour types
 * 0 (gray), 2 (RGB), 3 (palette), 4 (gray+alpha) and 6 (RGBA).
 * Rows are handed to the sink as opaque RGB (alpha composited on white).
 * Memory use is O(width): no full-image buffer is allocated.
 */
public final class PngDecoder {
    public static final class Header {
        public int width;
        public int height;
        public int bitDepth;
        public int colorType;
        public int interlace;
    }

    public interface RowSink {
        void onHeader(Header header);

        void onProgress(int rowsDone, int totalRows);

        /** rgb holds width*3 bytes in RGB order; valid only during the call. */
        void onRgbRow(int y, byte[] rgb, int width) throws IOException;
    }

    /** A valid PNG variant this streaming decoder does not handle (16-bit, Adam7). */
    public static final class UnsupportedPngException extends IOException {
        public UnsupportedPngException(String message) {
            super(message);
        }
    }

    private static final byte[] SIG = {
            (byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a
    };
    private static final int T_IHDR = 0x49484452;
    private static final int T_IDAT = 0x49444154;
    private static final int T_IEND = 0x49454e44;
    private static final int T_PLTE = 0x504c5445;
    private static final int T_tRNS = 0x74524e53;

    private PngDecoder() {
    }

    public static Header readHeader(InputStream stream) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(stream, 65536));
        readSignature(in);
        long len = in.readInt() & 0xffffffffL;
        int type = in.readInt();
        if (type != T_IHDR || len != 13) {
            throw new IOException("PNG 文件头损坏");
        }
        Header h = new Header();
        h.width = in.readInt();
        h.height = in.readInt();
        h.bitDepth = in.readUnsignedByte();
        h.colorType = in.readUnsignedByte();
        in.readUnsignedByte(); // compression method
        in.readUnsignedByte(); // filter method
        h.interlace = in.readUnsignedByte();
        in.readInt(); // crc
        validate(h);
        return h;
    }

    public static Header decode(InputStream stream, RowSink sink) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(stream, 65536));
        readSignature(in);
        long len = in.readInt() & 0xffffffffL;
        int type = in.readInt();
        if (type != T_IHDR || len != 13) {
            throw new IOException("PNG 文件头损坏");
        }
        Header h = new Header();
        h.width = in.readInt();
        h.height = in.readInt();
        h.bitDepth = in.readUnsignedByte();
        h.colorType = in.readUnsignedByte();
        in.readUnsignedByte();
        in.readUnsignedByte();
        h.interlace = in.readUnsignedByte();
        in.readInt();
        validate(h);
        sink.onHeader(h);

        final int width = h.width;
        final int height = h.height;
        int channels;
        switch (h.colorType) {
            case 0:
            case 3:
                channels = 1;
                break;
            case 2:
                channels = 3;
                break;
            case 4:
                channels = 2;
                break;
            default:
                channels = 4;
                break;
        }
        long rowBytesL = (long) width * channels;
        if (rowBytesL > (long) Integer.MAX_VALUE - 16) {
            throw new IOException("图片太宽，无法解码");
        }
        final int rowBytes = (int) rowBytesL;
        final int bpp = channels;
        byte[] prev = new byte[rowBytes];
        byte[] cur = new byte[rowBytes];
        byte[] scan = new byte[rowBytes + 1];
        byte[] rgb = (h.colorType == 2) ? null : new byte[width * 3];
        byte[] palette = null;
        byte[] trns = null;

        // Consume chunks until the first IDAT.
        long idatRemaining;
        while (true) {
            len = in.readInt() & 0xffffffffL;
            type = in.readInt();
            if (type == T_IDAT) {
                idatRemaining = len;
                break;
            }
            if (type == T_IEND) {
                throw new IOException("PNG 中没有图像数据");
            }
            if (type == T_PLTE) {
                if (len > 768 || len % 3 != 0) {
                    throw new IOException("PNG 调色板数据异常");
                }
                palette = new byte[(int) len];
                in.readFully(palette);
                in.readInt();
                continue;
            }
            if (type == T_tRNS) {
                if (len > 256) {
                    throw new IOException("PNG 透明数据异常");
                }
                trns = new byte[(int) len];
                in.readFully(trns);
                in.readInt();
                continue;
            }
            skipFully(in, len);
            in.readInt();
        }

        final Inflater inflater = new Inflater();
        final byte[] buf = new byte[1 << 16];
        final byte[] crc = new byte[4];
        int scanFill = 0;
        int rowsDone = 0;
        final int progressStep = Math.max(1, height / 200);
        try {
            while (rowsDone < height) {
                if (inflater.finished()) {
                    throw new IOException("PNG 数据不完整");
                }
                if (inflater.needsInput()) {
                    if (idatRemaining == 0) {
                        // Read the next chunk; only IDAT is part of the stream.
                        while (true) {
                            len = in.readInt() & 0xffffffffL;
                            type = in.readInt();
                            if (type == T_IDAT) {
                                idatRemaining = len;
                                break;
                            }
                            if (type == T_IEND) {
                                throw new IOException("PNG 数据不完整");
                            }
                            skipFully(in, len);
                            in.readInt();
                        }
                    }
                    if (idatRemaining == 0) {
                        continue;
                    }
                    int n = (int) Math.min(buf.length, idatRemaining);
                    in.readFully(buf, 0, n);
                    idatRemaining -= n;
                    if (idatRemaining == 0) {
                        in.readFully(crc); // chunk CRC
                    }
                    inflater.setInput(buf, 0, n);
                }
                int produced;
                try {
                    produced = inflater.inflate(scan, scanFill, scan.length - scanFill);
                } catch (DataFormatException e) {
                    throw new IOException("PNG 压缩数据损坏: " + e.getMessage());
                }
                scanFill += produced;
                if (scanFill == scan.length) {
                    int filter = scan[0] & 0xff;
                    unfilter(filter, scan, prev, cur, rowBytes, bpp);
                    byte[] out;
                    if (h.colorType == 2) {
                        out = cur;
                    } else {
                        toRgb(h.colorType, cur, width, palette, trns, rgb);
                        out = rgb;
                    }
                    sink.onRgbRow(rowsDone, out, width);
                    rowsDone++;
                    if (rowsDone % progressStep == 0 || rowsDone == height) {
                        sink.onProgress(rowsDone, height);
                    }
                    if (rowsDone >= height) {
                        break;
                    }
                    byte[] tmp = prev;
                    prev = cur;
                    cur = tmp;
                    scanFill = 0;
                } else if (produced == 0) {
                    if (inflater.finished()) {
                        throw new IOException("PNG 数据不完整");
                    }
                    if (inflater.needsDictionary()) {
                        throw new IOException("PNG 使用了不支持的压缩字典");
                    }
                }
            }
        } finally {
            inflater.end();
        }
        return h;
    }

    private static void validate(Header h) throws IOException {
        if (h.width <= 0 || h.height <= 0) {
            throw new IOException("PNG 尺寸无效");
        }
        if (h.bitDepth != 8) {
            throw new UnsupportedPngException("目前只支持 8 位深度的 PNG（这张是 " + h.bitDepth + " 位）");
        }
        if (h.interlace != 0) {
            throw new UnsupportedPngException("暂不支持隔行扫描（Adam7）的 PNG，请先另存为普通 PNG");
        }
        if (h.colorType != 0 && h.colorType != 2 && h.colorType != 3
                && h.colorType != 4 && h.colorType != 6) {
            throw new IOException("不支持的 PNG 色彩类型: " + h.colorType);
        }
    }

    private static void readSignature(DataInputStream in) throws IOException {
        byte[] sig = new byte[SIG.length];
        in.readFully(sig);
        for (int i = 0; i < SIG.length; i++) {
            if (sig[i] != SIG[i]) {
                throw new IOException("不是有效的 PNG 文件（文件头不匹配）");
            }
        }
    }

    private static void skipFully(DataInputStream in, long n) throws IOException {
        long left = n;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    throw new IOException("PNG 文件被截断");
                }
                skipped = 1;
            }
            left -= skipped;
        }
    }

    private static void unfilter(int f, byte[] scan, byte[] prev, byte[] cur,
                                 int rowBytes, int bpp) throws IOException {
        switch (f) {
            case 0:
                System.arraycopy(scan, 1, cur, 0, rowBytes);
                break;
            case 1:
                for (int i = 0; i < rowBytes; i++) {
                    int v = scan[1 + i] & 0xff;
                    if (i >= bpp) {
                        v += cur[i - bpp] & 0xff;
                    }
                    cur[i] = (byte) v;
                }
                break;
            case 2:
                for (int i = 0; i < rowBytes; i++) {
                    cur[i] = (byte) ((scan[1 + i] & 0xff) + (prev[i] & 0xff));
                }
                break;
            case 3:
                for (int i = 0; i < rowBytes; i++) {
                    int left = (i >= bpp) ? (cur[i - bpp] & 0xff) : 0;
                    int up = prev[i] & 0xff;
                    cur[i] = (byte) ((scan[1 + i] & 0xff) + ((left + up) >> 1));
                }
                break;
            case 4:
                for (int i = 0; i < rowBytes; i++) {
                    int left = (i >= bpp) ? (cur[i - bpp] & 0xff) : 0;
                    int up = prev[i] & 0xff;
                    int ul = (i >= bpp) ? (prev[i - bpp] & 0xff) : 0;
                    int p = left + up - ul;
                    int pa = Math.abs(p - left);
                    int pb = Math.abs(p - up);
                    int pc = Math.abs(p - ul);
                    int pr = (pa <= pb && pa <= pc) ? left : (pb <= pc ? up : ul);
                    cur[i] = (byte) ((scan[1 + i] & 0xff) + pr);
                }
                break;
            default:
                throw new IOException("PNG 行滤波类型异常: " + f);
        }
    }

    private static int onWhite(int c, int a) {
        return (c * a + 255 * (255 - a) + 127) / 255;
    }

    private static void toRgb(int ct, byte[] cur, int width, byte[] palette,
                              byte[] trns, byte[] rgb) throws IOException {
        int o = 0;
        switch (ct) {
            case 0:
                for (int x = 0; x < width; x++) {
                    int v = cur[x] & 0xff;
                    rgb[o++] = (byte) v;
                    rgb[o++] = (byte) v;
                    rgb[o++] = (byte) v;
                }
                break;
            case 3: {
                if (palette == null) {
                    throw new IOException("PNG 缺少调色板");
                }
                int entries = palette.length / 3;
                for (int x = 0; x < width; x++) {
                    int idx = cur[x] & 0xff;
                    if (idx >= entries) {
                        rgb[o++] = 0;
                        rgb[o++] = 0;
                        rgb[o++] = 0;
                        continue;
                    }
                    int r = palette[idx * 3] & 0xff;
                    int g = palette[idx * 3 + 1] & 0xff;
                    int b = palette[idx * 3 + 2] & 0xff;
                    int a = (trns != null && idx < trns.length) ? (trns[idx] & 0xff) : 255;
                    if (a != 255) {
                        r = onWhite(r, a);
                        g = onWhite(g, a);
                        b = onWhite(b, a);
                    }
                    rgb[o++] = (byte) r;
                    rgb[o++] = (byte) g;
                    rgb[o++] = (byte) b;
                }
                break;
            }
            case 4:
                for (int x = 0; x < width; x++) {
                    int g = cur[x * 2] & 0xff;
                    int a = cur[x * 2 + 1] & 0xff;
                    int v = (a == 255) ? g : onWhite(g, a);
                    rgb[o++] = (byte) v;
                    rgb[o++] = (byte) v;
                    rgb[o++] = (byte) v;
                }
                break;
            case 6:
                for (int x = 0; x < width; x++) {
                    int i = x * 4;
                    int r = cur[i] & 0xff;
                    int g = cur[i + 1] & 0xff;
                    int b = cur[i + 2] & 0xff;
                    int a = cur[i + 3] & 0xff;
                    if (a != 255) {
                        r = onWhite(r, a);
                        g = onWhite(g, a);
                        b = onWhite(b, a);
                    }
                    rgb[o++] = (byte) r;
                    rgb[o++] = (byte) g;
                    rgb[o++] = (byte) b;
                }
                break;
            default:
                throw new IOException("不支持的 PNG 色彩类型: " + ct);
        }
    }
}
