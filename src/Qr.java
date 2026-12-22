import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** QR code encoder (ISO/IEC 18004): byte mode, error correction level M, versions 1 to 10. */
final class Qr {
    private static final int[] ECC = {0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26}, BLOCKS = {0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5};
    private final int version, size;
    private final boolean[][] dark, fixed;

    /** Rows of '1' (dark) and '0', without the quiet zone. */
    static String[] encode(String text) {
        Qr q = new Qr(text.getBytes(StandardCharsets.UTF_8));
        String[] rows = new String[q.size];
        for (int y = 0; y < q.size; y++) {
            StringBuilder b = new StringBuilder();
            for (int x = 0; x < q.size; x++) b.append(q.dark[y][x] ? '1' : '0');
            rows[y] = b.toString();
        }
        return rows;
    }

    static String wifi(String ssid, String password, boolean hidden) {
        return "WIFI:T:WPA;S:" + escape(ssid) + ";P:" + escape(password) + (hidden ? ";H:true" : "") + ";;";
    }

    private static String escape(String s) { return s.replaceAll("([\\\\;,:\"])", "\\\\$1"); }

    private static int rawBits(int v) {
        int r = (16 * v + 128) * v + 64;
        if (v >= 2) { int a = v / 7 + 2; r -= (25 * a - 10) * a - 55; if (v >= 7) r -= 36; }
        return r;
    }

    private Qr(byte[] data) {
        int v = 1;
        while (v <= 10 && data.length + (v < 10 ? 2 : 3) > rawBits(v) / 8 - ECC[v] * BLOCKS[v]) v++;
        if (v > 10) throw new IllegalArgumentException("text is too long for a QR code");
        version = v;
        size = v * 4 + 17;
        dark = new boolean[size][size];
        fixed = new boolean[size][size];
        drawFixed();
        drawData(interleave(pack(data)));
        int best = 0, lowest = Integer.MAX_VALUE;
        for (int m = 0; m < 8; m++) {
            mask(m); drawFormat(m);
            int p = penalty();
            if (p < lowest) { lowest = p; best = m; }
            mask(m); // applying the same mask twice removes it
        }
        mask(best);
        drawFormat(best);
    }

    private byte[] pack(byte[] data) {
        byte[] out = new byte[rawBits(version) / 8 - ECC[version] * BLOCKS[version]];
        int lengthBits = version < 10 ? 8 : 16, at = 0;
        at = put(out, at, 4, 4);
        at = put(out, at, data.length, lengthBits);
        for (byte b : data) at = put(out, at, b & 0xff, 8);
        at = (Math.min(at + 4, out.length * 8) + 7) / 8 * 8;
        for (int i = at / 8, pad = 0xec; i < out.length; i++, pad ^= 0xec ^ 0x11) out[i] = (byte) pad;
        return out;
    }

    private static int put(byte[] out, int at, int value, int bits) {
        for (int i = bits - 1; i >= 0; i--, at++) if ((value >>> i & 1) != 0) out[at >> 3] |= (byte) (0x80 >> (at & 7));
        return at;
    }

    private byte[] interleave(byte[] data) {
        int blocks = BLOCKS[version], ecc = ECC[version], raw = rawBits(version) / 8;
        int shortCount = blocks - raw % blocks, shortLength = raw / blocks - ecc;
        byte[][] d = new byte[blocks][], e = new byte[blocks][];
        byte[] divisor = divisor(ecc);
        for (int i = 0, at = 0; i < blocks; i++) {
            int n = shortLength + (i < shortCount ? 0 : 1);
            d[i] = Arrays.copyOfRange(data, at, at + n);
            e[i] = remainder(d[i], divisor);
            at += n;
        }
        byte[] out = new byte[raw];
        int at = 0;
        for (int i = 0; i <= shortLength; i++) for (byte[] b : d) if (i < b.length) out[at++] = b[i];
        for (int i = 0; i < ecc; i++) for (byte[] b : e) out[at++] = b[i];
        return out;
    }

    private static byte[] divisor(int degree) {
        byte[] r = new byte[degree];
        r[degree - 1] = 1;
        for (int i = 0, root = 1; i < degree; i++, root = multiply(root, 2)) {
            for (int j = 0; j < degree; j++) {
                r[j] = (byte) multiply(r[j] & 0xff, root);
                if (j + 1 < degree) r[j] ^= r[j + 1];
            }
        }
        return r;
    }

    private static byte[] remainder(byte[] data, byte[] divisor) {
        byte[] r = new byte[divisor.length];
        for (byte b : data) {
            int factor = (b ^ r[0]) & 0xff;
            System.arraycopy(r, 1, r, 0, r.length - 1);
            r[r.length - 1] = 0;
            for (int i = 0; i < r.length; i++) r[i] ^= (byte) multiply(divisor[i] & 0xff, factor);
        }
        return r;
    }

    private static int multiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) { z = z << 1 ^ (z >>> 7) * 0x11d; z ^= (y >>> i & 1) * x; }
        return z;
    }

    private void set(int x, int y, boolean value) { dark[y][x] = value; fixed[y][x] = true; }

    private void drawFixed() {
        for (int i = 0; i < size; i++) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0); }
        for (int[] c : new int[][] {{3, 3}, {size - 4, 3}, {3, size - 4}}) {
            for (int dy = -4; dy <= 4; dy++) for (int dx = -4; dx <= 4; dx++) {
                int x = c[0] + dx, y = c[1] + dy, d = Math.max(Math.abs(dx), Math.abs(dy));
                if (x >= 0 && x < size && y >= 0 && y < size) set(x, y, d != 2 && d != 4);
            }
        }
        if (version >= 2) {
            int[] p = version < 7 ? new int[] {6, size - 7} : new int[] {6, (size - 1) / 2, size - 7};
            for (int i = 0; i < p.length; i++) for (int j = 0; j < p.length; j++) {
                if (i == 0 && j == 0 || i == 0 && j == p.length - 1 || i == p.length - 1 && j == 0) continue;
                for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) set(p[i] + dx, p[j] + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
            }
        }
        drawFormat(0);
        if (version >= 7) {
            int rem = version;
            for (int i = 0; i < 12; i++) rem = rem << 1 ^ (rem >>> 11) * 0x1f25;
            int bits = version << 12 | rem;
            for (int i = 0; i < 18; i++) {
                boolean b = (bits >>> i & 1) != 0;
                set(size - 11 + i % 3, i / 3, b);
                set(i / 3, size - 11 + i % 3, b);
            }
        }
    }

    private void drawFormat(int mask) {
        int rem = mask; // level M has format bits 00
        for (int i = 0; i < 10; i++) rem = rem << 1 ^ (rem >>> 9) * 0x537;
        int bits = (mask << 10 | rem) ^ 0x5412;
        for (int i = 0; i < 15; i++) {
            boolean b = (bits >>> i & 1) != 0;
            if (i < 6) set(8, i, b); else if (i == 6) set(8, 7, b); else if (i == 7) set(8, 8, b); else if (i == 8) set(7, 8, b); else set(14 - i, 8, b);
            if (i < 8) set(size - 1 - i, 8, b); else set(8, size - 15 + i, b);
        }
        set(8, size - 8, true);
    }

    private void drawData(byte[] data) {
        int i = 0;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int v = 0; v < size; v++) for (int j = 0; j < 2; j++) {
                int x = right - j, y = (right + 1 & 2) == 0 ? size - 1 - v : v;
                if (!fixed[y][x] && i < data.length * 8) { dark[y][x] = (data[i >> 3] >>> (7 - (i & 7)) & 1) != 0; i++; }
            }
        }
    }

    private void mask(int m) {
        for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) {
            boolean flip;
            switch (m) {
                case 0: flip = (x + y) % 2 == 0; break;
                case 1: flip = y % 2 == 0; break;
                case 2: flip = x % 3 == 0; break;
                case 3: flip = (x + y) % 3 == 0; break;
                case 4: flip = (x / 3 + y / 2) % 2 == 0; break;
                case 5: flip = x * y % 2 + x * y % 3 == 0; break;
                case 6: flip = (x * y % 2 + x * y % 3) % 2 == 0; break;
                default: flip = ((x + y) % 2 + x * y % 3) % 2 == 0;
            }
            if (flip && !fixed[y][x]) dark[y][x] = !dark[y][x];
        }
    }

    /** Long runs, 2x2 blocks and an uneven colour balance; enough to choose a readable mask. */
    private int penalty() {
        int p = 0, total = 0;
        for (int a = 0; a < size; a++) for (int way = 0; way < 2; way++) {
            int run = 0; boolean last = false;
            for (int b = 0; b < size; b++) {
                boolean c = way == 0 ? dark[a][b] : dark[b][a];
                if (b > 0 && c == last) { run++; if (run == 5) p += 3; else if (run > 5) p++; } else { run = 1; last = c; }
                if (way == 0 && c) total++;
                if (way == 0 && a > 0 && b > 0 && c == dark[a - 1][b] && c == dark[a][b - 1] && c == dark[a - 1][b - 1]) p += 3;
            }
        }
        return p + Math.abs(total * 20 - size * size * 10) / (size * size) * 10;
    }
}
