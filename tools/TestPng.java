import com.dsh.pngviewer.PngDecoder;

import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;

/** Desktop test: decode a PNG and print dimensions, timing and RGB SHA-256. */
public class TestPng {
    public static void main(String[] args) throws Exception {
        final MessageDigest[] md = new MessageDigest[1];
        final int[] rows = new int[1];
        final int[] dims = new int[2];
        final byte[][] samples = new byte[3][];
        final int[] sampleRows = {0, 5000, 9999};
        long t0 = System.currentTimeMillis();
        try (InputStream in = new FileInputStream(args[0])) {
            PngDecoder.Header h = PngDecoder.decode(in, new PngDecoder.RowSink() {
                @Override
                public void onHeader(PngDecoder.Header hd) {
                    dims[0] = hd.width;
                    dims[1] = hd.height;
                    try {
                        md[0] = MessageDigest.getInstance("SHA-256");
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }

                @Override
                public void onProgress(int done, int total) {
                }

                @Override
                public void onRgbRow(int y, byte[] rgb, int w) {
                    md[0].update(rgb, 0, w * 3);
                    for (int i = 0; i < sampleRows.length; i++) {
                        if (sampleRows[i] == y) {
                            samples[i] = new byte[Math.min(w * 3, 300)];
                            System.arraycopy(rgb, 0, samples[i], 0, samples[i].length);
                        }
                    }
                    rows[0]++;
                }
            });
            System.out.println("size=" + h.width + "x" + h.height);
        }
        byte[] digest = md[0].digest();
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        System.out.println("rows=" + rows[0] + " sha256=" + sb);
        System.out.println("ms=" + (System.currentTimeMillis() - t0));
        for (int i = 0; i < samples.length; i++) {
            StringBuilder s = new StringBuilder("row" + sampleRows[i] + "=");
            if (samples[i] != null) {
                for (int j = 0; j < Math.min(12, samples[i].length); j++) {
                    s.append(samples[i][j] & 0xff).append(j + 1 < Math.min(12, samples[i].length) ? "," : "");
                }
            }
            System.out.println(s);
        }
    }
}
