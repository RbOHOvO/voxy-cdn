package dev.vox.lss.common.cdn;

import dev.vox.lss.common.wire.WireBytes;
import dev.vox.lss.common.wire.WireFormatException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Stateless v22 binary WebSocket tunnel framing codec ({@code VERSION = 22}) between backend
 * sub-servers (NeoForge / Paper) and Velocity Bridge.
 *
 * <p>Consists of <b>8 frame types</b> (backward-compatible with single-frame {@link BlobResp}):
 * <ol>
 *   <li>{@link HelloAuth}: SubServer → Bridge mutually authenticated handshake;</li>
 *   <li>{@link HelloAck}: Bridge → SubServer handshake acknowledgment carrying {@code cdnPublicBaseUrl};</li>
 *   <li>{@link Heartbeat}: bidirectional keep-alive;</li>
 *   <li>{@link BlobReq}: Bridge → SubServer origin pull for {@code .v22r} ({@code kind=0}) or {@code .v22c} ({@code kind=1});</li>
 *   <li>{@link BlobResp}: SubServer → Bridge single-frame immutable bytes (used for {@code <= 256 KiB} blobs and legacy peers);</li>
 *   <li>{@link BlobNotFound}: SubServer → Bridge miss or overload signal;</li>
 *   <li>{@link BlobChunk}: SubServer → Bridge {@code 256 KiB} streaming slice eliminating multi-MiB head-of-line blocking;</li>
 *   <li>{@link BlobCancel}: Bridge → SubServer abort signal sent on 10s origin timeout or HTTP client disconnect.</li>
 * </ol>
 */
public final class TunnelWireCodec {
    public static final int VERSION = 22;
    public static final int PRE_AUTH_MAX_FRAME_BYTES = 4096;
    public static final int MAX_FRAME_BYTES = V22Codec.MAX_WIRE_BYTES + 4096;
    /** Streaming slice size (256 KiB) for multi-chunk {@link BlobChunk} transfers. */
    public static final int BLOB_CHUNK_BYTES = 256 * 1024;

    public static final byte TYPE_HELLO_AUTH = 1;
    public static final byte TYPE_HELLO_ACK = 2;
    public static final byte TYPE_HEARTBEAT = 3;
    public static final byte TYPE_BLOB_REQ = 4;
    public static final byte TYPE_BLOB_RESP = 5;
    public static final byte TYPE_BLOB_NOT_FOUND = 6;
    public static final byte TYPE_BLOB_CHUNK = 7;
    public static final byte TYPE_BLOB_CANCEL = 8;

    private static final String HMAC_ALGO = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final SecureRandom RNG = new SecureRandom();

    private TunnelWireCodec() {}

    public sealed interface Frame permits
            HelloAuth, HelloAck, Heartbeat, BlobReq, BlobResp, BlobNotFound, BlobChunk, BlobCancel {}

    public record HelloAuth(
            CdnIdentity identity,
            long timestampSec,
            String nonce,
            String hmacHex
    ) implements Frame {
        public HelloAuth {
            Objects.requireNonNull(identity, "identity");
            Objects.requireNonNull(nonce, "nonce");
            Objects.requireNonNull(hmacHex, "hmacHex");
        }
    }

    public record HelloAck(
            boolean accepted,
            String message,
            String ackNonce,
            String ackHmacHex,
            String cdnPublicBaseUrl,
            boolean cdnRequired
    ) implements Frame {
        public HelloAck {
            message = message == null ? "" : message;
            ackNonce = ackNonce == null ? "" : ackNonce;
            ackHmacHex = ackHmacHex == null ? "" : ackHmacHex;
            cdnPublicBaseUrl = cdnPublicBaseUrl == null ? "" : cdnPublicBaseUrl;
        }

        public static HelloAck rejected(String reason) {
            return new HelloAck(false, reason, "", "", "", true);
        }
    }

    public record Heartbeat(long epochMillis) implements Frame {}

    /**
     * Origin pull request over the tunnel.
     * For {@link V22Codec#KIND_BASE}, {@code (x, z)} is {@code (regionX, regionZ)} (16×16 coords);
     * for {@link V22Codec#KIND_DELTA}, {@code (x, z)} is {@code (chunkX, chunkZ)}.
     */
    public record BlobReq(
            long requestId,
            byte kind,
            String dimKey,
            int x,
            int z,
            long hash64
    ) implements Frame {
        public BlobReq {
            if (kind != V22Codec.KIND_BASE && kind != V22Codec.KIND_DELTA) {
                throw new IllegalArgumentException("Invalid blob kind: " + kind);
            }
            if (dimKey == null || dimKey.isBlank() || dimKey.length() > 256) {
                throw new IllegalArgumentException("Invalid dimKey");
            }
            if (kind == V22Codec.KIND_BASE) {
                CdnUrlSchema.validateBaseRegion(x, z);
            } else {
                CdnUrlSchema.validateChunk(x, z);
            }
            if (hash64 == 0L) {
                throw new IllegalArgumentException("hash64 must be non-zero");
            }
        }
    }

    public record BlobResp(
            long requestId,
            long hash64,
            byte[] wireBytes
    ) implements Frame {
        public BlobResp {
            if (hash64 == 0L) {
                throw new IllegalArgumentException("hash64 must be non-zero");
            }
            if (wireBytes == null || wireBytes.length < V22Codec.HEADER_BYTES || wireBytes.length > V22Codec.MAX_WIRE_BYTES) {
                throw new IllegalArgumentException("Invalid wireBytes length");
            }
        }
    }

    public record BlobNotFound(
            long requestId,
            boolean overloaded
    ) implements Frame {}

    /**
     * Streaming slice (up to {@link #BLOB_CHUNK_BYTES} = 256 KiB) of an immutable v22 blob response,
     * allowing {@link Heartbeat}, {@link BlobNotFound}, and {@link BlobCancel} frames to interleave
     * between slices without multi-MiB head-of-line blocking or 3x full-blob heap copies.
     */
    public record BlobChunk(
            long requestId,
            long hash64,
            int totalLength,
            int chunkIndex,
            int byteOffset,
            boolean isLast,
            byte[] chunkBytes
    ) implements Frame {
        public BlobChunk {
            if (hash64 == 0L) {
                throw new IllegalArgumentException("hash64 must be non-zero");
            }
            if (totalLength < V22Codec.HEADER_BYTES || totalLength > V22Codec.MAX_WIRE_BYTES) {
                throw new IllegalArgumentException("Invalid totalLength: " + totalLength);
            }
            if (chunkIndex < 0 || byteOffset < 0) {
                throw new IllegalArgumentException("Negative chunkIndex or byteOffset");
            }
            if (chunkBytes == null || chunkBytes.length == 0 || chunkBytes.length > BLOB_CHUNK_BYTES) {
                throw new IllegalArgumentException("Invalid chunkBytes length");
            }
            if (byteOffset > totalLength - chunkBytes.length) {
                throw new IllegalArgumentException("BlobChunk exceeds totalLength");
            }
            if (isLast && (byteOffset + chunkBytes.length != totalLength)) {
                throw new IllegalArgumentException("Final BlobChunk must end at totalLength");
            }
            if (!isLast && (byteOffset + chunkBytes.length >= totalLength)) {
                throw new IllegalArgumentException("Non-final BlobChunk reached totalLength");
            }
        }
    }

    /** Bridge → SubServer cancellation signal sent on 10s origin-pull timeout or HTTP client disconnect. */
    public record BlobCancel(long requestId) implements Frame {}

    public static int blobRespHeaderSize(int wireLength) {
        return 2 + 8 + 8 + WireBytes.varIntSize(wireLength);
    }

    public static int blobRespEncodedSize(int wireLength) {
        return blobRespHeaderSize(wireLength) + wireLength;
    }

    /**
     * Writes the exact {@link BlobResp} frame header into {@code dest[offset..)} with zero intermediate
     * buffer allocation, returning the byte index immediately following the header where payload bytes begin.
     */
    public static int writeBlobRespHeader(
            byte[] dest, int offset, long requestId, long hash64, int wireLength) {
        if (hash64 == 0L || wireLength < V22Codec.HEADER_BYTES || wireLength > V22Codec.MAX_WIRE_BYTES) {
            throw new IllegalArgumentException("Invalid BlobResp header arguments");
        }
        int p = offset;
        dest[p++] = VERSION;
        dest[p++] = TYPE_BLOB_RESP;
        p = putLongBE(dest, p, requestId);
        p = putLongBE(dest, p, hash64);
        p = putVarInt(dest, p, wireLength);
        return p;
    }

    public static int blobChunkHeaderSize(int totalLength, int chunkIndex, int byteOffset, int chunkLength) {
        return 2 + 8 + 8
                + WireBytes.varIntSize(totalLength)
                + WireBytes.varIntSize(chunkIndex)
                + WireBytes.varIntSize(byteOffset)
                + 1
                + WireBytes.varIntSize(chunkLength);
    }

    public static long computeTotalChunkedFrameBytes(int totalLength) {
        if (totalLength < V22Codec.HEADER_BYTES || totalLength > V22Codec.MAX_WIRE_BYTES) {
            throw new IllegalArgumentException("Invalid totalLength: " + totalLength);
        }
        long sum = 0L;
        int idx = 0;
        for (int off = 0; off < totalLength; off += BLOB_CHUNK_BYTES, idx++) {
            int slice = Math.min(BLOB_CHUNK_BYTES, totalLength - off);
            sum += blobChunkHeaderSize(totalLength, idx, off, slice) + slice;
        }
        return sum;
    }

    /**
     * Writes the exact {@link BlobChunk} frame header into {@code dest[offset..)} with zero intermediate
     * buffer allocation, returning the byte index immediately following the header where chunk bytes begin.
     */
    public static int writeBlobChunkHeader(
            byte[] dest,
            int offset,
            long requestId,
            long hash64,
            int totalLength,
            int chunkIndex,
            int byteOffset,
            boolean isLast,
            int chunkLength) {
        if (hash64 == 0L
                || totalLength < V22Codec.HEADER_BYTES
                || totalLength > V22Codec.MAX_WIRE_BYTES
                || chunkIndex < 0
                || byteOffset < 0
                || chunkLength <= 0
                || chunkLength > BLOB_CHUNK_BYTES
                || byteOffset > totalLength - chunkLength
                || (isLast && byteOffset + chunkLength != totalLength)
                || (!isLast && byteOffset + chunkLength >= totalLength)) {
            throw new IllegalArgumentException("Invalid BlobChunk header arguments");
        }
        int p = offset;
        dest[p++] = VERSION;
        dest[p++] = TYPE_BLOB_CHUNK;
        p = putLongBE(dest, p, requestId);
        p = putLongBE(dest, p, hash64);
        p = putVarInt(dest, p, totalLength);
        p = putVarInt(dest, p, chunkIndex);
        p = putVarInt(dest, p, byteOffset);
        dest[p++] = (byte) (isLast ? 1 : 0);
        p = putVarInt(dest, p, chunkLength);
        return p;
    }

    private static int putLongBE(byte[] dest, int offset, long v) {
        for (int i = 7; i >= 0; i--) {
            dest[offset + (7 - i)] = (byte) (v >>> (8 * i));
        }
        return offset + 8;
    }

    private static int putVarInt(byte[] dest, int offset, int value) {
        int p = offset;
        while ((value & ~0x7F) != 0) {
            dest[p++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        dest[p++] = (byte) value;
        return p;
    }

    public static byte[] encode(Frame frame) {
        if (frame == null) {
            throw new WireFormatException("Tunnel frame must not be null");
        }
        int cap = 128;
        if (frame instanceof BlobResp r) {
            cap = blobRespEncodedSize(r.wireBytes().length);
        } else if (frame instanceof BlobChunk c) {
            cap = blobChunkHeaderSize(c.totalLength(), c.chunkIndex(), c.byteOffset(), c.chunkBytes().length)
                    + c.chunkBytes().length;
        }
        WireBytes.Writer w = new WireBytes.Writer(cap);
        w.writeByte(VERSION);
        if (frame instanceof HelloAuth f) {
            w.writeByte(TYPE_HELLO_AUTH);
            f.identity().writeTo(w);
            w.writeLong(f.timestampSec());
            w.writeUtf(f.nonce(), 128);
            w.writeUtf(f.hmacHex(), 128);
        } else if (frame instanceof HelloAck f) {
            w.writeByte(TYPE_HELLO_ACK);
            w.writeByte(f.accepted() ? 1 : 0);
            w.writeUtf(f.message(), 256);
            w.writeUtf(f.ackNonce(), 128);
            w.writeUtf(f.ackHmacHex(), 128);
            w.writeUtf(f.cdnPublicBaseUrl(), 512);
            w.writeByte(f.cdnRequired() ? 1 : 0);
        } else if (frame instanceof Heartbeat f) {
            w.writeByte(TYPE_HEARTBEAT);
            w.writeLong(f.epochMillis());
        } else if (frame instanceof BlobReq f) {
            w.writeByte(TYPE_BLOB_REQ);
            w.writeLong(f.requestId());
            w.writeByte(f.kind());
            w.writeUtf(f.dimKey(), 256);
            V22Codec.writeZigZag(w, f.x());
            V22Codec.writeZigZag(w, f.z());
            w.writeLong(f.hash64());
        } else if (frame instanceof BlobResp f) {
            w.writeByte(TYPE_BLOB_RESP);
            w.writeLong(f.requestId());
            w.writeLong(f.hash64());
            w.writeVarInt(f.wireBytes().length);
            w.writeBytes(f.wireBytes());
        } else if (frame instanceof BlobNotFound f) {
            w.writeByte(TYPE_BLOB_NOT_FOUND);
            w.writeLong(f.requestId());
            w.writeByte(f.overloaded() ? 1 : 0);
        } else if (frame instanceof BlobChunk f) {
            w.writeByte(TYPE_BLOB_CHUNK);
            w.writeLong(f.requestId());
            w.writeLong(f.hash64());
            w.writeVarInt(f.totalLength());
            w.writeVarInt(f.chunkIndex());
            w.writeVarInt(f.byteOffset());
            w.writeByte(f.isLast() ? 1 : 0);
            w.writeVarInt(f.chunkBytes().length);
            w.writeBytes(f.chunkBytes());
        } else if (frame instanceof BlobCancel f) {
            w.writeByte(TYPE_BLOB_CANCEL);
            w.writeLong(f.requestId());
        }
        return w.toByteArray();
    }

    public static Frame decode(byte[] data) {
        if (data == null) {
            throw new WireFormatException("Tunnel frame length invalid");
        }
        return decode(data, 0, data.length);
    }

    public static Frame decode(byte[] data, int offset, int length) {
        if (data == null || offset < 0 || length < 2 || length > MAX_FRAME_BYTES || offset > data.length - length) {
            throw new WireFormatException("Tunnel frame length invalid");
        }
        WireBytes.Reader r = new WireBytes.Reader(data, offset, offset + length);
        int ver = r.readUnsignedByte();
        if (ver != VERSION) {
            throw new WireFormatException("Unsupported tunnel version: " + ver);
        }
        int type = r.readUnsignedByte();
        Frame out;
        try {
            out = switch (type) {
                case TYPE_HELLO_AUTH -> new HelloAuth(
                        CdnIdentity.readFrom(r),
                        r.readLong(),
                        r.readUtf(128),
                        r.readUtf(128));
                case TYPE_HELLO_ACK -> {
                    int acc = r.readUnsignedByte();
                    if (acc != 0 && acc != 1) throw new WireFormatException("Invalid accepted flag: " + acc);
                    String msg = r.readUtf(256);
                    String ackNonce = r.readUtf(128);
                    String ackMac = r.readUtf(128);
                    String cdnUrl = r.readUtf(512);
                    int cdnReq = r.readUnsignedByte();
                    if (cdnReq != 0 && cdnReq != 1) throw new WireFormatException("Invalid cdnRequired flag: " + cdnReq);
                    yield new HelloAck(acc == 1, msg, ackNonce, ackMac, cdnUrl, cdnReq == 1);
                }
                case TYPE_HEARTBEAT -> new Heartbeat(r.readLong());
                case TYPE_BLOB_REQ -> {
                    long reqId = r.readLong();
                    byte kind = (byte) r.readUnsignedByte();
                    String dim = r.readUtf(256);
                    int x = V22Codec.readZigZag(r);
                    int z = V22Codec.readZigZag(r);
                    long hash64 = r.readLong();
                    yield new BlobReq(reqId, kind, dim, x, z, hash64);
                }
                case TYPE_BLOB_RESP -> {
                    long reqId = r.readLong();
                    long hash64 = r.readLong();
                    int len = r.readVarIntCount("blob bytes");
                    if (len < V22Codec.HEADER_BYTES || len > V22Codec.MAX_WIRE_BYTES || len > r.remaining()) {
                        throw new WireFormatException("BlobResp wireBytes out of bounds: " + len);
                    }
                    yield new BlobResp(reqId, hash64, r.readBytes(len));
                }
                case TYPE_BLOB_NOT_FOUND -> {
                    long reqId = r.readLong();
                    int ov = r.readUnsignedByte();
                    if (ov != 0 && ov != 1) throw new WireFormatException("Invalid overloaded flag: " + ov);
                    yield new BlobNotFound(reqId, ov == 1);
                }
                case TYPE_BLOB_CHUNK -> {
                    long reqId = r.readLong();
                    long hash64 = r.readLong();
                    int totalLen = r.readVarIntCount("BlobChunk totalLength");
                    int chunkIdx = r.readVarIntCount("BlobChunk chunkIndex");
                    int byteOff = r.readVarIntCount("BlobChunk byteOffset");
                    int lastFlag = r.readUnsignedByte();
                    if (lastFlag != 0 && lastFlag != 1) {
                        throw new WireFormatException("Invalid BlobChunk isLast flag: " + lastFlag);
                    }
                    int chunkLen = r.readVarIntCount("BlobChunk chunkBytes");
                    if (chunkLen <= 0 || chunkLen > BLOB_CHUNK_BYTES || chunkLen > r.remaining()) {
                        throw new WireFormatException("BlobChunk chunkBytes out of bounds: " + chunkLen);
                    }
                    yield new BlobChunk(reqId, hash64, totalLen, chunkIdx, byteOff, lastFlag == 1, r.readBytes(chunkLen));
                }
                case TYPE_BLOB_CANCEL -> new BlobCancel(r.readLong());
                default -> throw new WireFormatException("Unknown tunnel frame type: " + type);
            };
        } catch (IllegalArgumentException badArg) {
            throw new WireFormatException(badArg.getMessage());
        }
        if (r.remaining() != 0) {
            throw new WireFormatException("Trailing bytes in tunnel frame: " + r.remaining());
        }
        return out;
    }

    public static String randomNonce(int numBytes) {
        byte[] b = new byte[Math.max(8, numBytes)];
        RNG.nextBytes(b);
        return B64_URL.encodeToString(b);
    }

    public static String computeHelloHmacHex(
            byte[] sharedSecret, CdnIdentity id, long timestampSec, String nonce) {
        String msg = "tunnel-hello-v" + VERSION + "|" + id.canonicalSigningPayload() + "|" + timestampSec + "|" + nonce;
        return hmacSha256Hex(sharedSecret, msg);
    }

    public static boolean verifyHelloHmac(
            byte[] sharedSecret, HelloAuth hello, long nowEpochSec, long maxSkewSec) {
        if (sharedSecret == null || sharedSecret.length == 0 || hello == null
                || hello.nonce().isEmpty() || hello.nonce().length() > 128) {
            return false;
        }
        if (Math.abs(nowEpochSec - hello.timestampSec()) > maxSkewSec) {
            return false;
        }
        String expected = computeHelloHmacHex(sharedSecret, hello.identity(), hello.timestampSec(), hello.nonce());
        return constantTimeEqualsAscii(expected, hello.hmacHex());
    }

    public static String computeHelloAckHmacHex(
            byte[] sharedSecret,
            CdnIdentity id,
            String helloNonce,
            String ackNonce,
            boolean accepted,
            String cdnPublicBaseUrl,
            boolean cdnRequired) {
        String msg = "tunnel-ack-v" + VERSION + "|" + id.canonicalSigningPayload()
                + "|" + helloNonce + "|" + ackNonce
                + "|" + (accepted ? "1" : "0")
                + "|" + (cdnPublicBaseUrl == null ? "" : cdnPublicBaseUrl)
                + "|" + (cdnRequired ? "1" : "0");
        return hmacSha256Hex(sharedSecret, msg);
    }

    public static boolean verifyHelloAckHmac(
            byte[] sharedSecret, CdnIdentity id, String helloNonce, HelloAck ack) {
        if (sharedSecret == null || sharedSecret.length == 0 || ack == null
                || ack.ackNonce().isEmpty() || ack.ackHmacHex().isEmpty()) {
            return false;
        }
        String expected = computeHelloAckHmacHex(
                sharedSecret, id, helloNonce, ack.ackNonce(),
                ack.accepted(), ack.cdnPublicBaseUrl(), ack.cdnRequired());
        return constantTimeEqualsAscii(expected, ack.ackHmacHex());
    }

    /** Constant-time static secret comparison (also usable by Bridge for optional {@code X-MCTG-Origin-Secret}). */
    public static boolean constantTimeEqualsAscii(String expected, String provided) {
        if (expected == null || provided == null) return false;
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }

    private static String hmacSha256Hex(byte[] key, String message) {
        if (key == null || key.length == 0) {
            throw new IllegalArgumentException("Tunnel shared secret must not be empty");
        }
        try {
            Mac mac = Mac.getInstance(HMAC_ALGO);
            mac.init(new SecretKeySpec(key, HMAC_ALGO));
            return HEX.formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 failed", e);
        }
    }
}
