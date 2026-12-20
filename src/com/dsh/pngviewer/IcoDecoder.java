package com.dsh.pngviewer;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

/**
 * Decoder for Windows ICO icon files (type 1). Handles PNG-compressed entries
 * and classic BMP/DIB entries (1/4/8/24/32 bpp, with AND-mask transparency).
 * Returns the largest icon entry as a Bitmap, or null.
 */
public final class IcoDecoder {
    private IcoDecoder() {
    }

    public static Bitmap decode(byte[] data) {
        try {
            return decodeInternal(data);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bitmap decodeInternal(byte[] data) {
        if (data == null || data.length < 6) {
            return null;
        }
        if (u16(data, 0) != 0 || u16(data, 2) != 1) {
            return null;
        }
        int count = u16(data, 4);
        if (count <= 0) {
            return null;
        }
        int bestOff = -1;
        int bestSize = 0;
        int bestArea = -1;
        for (int i = 0; i < count; i++) {
            int p = 6 + i * 16;
            if (p + 16 > data.length) {
                break;
            }
            int w = data[p] & 0xff;
            int h = data[p + 1] & 0xff;
            if (w == 0) {
                w = 256;
            }
            if (h == 0) {
                h = 256;
            }
            int bytes = s32(data, p + 8);
            int off = s32(data, p + 12);
            if (bytes <= 0 || off < 0 || off + bytes > data.length) {
                continue;
            }
            int area = w * h;
            if (area > bestArea || (area == bestArea && bytes > bestSize)) {
                bestArea = area;
                bestSize = bytes;
                bestOff = off;
            }
        }
        if (bestOff < 0) {
            return null;
        }
        if (bestSize >= 8 && isPng(data, bestOff)) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(data, bestOff, bestSize, o);
        }
        return decodeDib(data, bestOff, bestSize);
    }

    private static boolean isPng(byte[] d, int off) {
        return (d[off] & 0xff) == 0x89 && d[off + 1] == 'P' && d[off + 2] == 'N'
                && d[off + 3] == 'G' && d[off + 4] == 0x0d && d[off + 5] == 0x0a
                && d[off + 6] == 0x1a && d[off + 7] == 0x0a;
    }

    private static Bitmap decodeDib(byte[] d, int off, int size) {
        if (size < 40) {
            return null;
        }
        int hdr = s32(d, off);
        if (hdr < 40) {
            return null;
        }
        int w = s32(d, off + 4);
        int hRaw = s32(d, off + 8);
        int bitCount = u16(d, off + 14);
        int compression = s32(d, off + 16);
        int clrUsed = s32(d, off + 32);
        if (w <= 0 || hRaw <= 0 || compression != 0) {
            return null;
        }
        int h = hRaw / 2;
        if (h <= 0) {
            return null;
        }
        int paletteCount = clrUsed != 0 ? clrUsed : (bitCount <= 8 ? (1 << bitCount) : 0);
        int palOff = off + hdr;
        int dataOff = palOff + paletteCount * 4;
        int xorStride = ((w * bitCount + 31) / 32) * 4;
        int andStride = ((w + 31) / 32) * 4;
        int andOff = dataOff + xorStride * h;
        boolean hasMask = andOff + andStride * h <= off + size;
        if (dataOff + xorStride * h > off + size) {
            return null;
        }
        int[] pixels = new int[w * h];
        int bpp = bitCount;
        for (int y = 0; y < h; y++) {
            int row = dataOff + (h - 1 - y) * xorStride;
            int dst = y * w;
            if (bpp == 32) {
                for (int x = 0; x < w; x++) {
                    int q = row + x * 4;
                    int b = d[q] & 0xff;
                    int g = d[q + 1] & 0xff;
                    int r = d[q + 2] & 0xff;
                    int a = d[q + 3] & 0xff;
                    pixels[dst + x] = (a << 24) | (r << 16) | (g << 8) | b;
                }
            } else if (bpp == 24) {
                for (int x = 0; x < w; x++) {
                    int q = row + x * 3;
                    pixels[dst + x] = 0xFF000000 | ((d[q + 2] & 0xff) << 16)
                            | ((d[q + 1] & 0xff) << 8) | (d[q] & 0xff);
                }
            } else if (bpp == 8) {
                for (int x = 0; x < w; x++) {
                    int idx = d[row + x] & 0xff;
                    if (idx >= paletteCount) {
                        pixels[dst + x] = 0;
                        continue;
                    }
                    int q = palOff + idx * 4;
                    pixels[dst + x] = 0xFF000000 | ((d[q + 2] & 0xff) << 16)
                            | ((d[q + 1] & 0xff) << 8) | (d[q] & 0xff);
                }
            } else if (bpp == 4) {
                for (int x = 0; x < w; x++) {
                    int b = d[row + (x >> 1)] & 0xff;
                    int idx = ((x & 1) == 0) ? (b >> 4) : (b & 15);
                    if (idx >= paletteCount) {
                        pixels[dst + x] = 0;
                        continue;
                    }
                    int q = palOff + idx * 4;
                    pixels[dst + x] = 0xFF000000 | ((d[q + 2] & 0xff) << 16)
                            | ((d[q + 1] & 0xff) << 8) | (d[q] & 0xff);
                }
            } else if (bpp == 1) {
                for (int x = 0; x < w; x++) {
                    int b = d[row + (x >> 3)] & 0xff;
                    int idx = (b >> (7 - (x & 7))) & 1;
                    if (idx >= paletteCount) {
                        pixels[dst + x] = 0;
                        continue;
                    }
                    int q = palOff + idx * 4;
                    pixels[dst + x] = 0xFF000000 | ((d[q + 2] & 0xff) << 16)
                            | ((d[q + 1] & 0xff) << 8) | (d[q] & 0xff);
                }
            } else {
                return null;
            }
        }
        boolean anyAlpha = false;
        if (bpp == 32) {
            for (int p : pixels) {
                if ((p >>> 24) != 0) {
                    anyAlpha = true;
                    break;
                }
            }
        }
        if (!anyAlpha && hasMask) {
            for (int y = 0; y < h; y++) {
                int row = andOff + (h - 1 - y) * andStride;
                for (int x = 0; x < w; x++) {
                    int bit = (d[row + (x >> 3)] >> (7 - (x & 7))) & 1;
                    if (bit == 1) {
                        pixels[y * w + x] = 0;
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
    }

    private static int u16(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
    }

    private static int s32(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8)
                | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24);
    }
}
