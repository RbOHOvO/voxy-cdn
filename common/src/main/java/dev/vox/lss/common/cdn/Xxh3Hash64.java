package dev.vox.lss.common.cdn;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * Pure-Java 21 implementation of canonical XXH3-64 (seed = 0) utilizing hardware-intrinsified
 * {@link Math#unsignedMultiplyHigh(long, long)} and unaligned little-endian {@link VarHandle} reads.
 *
 * <p>Provides both raw XXH3-64 ({@link #rawHash(byte[], int, int)}) matching the official Cyan4973
 * specification bit-for-bit, and {@link #nonZeroHash(byte[], int, int)} mapping {@code 0L -> 1L}
 * so {@code 0L} serves unambiguously as the "absent / empty" sentinel across v22 wire &amp; index maps.
 */
public final class Xxh3Hash64 {
    private static final VarHandle LE_LONG =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LE_INT =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

    private static final long PRIME32_1 = 0x9E3779B1L;
    private static final long PRIME32_2 = 0x85EBCA77L;
    private static final long PRIME32_3 = 0xC2B2AE3DL;

    private static final long PRIME64_1 = 0x9E3779B185EBCA87L;
    private static final long PRIME64_2 = 0xC2B2AE3D27D4EB4FL;
    private static final long PRIME64_3 = 0x165667B19E3779F9L;
    private static final long PRIME64_4 = 0x85EBCA77C2B2AE63L;
    private static final long PRIME64_5 = 0x27D4EB2F165667C5L;

    private static final long PRIME_MX1 = 0x165667919E3779F9L;
    private static final long PRIME_MX2 = 0x9FB21C651E98DF25L;

    private static final int STRIPE_LEN = 64;
    private static final int SECRET_CONSUME_RATE = 8;
    private static final int SECRET_DEFAULT_SIZE = 192;
    private static final int STRIPES_PER_BLOCK = (SECRET_DEFAULT_SIZE - STRIPE_LEN) / SECRET_CONSUME_RATE; // 16
    private static final int BLOCK_LEN = STRIPE_LEN * STRIPES_PER_BLOCK; // 1024

    private static final byte[] DEFAULT_SECRET = new byte[]{
            (byte) 0xb8, (byte) 0xfe, (byte) 0x6c, (byte) 0x39, (byte) 0x23, (byte) 0xa4, (byte) 0x4b, (byte) 0xbe,
            (byte) 0x7c, (byte) 0x01, (byte) 0x81, (byte) 0x2c, (byte) 0xf7, (byte) 0x21, (byte) 0xad, (byte) 0x1c,
            (byte) 0xde, (byte) 0xd4, (byte) 0x6d, (byte) 0xe9, (byte) 0x83, (byte) 0x90, (byte) 0x97, (byte) 0xdb,
            (byte) 0x72, (byte) 0x40, (byte) 0xa4, (byte) 0xa4, (byte) 0xb7, (byte) 0xb3, (byte) 0x67, (byte) 0x1f,
            (byte) 0xcb, (byte) 0x79, (byte) 0xe6, (byte) 0x4e, (byte) 0xcc, (byte) 0xc0, (byte) 0xe5, (byte) 0x78,
            (byte) 0x82, (byte) 0x5a, (byte) 0xd0, (byte) 0x7d, (byte) 0xcc, (byte) 0xff, (byte) 0x72, (byte) 0x21,
            (byte) 0xb8, (byte) 0x08, (byte) 0x46, (byte) 0x74, (byte) 0xf7, (byte) 0x43, (byte) 0x24, (byte) 0x8e,
            (byte) 0xe0, (byte) 0x35, (byte) 0x90, (byte) 0xe6, (byte) 0x81, (byte) 0x3a, (byte) 0x26, (byte) 0x4c,
            (byte) 0x3c, (byte) 0x28, (byte) 0x52, (byte) 0xbb, (byte) 0x91, (byte) 0xc3, (byte) 0x00, (byte) 0xcb,
            (byte) 0x88, (byte) 0xd0, (byte) 0x65, (byte) 0x8b, (byte) 0x1b, (byte) 0x53, (byte) 0x2e, (byte) 0xa3,
            (byte) 0x71, (byte) 0x64, (byte) 0x48, (byte) 0x97, (byte) 0xa2, (byte) 0x0d, (byte) 0xf9, (byte) 0x4e,
            (byte) 0x38, (byte) 0x19, (byte) 0xef, (byte) 0x46, (byte) 0xa9, (byte) 0xde, (byte) 0xac, (byte) 0xd8,
            (byte) 0xa8, (byte) 0xfa, (byte) 0x76, (byte) 0x3f, (byte) 0xe3, (byte) 0x9c, (byte) 0x34, (byte) 0x3f,
            (byte) 0xf9, (byte) 0xdc, (byte) 0xbb, (byte) 0xc7, (byte) 0xc7, (byte) 0x0b, (byte) 0x4f, (byte) 0x1d,
            (byte) 0x8a, (byte) 0x51, (byte) 0xe0, (byte) 0x4b, (byte) 0xcd, (byte) 0xb4, (byte) 0x59, (byte) 0x31,
            (byte) 0xc8, (byte) 0x9f, (byte) 0x7e, (byte) 0xc9, (byte) 0xd9, (byte) 0x78, (byte) 0x73, (byte) 0x64,
            (byte) 0xea, (byte) 0xc5, (byte) 0xac, (byte) 0x83, (byte) 0x34, (byte) 0xd3, (byte) 0xeb, (byte) 0xc3,
            (byte) 0xc5, (byte) 0x81, (byte) 0xa0, (byte) 0xff, (byte) 0xfa, (byte) 0x13, (byte) 0x63, (byte) 0xeb,
            (byte) 0x17, (byte) 0x0d, (byte) 0xdd, (byte) 0x51, (byte) 0xb7, (byte) 0xf0, (byte) 0xda, (byte) 0x49,
            (byte) 0xd3, (byte) 0x16, (byte) 0x55, (byte) 0x26, (byte) 0x29, (byte) 0xd4, (byte) 0x68, (byte) 0x9e,
            (byte) 0x2b, (byte) 0x16, (byte) 0xbe, (byte) 0x58, (byte) 0x7d, (byte) 0x47, (byte) 0xa1, (byte) 0xfc,
            (byte) 0x8f, (byte) 0xf8, (byte) 0xb8, (byte) 0xd1, (byte) 0x7a, (byte) 0xd0, (byte) 0x31, (byte) 0xce,
            (byte) 0x45, (byte) 0xcb, (byte) 0x3a, (byte) 0x8f, (byte) 0x95, (byte) 0x16, (byte) 0x04, (byte) 0x28,
            (byte) 0xaf, (byte) 0xd7, (byte) 0xfb, (byte) 0xca, (byte) 0xbb, (byte) 0x4b, (byte) 0x40, (byte) 0x7e
    };

    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    private Xxh3Hash64() {}

    /** Computes canonical XXH3-64 (seed = 0) of {@code input}. */
    public static long rawHash(byte[] input) {
        if (input == null) {
            throw new NullPointerException("input");
        }
        return rawHash(input, 0, input.length);
    }

    /** Computes canonical XXH3-64 (seed = 0) of {@code input[offset .. offset + len)}. */
    public static long rawHash(byte[] input, int offset, int len) {
        if (input == null) {
            throw new NullPointerException("input");
        }
        if (offset < 0 || len < 0 || offset > input.length - len) {
            throw new IndexOutOfBoundsException("offset=" + offset + ", len=" + len + ", array=" + input.length);
        }
        if (len == 0) {
            return xxh64Avalanche(secret64(56) ^ secret64(64));
        }
        if (len <= 3) {
            int c1 = input[offset] & 0xFF;
            int c2 = input[offset + (len >>> 1)] & 0xFF;
            int c3 = input[offset + len - 1] & 0xFF;
            long combined = ((long) c1 << 16) | ((long) c2 << 24) | c3 | ((long) len << 8);
            long bitflip = (secret32u(0) ^ secret32u(4)) & 0xFFFFFFFFL;
            return xxh64Avalanche((combined & 0xFFFFFFFFL) ^ bitflip);
        }
        if (len <= 8) {
            long input1 = readLE32u(input, offset);
            long input2 = readLE32u(input, offset + len - 4);
            long bitflip = secret64(8) ^ secret64(16);
            long keyed = (input2 + (input1 << 32)) ^ bitflip;
            return rrmxmx(keyed, len);
        }
        if (len <= 16) {
            long inputLo = readLE64(input, offset) ^ (secret64(24) ^ secret64(32));
            long inputHi = readLE64(input, offset + len - 8) ^ (secret64(40) ^ secret64(48));
            long acc = len + Long.reverseBytes(inputLo) + inputHi + mul128Fold64(inputLo, inputHi);
            return xxh3Avalanche(acc);
        }
        if (len <= 128) {
            long acc = len * PRIME64_1;
            int i = (len - 1) >>> 5;
            while (i >= 0) {
                acc += mix16B(input, offset + (i << 4), i << 5);
                acc += mix16B(input, offset + len - ((i + 1) << 4), (i << 5) + 16);
                i--;
            }
            return xxh3Avalanche(acc);
        }
        if (len <= 240) {
            long acc = len * PRIME64_1;
            int nbRounds = len >>> 4;
            for (int i = 0; i < 8; i++) {
                acc += mix16B(input, offset + (i << 4), i << 4);
            }
            acc = xxh3Avalanche(acc);
            for (int i = 8; i < nbRounds; i++) {
                acc += mix16B(input, offset + (i << 4), ((i - 8) << 4) + 3);
            }
            acc += mix16B(input, offset + len - 16, 119);
            return xxh3Avalanche(acc);
        }
        return hashLong(input, offset, len);
    }

    /** Computes non-zero XXH3-64 ({@code 0L} mapped to {@code 1L}) so {@code 0L} remains the absent sentinel. */
    public static long nonZeroHash(byte[] input) {
        long h = rawHash(input);
        return h == 0L ? 1L : h;
    }

    /** Computes non-zero XXH3-64 ({@code 0L} mapped to {@code 1L}) for a slice. */
    public static long nonZeroHash(byte[] input, int offset, int len) {
        long h = rawHash(input, offset, len);
        return h == 0L ? 1L : h;
    }

    /** Formats a 64-bit hash into fixed-width 16-char lowercase hexadecimal. */
    public static String toHex16(long hash64) {
        char[] out = new char[16];
        for (int i = 15; i >= 0; i--) {
            out[i] = HEX_DIGITS[(int) (hash64 & 0xFL)];
            hash64 >>>= 4;
        }
        return new String(out);
    }

    /** Parses a strict 16-char lowercase hexadecimal string into a 64-bit {@code long}. */
    public static long parseHex16(String hex16) {
        if (!isHex16(hex16)) {
            throw new IllegalArgumentException("Expected 16-char lowercase hex hash, got: " + hex16);
        }
        return parseHex16Unchecked(hex16, 0);
    }

    /** Parses a validated 16-char lowercase hex slice without allocation. */
    static long parseHex16Unchecked(String s, int start) {
        long v = 0L;
        for (int i = 0; i < 16; i++) {
            char c = s.charAt(start + i);
            int nib = (c <= '9') ? (c - '0') : (c - 'a' + 10);
            v = (v << 4) | nib;
        }
        return v;
    }

    /** Returns {@code true} iff {@code s} is exactly 16 lowercase hexadecimal characters ({@code [0-9a-f]{16}}). */
    public static boolean isHex16(String s) {
        return s != null && isHex16Slice(s, 0, s.length());
    }

    static boolean isHex16Slice(String s, int start, int end) {
        if (s == null || end - start != 16) {
            return false;
        }
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static long hashLong(byte[] input, int offset, int len) {
        long a0 = PRIME32_3;
        long a1 = PRIME64_1;
        long a2 = PRIME64_2;
        long a3 = PRIME64_3;
        long a4 = PRIME64_4;
        long a5 = PRIME32_2;
        long a6 = PRIME64_5;
        long a7 = PRIME32_1;

        int nbBlocks = (len - 1) / BLOCK_LEN;
        int scrambleSecOff = SECRET_DEFAULT_SIZE - STRIPE_LEN;
        for (int n = 0; n < nbBlocks; n++) {
            int blockOff = offset + n * BLOCK_LEN;
            for (int s = 0; s < STRIPES_PER_BLOCK; s++) {
                int inOff = blockOff + (s << 6);
                int secOff = s << 3;
                long d0 = readLE64(input, inOff);      long k0 = d0 ^ secret64(secOff);
                long d1 = readLE64(input, inOff + 8);  long k1 = d1 ^ secret64(secOff + 8);
                long d2 = readLE64(input, inOff + 16); long k2 = d2 ^ secret64(secOff + 16);
                long d3 = readLE64(input, inOff + 24); long k3 = d3 ^ secret64(secOff + 24);
                long d4 = readLE64(input, inOff + 32); long k4 = d4 ^ secret64(secOff + 32);
                long d5 = readLE64(input, inOff + 40); long k5 = d5 ^ secret64(secOff + 40);
                long d6 = readLE64(input, inOff + 48); long k6 = d6 ^ secret64(secOff + 48);
                long d7 = readLE64(input, inOff + 56); long k7 = d7 ^ secret64(secOff + 56);

                a0 += d1 + (k0 & 0xFFFFFFFFL) * (k0 >>> 32);
                a1 += d0 + (k1 & 0xFFFFFFFFL) * (k1 >>> 32);
                a2 += d3 + (k2 & 0xFFFFFFFFL) * (k2 >>> 32);
                a3 += d2 + (k3 & 0xFFFFFFFFL) * (k3 >>> 32);
                a4 += d5 + (k4 & 0xFFFFFFFFL) * (k4 >>> 32);
                a5 += d4 + (k5 & 0xFFFFFFFFL) * (k5 >>> 32);
                a6 += d7 + (k6 & 0xFFFFFFFFL) * (k6 >>> 32);
                a7 += d6 + (k7 & 0xFFFFFFFFL) * (k7 >>> 32);
            }
            a0 = scrambleLane(a0, scrambleSecOff);
            a1 = scrambleLane(a1, scrambleSecOff + 8);
            a2 = scrambleLane(a2, scrambleSecOff + 16);
            a3 = scrambleLane(a3, scrambleSecOff + 24);
            a4 = scrambleLane(a4, scrambleSecOff + 32);
            a5 = scrambleLane(a5, scrambleSecOff + 40);
            a6 = scrambleLane(a6, scrambleSecOff + 48);
            a7 = scrambleLane(a7, scrambleSecOff + 56);
        }

        int nbStripes = ((len - 1) - (BLOCK_LEN * nbBlocks)) / STRIPE_LEN;
        int tailBlockOff = offset + nbBlocks * BLOCK_LEN;
        for (int s = 0; s < nbStripes; s++) {
            int inOff = tailBlockOff + (s << 6);
            int secOff = s << 3;
            long d0 = readLE64(input, inOff);      long k0 = d0 ^ secret64(secOff);
            long d1 = readLE64(input, inOff + 8);  long k1 = d1 ^ secret64(secOff + 8);
            long d2 = readLE64(input, inOff + 16); long k2 = d2 ^ secret64(secOff + 16);
            long d3 = readLE64(input, inOff + 24); long k3 = d3 ^ secret64(secOff + 24);
            long d4 = readLE64(input, inOff + 32); long k4 = d4 ^ secret64(secOff + 32);
            long d5 = readLE64(input, inOff + 40); long k5 = d5 ^ secret64(secOff + 40);
            long d6 = readLE64(input, inOff + 48); long k6 = d6 ^ secret64(secOff + 48);
            long d7 = readLE64(input, inOff + 56); long k7 = d7 ^ secret64(secOff + 56);

            a0 += d1 + (k0 & 0xFFFFFFFFL) * (k0 >>> 32);
            a1 += d0 + (k1 & 0xFFFFFFFFL) * (k1 >>> 32);
            a2 += d3 + (k2 & 0xFFFFFFFFL) * (k2 >>> 32);
            a3 += d2 + (k3 & 0xFFFFFFFFL) * (k3 >>> 32);
            a4 += d5 + (k4 & 0xFFFFFFFFL) * (k4 >>> 32);
            a5 += d4 + (k5 & 0xFFFFFFFFL) * (k5 >>> 32);
            a6 += d7 + (k6 & 0xFFFFFFFFL) * (k6 >>> 32);
            a7 += d6 + (k7 & 0xFFFFFFFFL) * (k7 >>> 32);
        }

        int finalInOff = offset + len - STRIPE_LEN;
        int finalSecOff = SECRET_DEFAULT_SIZE - STRIPE_LEN - 7;
        long d0 = readLE64(input, finalInOff);      long k0 = d0 ^ secret64(finalSecOff);
        long d1 = readLE64(input, finalInOff + 8);  long k1 = d1 ^ secret64(finalSecOff + 8);
        long d2 = readLE64(input, finalInOff + 16); long k2 = d2 ^ secret64(finalSecOff + 16);
        long d3 = readLE64(input, finalInOff + 24); long k3 = d3 ^ secret64(finalSecOff + 24);
        long d4 = readLE64(input, finalInOff + 32); long k4 = d4 ^ secret64(finalSecOff + 32);
        long d5 = readLE64(input, finalInOff + 40); long k5 = d5 ^ secret64(finalSecOff + 40);
        long d6 = readLE64(input, finalInOff + 48); long k6 = d6 ^ secret64(finalSecOff + 48);
        long d7 = readLE64(input, finalInOff + 56); long k7 = d7 ^ secret64(finalSecOff + 56);

        a0 += d1 + (k0 & 0xFFFFFFFFL) * (k0 >>> 32);
        a1 += d0 + (k1 & 0xFFFFFFFFL) * (k1 >>> 32);
        a2 += d3 + (k2 & 0xFFFFFFFFL) * (k2 >>> 32);
        a3 += d2 + (k3 & 0xFFFFFFFFL) * (k3 >>> 32);
        a4 += d5 + (k4 & 0xFFFFFFFFL) * (k4 >>> 32);
        a5 += d4 + (k5 & 0xFFFFFFFFL) * (k5 >>> 32);
        a6 += d7 + (k6 & 0xFFFFFFFFL) * (k6 >>> 32);
        a7 += d6 + (k7 & 0xFFFFFFFFL) * (k7 >>> 32);

        long result = len * PRIME64_1;
        result += mix2Accs(a0, a1, 11);
        result += mix2Accs(a2, a3, 27);
        result += mix2Accs(a4, a5, 43);
        result += mix2Accs(a6, a7, 59);
        return xxh3Avalanche(result);
    }

    private static long scrambleLane(long x, int secOff) {
        x ^= (x >>> 47);
        x ^= secret64(secOff);
        return x * PRIME32_1;
    }

    private static long mix2Accs(long lhs, long rhs, int secOff) {
        return mul128Fold64(lhs ^ secret64(secOff), rhs ^ secret64(secOff + 8));
    }

    private static long mix16B(byte[] input, int inOff, int secOff) {
        long lo = readLE64(input, inOff) ^ secret64(secOff);
        long hi = readLE64(input, inOff + 8) ^ secret64(secOff + 8);
        return mul128Fold64(lo, hi);
    }

    private static long mul128Fold64(long lhs, long rhs) {
        return (lhs * rhs) ^ Math.unsignedMultiplyHigh(lhs, rhs);
    }

    private static long xxh64Avalanche(long h) {
        h ^= h >>> 33;
        h *= PRIME64_2;
        h ^= h >>> 29;
        h *= PRIME64_3;
        return h ^ (h >>> 32);
    }

    private static long xxh3Avalanche(long h) {
        h ^= h >>> 37;
        h *= PRIME_MX1;
        return h ^ (h >>> 32);
    }

    private static long rrmxmx(long h64, int len) {
        h64 ^= Long.rotateLeft(h64, 49) ^ Long.rotateLeft(h64, 24);
        h64 *= PRIME_MX2;
        h64 ^= (h64 >>> 35) + len;
        h64 *= PRIME_MX2;
        return h64 ^ (h64 >>> 28);
    }

    private static long readLE64(byte[] buf, int off) {
        return (long) LE_LONG.get(buf, off);
    }

    private static long readLE32u(byte[] buf, int off) {
        return ((int) LE_INT.get(buf, off)) & 0xFFFFFFFFL;
    }

    private static long secret64(int off) {
        return (long) LE_LONG.get(DEFAULT_SECRET, off);
    }

    private static long secret32u(int off) {
        return ((int) LE_INT.get(DEFAULT_SECRET, off)) & 0xFFFFFFFFL;
    }
}
