package com.dsh.pngviewer;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Extracts the largest embedded JPEG preview from a DNG/TIFF file.
 *
 * Android has no built-in RAW decoder, but DNG files normally contain a JPEG
 * preview (often full-size), which is enough for viewing. The raw sensor data
 * itself is not demosaiced here.
 */
public final class DngExtractor {
    private static final int TAG_COMPRESSION = 259;
    private static final int TAG_STRIP_OFFSETS = 273;
    private static final int TAG_STRIP_BYTE_COUNTS = 279;
    private static final int TAG_SUB_IFDS = 330;
    private static final int TAG_JPEG_OFFSET = 513;
    private static final int TAG_JPEG_LENGTH = 514;

    private DngExtractor() {
    }

    private static final class Candidate {
        final long[] offsets;
        final long[] lengths;
        final long total;

        Candidate(long[] offsets, long[] lengths) {
            this.offsets = offsets;
            this.lengths = lengths;
            long sum = 0;
            for (long l : lengths) {
                sum += l;
            }
            this.total = sum;
        }
    }

    /**
     * @return a JPEG file containing the best embedded preview, or null when the
     *         file has no usable JPEG preview.
     */
    public static File extractPreview(Context ctx, Uri uri, File outFile) throws IOException {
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
            InputStream raw = ctx.getContentResolver().openInputStream(uri);
            if (raw == null) {
                throw new IOException("无法打开所选文件");
            }
            try (InputStream in = new BufferedInputStream(raw, 1 << 16);
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            source = tmp;
        }

        try {
            return extractPreviewFromFile(source, outFile);
        } finally {
            if (tmp != null) {
                tmp.delete();
            }
        }
    }

    /** File-based core, also usable for unit testing outside Android. */
    public static File extractPreviewFromFile(File source, File outFile) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(source, "r")) {
            List<Candidate> candidates = findCandidates(raf);
            if (candidates.isEmpty()) {
                return null;
            }
            if (outFile.getParentFile() != null && !outFile.getParentFile().exists()) {
                outFile.getParentFile().mkdirs();
            }
            for (Candidate c : candidates) {
                if (c.offsets.length == 0 || c.offsets[0] + 2 > raf.length()) {
                    continue;
                }
                raf.seek(c.offsets[0]);
                if (raf.read() != 0xFF || raf.read() != 0xD8) {
                    continue; // not a JPEG stream
                }
                File tmpOut = new File(outFile.getPath() + ".tmp");
                try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmpOut), 1 << 16)) {
                    byte[] buf = new byte[1 << 16];
                    for (int i = 0; i < c.offsets.length; i++) {
                        long off = c.offsets[i];
                        long remaining = c.lengths[i];
                        if (off < 0 || off + remaining > raf.length()) {
                            throw new IOException("预览数据位置异常");
                        }
                        raf.seek(off);
                        while (remaining > 0) {
                            int n = (int) Math.min(buf.length, remaining);
                            raf.readFully(buf, 0, n);
                            out.write(buf, 0, n);
                            remaining -= n;
                        }
                    }
                }
                if (tmpOut.length() < 128) {
                    tmpOut.delete();
                    continue;
                }
                if (outFile.exists()) {
                    outFile.delete();
                }
                if (!tmpOut.renameTo(outFile)) {
                    tmpOut.delete();
                    throw new IOException("无法写入预览缓存");
                }
                return outFile;
            }
        }
        return null;
    }

    private static List<Candidate> findCandidates(RandomAccessFile raf) throws IOException {
        List<Candidate> found = new ArrayList<Candidate>();
        if (raf.length() < 8) {
            return found;
        }
        byte[] head = new byte[8];
        raf.seek(0);
        raf.readFully(head);
        ByteOrder order;
        if (head[0] == 'I' && head[1] == 'I') {
            order = ByteOrder.LITTLE_ENDIAN;
        } else if (head[0] == 'M' && head[1] == 'M') {
            order = ByteOrder.BIG_ENDIAN;
        } else {
            return found;
        }
        if (unsigned(head, 2, 2, order) != 42) {
            return found; // BigTIFF (43) and others are not supported
        }
        long ifd0 = unsigned(head, 4, 4, order);
        Set<Long> visited = new HashSet<Long>();
        scanIfd(raf, order, ifd0, 0, visited, found);
        Collections.sort(found, new Comparator<Candidate>() {
            @Override
            public int compare(Candidate a, Candidate b) {
                return Long.compare(b.total, a.total);
            }
        });
        return found;
    }

    private static void scanIfd(RandomAccessFile raf, ByteOrder order, long offset, int depth,
                                Set<Long> visited, List<Candidate> found) throws IOException {
        if (offset <= 0 || offset + 2 > raf.length() || depth > 4 || visited.contains(offset)) {
            return;
        }
        visited.add(offset);
        raf.seek(offset);
        byte[] countBuf = new byte[2];
        raf.readFully(countBuf);
        int count = (int) unsigned(countBuf, 0, 2, order);
        if (count <= 0 || count > 4096) {
            return;
        }
        long entriesStart = offset + 2;
        if (entriesStart + (long) count * 12L + 4 > raf.length()) {
            return;
        }

        long compression = 1;
        long jpegOffset = -1;
        long jpegLength = -1;
        long[] stripOffsets = null;
        long[] stripLengths = null;
        long[] subIfds = null;

        raf.seek(entriesStart);
        byte[] entry = new byte[12];
        for (int i = 0; i < count; i++) {
            raf.readFully(entry);
            int tag = (int) unsigned(entry, 0, 2, order);
            int type = (int) unsigned(entry, 2, 2, order);
            long num = unsigned(entry, 4, 4, order);
            if (tag == TAG_COMPRESSION) {
                compression = scalarValue(entry, type, order);
            } else if (tag == TAG_JPEG_OFFSET) {
                jpegOffset = scalarValue(entry, type, order);
            } else if (tag == TAG_JPEG_LENGTH) {
                jpegLength = scalarValue(entry, type, order);
            } else if (tag == TAG_STRIP_OFFSETS) {
                stripOffsets = readArray(entry, type, num, order, raf);
            } else if (tag == TAG_STRIP_BYTE_COUNTS) {
                stripLengths = readArray(entry, type, num, order, raf);
            } else if (tag == TAG_SUB_IFDS) {
                subIfds = readArray(entry, type, num, order, raf);
            }
        }

        raf.seek(entriesStart + (long) count * 12L);
        byte[] nextBuf = new byte[4];
        raf.readFully(nextBuf);
        long next = unsigned(nextBuf, 0, 4, order);

        if (jpegOffset > 0 && jpegLength > 16 && jpegOffset + jpegLength <= raf.length()) {
            found.add(new Candidate(new long[]{jpegOffset}, new long[]{jpegLength}));
        }
        if (compression == 7 && stripOffsets != null && stripLengths != null
                && stripOffsets.length == stripLengths.length && stripOffsets.length <= 4096) {
            boolean ok = true;
            long total = 0;
            for (int i = 0; i < stripOffsets.length; i++) {
                if (stripOffsets[i] < 0 || stripLengths[i] <= 0
                        || stripOffsets[i] + stripLengths[i] > raf.length()) {
                    ok = false;
                    break;
                }
                total += stripLengths[i];
                if (total > (1L << 31)) {
                    ok = false;
                    break;
                }
            }
            if (ok && total > 16) {
                found.add(new Candidate(stripOffsets, stripLengths));
            }
        }
        if (subIfds != null) {
            for (long sub : subIfds) {
                scanIfd(raf, order, sub, depth + 1, visited, found);
            }
        }
        if (next > 0) {
            scanIfd(raf, order, next, depth + 1, visited, found);
        }
    }

    private static long scalarValue(byte[] entry, int type, ByteOrder order) {
        if (type == 3) {
            return unsigned(entry, 8, 2, order);
        }
        if (type == 1 || type == 6 || type == 7) {
            return entry[8] & 0xffL;
        }
        return unsigned(entry, 8, 4, order);
    }

    private static long[] readArray(byte[] entry, int type, long count, ByteOrder order,
                                    RandomAccessFile raf) throws IOException {
        if (count <= 0 || count > 65536) {
            return null;
        }
        int esize = typeSize(type);
        long bytes = (long) esize * count;
        if (bytes > (1L << 20)) {
            return null;
        }
        byte[] buf;
        if (bytes <= 4) {
            buf = new byte[(int) bytes];
            System.arraycopy(entry, 8, buf, 0, (int) bytes);
        } else {
            long off = unsigned(entry, 8, 4, order);
            if (off <= 0 || off + bytes > raf.length()) {
                return null;
            }
            raf.seek(off);
            buf = new byte[(int) bytes];
            raf.readFully(buf);
        }
        long[] out = new long[(int) count];
        for (int i = 0; i < out.length; i++) {
            out[i] = unsigned(buf, i * esize, esize, order);
        }
        return out;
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
            default:
                return 4;
        }
    }

    private static long unsigned(byte[] b, int off, int len, ByteOrder order) {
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
