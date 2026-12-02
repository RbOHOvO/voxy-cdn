package dev.vox.lss.common.cdn;

import dev.vox.lss.common.wire.WireBytes;
import dev.vox.lss.common.wire.WireFormatException;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Compact binary Minecraft control-plane wire codec ({@code VERSION = 22}) shared by
 * Velocity Bridge, NeoForge (client &amp; server), and Paper:
 * <ol>
 *   <li>{@link CanonicalIdentityMsg}: Configuration/Play world identity binding so Voxy opens
 *       {@code .voxy/saves/mctg_...} deterministically without Ed25519 overhead;</li>
 *   <li>{@link SyncBootstrap}: delivers CDN base URL, concurrency cap, and {@code cdnRequired}
 *       for plain-HTTP content-addressed pulls;</li>
 *   <li>{@link ClientViewSync}: C2S view-radius announcement driving spatial push culling and
 *       server-authoritative on-demand scheduling;</li>
 *   <li>{@link RegionBaselineBatch}: S2C baseline of flushed 16×16 {@code baseHash64} + active
 *       1×1 {@code deltaHashes64} for newly entered regions;</li>
 *   <li>{@link Beat15sUpdate}: S2C 15-second beat carrying ONLY already-flushed-on-disk Deltas
 *       and 64-threshold {@link BaseMergeItem}s (enabling 0-byte client Base fast-forward).</li>
 * </ol>
 *
 * <p>All content hashes are transmitted directly as 8-byte binary {@code long}s (50% smaller than hex UTF-8).
 */
public final class BridgeControlWire {
    public static final int VERSION = 22;
    public static final int MAX_CONTROL_BYTES = 262_144;
    public static final int MAX_REGIONS_PER_BATCH = 4096;
    public static final int MAX_DELTAS_PER_BEAT = 16_384;
    public static final int MAX_MERGES_PER_BEAT = 1024;
    public static final int MAX_VIEW_RADIUS_CHUNKS = 4096;
    /**
     * Non-zero sentinel hash placed in {@link BaseMergeItem#absorbedHashes64()} when a Base update
     * carries slot revocations (e.g. same-beat compaction + cold Base batch, or cold Base with 2-beat
     * inactive delta history) that MUST revoke client deltas and force a fresh {@code .v22r} fetch
     * instead of 0-byte fast-forwarding.
     */
    public static final long REVOKED_SLOT_SENTINEL_HASH = -1L;

    public static final String CHANNEL_IDENTITY_CONFIG = "vssmctg:identity_cfg";
    public static final String CHANNEL_BRIDGE_CTRL = "vssmctg:bridge_ctrl";
    public static final String CHANNEL_LOD_SYNC = CHANNEL_BRIDGE_CTRL;

    public static final byte MSG_CANONICAL_IDENTITY = 1;
    public static final byte MSG_SYNC_BOOTSTRAP = 2;
    public static final byte MSG_CLIENT_VIEW_SYNC = 3;
    public static final byte MSG_REGION_BASELINE_BATCH = 4;
    public static final byte MSG_BEAT_15S_UPDATE = 5;

    private BridgeControlWire() {}

    public sealed interface ControlMessage permits
            CanonicalIdentityMsg, SyncBootstrap, ClientViewSync, RegionBaselineBatch, Beat15sUpdate {}

    public record CanonicalIdentityMsg(
            CdnIdentity identity,
            long switchGeneration
    ) implements ControlMessage {
        public CanonicalIdentityMsg {
            Objects.requireNonNull(identity, "identity");
            if (switchGeneration < 0L) {
                throw new IllegalArgumentException("switchGeneration must be >= 0");
            }
        }

        public CanonicalIdentityMsg(CdnIdentity identity) {
            this(identity, 0L);
        }
    }

    public record SyncBootstrap(
            CdnIdentity identity,
            long switchGeneration,
            String cdnBaseUrl,
            int maxConcurrentStreams,
            boolean cdnRequired
    ) implements ControlMessage {
        public SyncBootstrap {
            Objects.requireNonNull(identity, "identity");
            Objects.requireNonNull(cdnBaseUrl, "cdnBaseUrl");
            if (switchGeneration < 0L) {
                throw new IllegalArgumentException("switchGeneration must be >= 0");
            }
            maxConcurrentStreams = Math.clamp(maxConcurrentStreams, 1, 64);
        }
    }

    public record ClientViewSync(
            String dimKey,
            int desiredRadiusChunks
    ) implements ControlMessage {
        public ClientViewSync {
            if (dimKey == null || dimKey.isBlank() || dimKey.length() > 256) {
                throw new IllegalArgumentException("Invalid dimKey");
            }
            if (desiredRadiusChunks < 0 || desiredRadiusChunks > MAX_VIEW_RADIUS_CHUNKS) {
                throw new IllegalArgumentException("desiredRadiusChunks out of bounds: " + desiredRadiusChunks);
            }
        }
    }

    public record RegionSnap(
            int regionX,
            int regionZ,
            long baseHash64,
            short[] deltaIndices,
            long[] deltaHashes64
    ) {
        public RegionSnap {
            CdnUrlSchema.validateBaseRegion(regionX, regionZ);
            deltaIndices = deltaIndices == null ? new short[0] : deltaIndices.clone();
            deltaHashes64 = deltaHashes64 == null ? new long[0] : deltaHashes64.clone();
            validateSlotPairs(deltaIndices, deltaHashes64);
        }
    }

    public record RegionBaselineBatch(
            String dimKey,
            List<RegionSnap> regions
    ) implements ControlMessage {
        public RegionBaselineBatch {
            if (dimKey == null || dimKey.isBlank() || dimKey.length() > 256) {
                throw new IllegalArgumentException("Invalid dimKey");
            }
            regions = regions == null ? List.of() : List.copyOf(regions);
            if (regions.size() > MAX_REGIONS_PER_BATCH) {
                throw new IllegalArgumentException("Too many regions in batch: " + regions.size());
            }
        }
    }

    public record DeltaItem(int chunkX, int chunkZ, long colHash64) {
        public DeltaItem {
            CdnUrlSchema.validateChunk(chunkX, chunkZ);
            if (colHash64 == 0L) {
                throw new IllegalArgumentException("colHash64 must be non-zero");
            }
        }
    }

    public record BaseMergeItem(
            int regionX,
            int regionZ,
            long oldBaseHash64,
            long newBaseHash64,
            short[] absorbedIndices,
            long[] absorbedHashes64
    ) {
        public BaseMergeItem {
            CdnUrlSchema.validateBaseRegion(regionX, regionZ);
            if (newBaseHash64 == 0L) {
                throw new IllegalArgumentException("newBaseHash64 must be non-zero");
            }
            absorbedIndices = absorbedIndices == null ? new short[0] : absorbedIndices.clone();
            absorbedHashes64 = absorbedHashes64 == null ? new long[0] : absorbedHashes64.clone();
            validateSlotPairs(absorbedIndices, absorbedHashes64);
        }
    }

    public record Beat15sUpdate(
            String dimKey,
            List<DeltaItem> deltas,
            List<BaseMergeItem> merges
    ) implements ControlMessage {
        public Beat15sUpdate {
            if (dimKey == null || dimKey.isBlank() || dimKey.length() > 256) {
                throw new IllegalArgumentException("Invalid dimKey");
            }
            deltas = deltas == null ? List.of() : List.copyOf(deltas);
            merges = merges == null ? List.of() : List.copyOf(merges);
            if (deltas.size() > MAX_DELTAS_PER_BEAT || merges.size() > MAX_MERGES_PER_BEAT) {
                throw new IllegalArgumentException("Beat15sUpdate exceeds item bounds");
            }
        }
    }

    private static void validateSlotPairs(short[] indices, long[] hashes) {
        if (indices.length != hashes.length || indices.length > CdnUrlSchema.COLUMNS_PER_BASE) {
            throw new IllegalArgumentException("Invalid slot pair lengths: " + indices.length + "/" + hashes.length);
        }
        for (int i = 0; i < indices.length; i++) {
            if (indices[i] < 0 || indices[i] >= CdnUrlSchema.COLUMNS_PER_BASE) {
                throw new IllegalArgumentException("Local slot index out of 0..255: " + indices[i]);
            }
            if (hashes[i] == 0L) {
                throw new IllegalArgumentException("Delta hash at index " + i + " must be non-zero");
            }
        }
    }

    public static byte[] encode(ControlMessage msg) {
        if (msg == null) {
            throw new WireFormatException("ControlMessage must not be null");
        }
        WireBytes.Writer w = new WireBytes.Writer(256);
        w.writeByte(VERSION);
        if (msg instanceof CanonicalIdentityMsg m) {
            w.writeByte(MSG_CANONICAL_IDENTITY);
            m.identity().writeTo(w);
            w.writeLong(m.switchGeneration());
        } else if (msg instanceof SyncBootstrap m) {
            w.writeByte(MSG_SYNC_BOOTSTRAP);
            m.identity().writeTo(w);
            w.writeLong(m.switchGeneration());
            w.writeUtf(m.cdnBaseUrl(), 512);
            w.writeVarInt(m.maxConcurrentStreams());
            w.writeByte(m.cdnRequired() ? 1 : 0);
        } else if (msg instanceof ClientViewSync m) {
            w.writeByte(MSG_CLIENT_VIEW_SYNC);
            w.writeUtf(m.dimKey(), 256);
            w.writeVarInt(m.desiredRadiusChunks());
        } else if (msg instanceof RegionBaselineBatch m) {
            w.writeByte(MSG_REGION_BASELINE_BATCH);
            w.writeUtf(m.dimKey(), 256);
            w.writeVarInt(m.regions().size());
            for (RegionSnap snap : m.regions()) {
                V22Codec.writeZigZag(w, snap.regionX());
                V22Codec.writeZigZag(w, snap.regionZ());
                w.writeLong(snap.baseHash64());
                writeSlotPairs(w, snap.deltaIndices, snap.deltaHashes64);
            }
        } else if (msg instanceof Beat15sUpdate m) {
            w.writeByte(MSG_BEAT_15S_UPDATE);
            w.writeUtf(m.dimKey(), 256);
            w.writeVarInt(m.deltas().size());
            for (DeltaItem d : m.deltas()) {
                V22Codec.writeZigZag(w, d.chunkX());
                V22Codec.writeZigZag(w, d.chunkZ());
                w.writeLong(d.colHash64());
            }
            w.writeVarInt(m.merges().size());
            for (BaseMergeItem bm : m.merges()) {
                V22Codec.writeZigZag(w, bm.regionX());
                V22Codec.writeZigZag(w, bm.regionZ());
                w.writeLong(bm.oldBaseHash64());
                w.writeLong(bm.newBaseHash64());
                writeSlotPairs(w, bm.absorbedIndices, bm.absorbedHashes64);
            }
        }
        byte[] out = w.toByteArray();
        if (out.length > MAX_CONTROL_BYTES) {
            throw new WireFormatException("Encoded BridgeControlWire message exceeds MAX_CONTROL_BYTES: " + out.length);
        }
        return out;
    }

    public static ControlMessage decode(byte[] data) {
        if (data == null || data.length < 2 || data.length > MAX_CONTROL_BYTES) {
            throw new WireFormatException("Invalid bridge control message length");
        }
        WireBytes.Reader r = new WireBytes.Reader(data);
        if (r.readUnsignedByte() != VERSION) {
            throw new WireFormatException("Unsupported bridge control version");
        }
        int type = r.readUnsignedByte();
        ControlMessage out;
        try {
            out = switch (type) {
                case MSG_CANONICAL_IDENTITY -> new CanonicalIdentityMsg(CdnIdentity.readFrom(r), r.readLong());
                case MSG_SYNC_BOOTSTRAP -> {
                    CdnIdentity id = CdnIdentity.readFrom(r);
                    long gen = r.readLong();
                    String url = r.readUtf(512);
                    int streams = r.readVarIntCount("maxConcurrentStreams");
                    int reqByte = r.readUnsignedByte();
                    if (reqByte != 0 && reqByte != 1) {
                        throw new WireFormatException("Invalid boolean byte for cdnRequired: " + reqByte);
                    }
                    yield new SyncBootstrap(id, gen, url, streams, reqByte == 1);
                }
                case MSG_CLIENT_VIEW_SYNC -> {
                    String dim = r.readUtf(256);
                    int radius = r.readVarIntCount("desiredRadiusChunks");
                    yield new ClientViewSync(dim, radius);
                }
                case MSG_REGION_BASELINE_BATCH -> {
                    String dim = r.readUtf(256);
                    int count = r.readVarIntCount("regions");
                    if (count > MAX_REGIONS_PER_BATCH || count * 11L > r.remaining()) {
                        throw new WireFormatException("RegionBaselineBatch count out of bounds: " + count);
                    }
                    List<RegionSnap> list = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        int rx = V22Codec.readZigZag(r);
                        int rz = V22Codec.readZigZag(r);
                        long baseHash = r.readLong();
                        SlotPairs sp = readSlotPairs(r);
                        list.add(new RegionSnap(rx, rz, baseHash, sp.indices, sp.hashes));
                    }
                    yield new RegionBaselineBatch(dim, list);
                }
                case MSG_BEAT_15S_UPDATE -> {
                    String dim = r.readUtf(256);
                    int dCount = r.readVarIntCount("deltas");
                    if (dCount > MAX_DELTAS_PER_BEAT || dCount * 10L > r.remaining()) {
                        throw new WireFormatException("Beat15sUpdate delta count out of bounds: " + dCount);
                    }
                    List<DeltaItem> deltas = new ArrayList<>(dCount);
                    for (int i = 0; i < dCount; i++) {
                        int cx = V22Codec.readZigZag(r);
                        int cz = V22Codec.readZigZag(r);
                        long h = r.readLong();
                        deltas.add(new DeltaItem(cx, cz, h));
                    }
                    int mCount = r.readVarIntCount("merges");
                    if (mCount > MAX_MERGES_PER_BEAT || mCount * 19L > r.remaining()) {
                        throw new WireFormatException("Beat15sUpdate merge count out of bounds: " + mCount);
                    }
                    List<BaseMergeItem> merges = new ArrayList<>(mCount);
                    for (int i = 0; i < mCount; i++) {
                        int rx = V22Codec.readZigZag(r);
                        int rz = V22Codec.readZigZag(r);
                        long oldB = r.readLong();
                        long newB = r.readLong();
                        SlotPairs sp = readSlotPairs(r);
                        merges.add(new BaseMergeItem(rx, rz, oldB, newB, sp.indices, sp.hashes));
                    }
                    yield new Beat15sUpdate(dim, deltas, merges);
                }
                default -> throw new WireFormatException("Unknown bridge control message type: " + type);
            };
        } catch (IllegalArgumentException badArg) {
            throw new WireFormatException(badArg.getMessage());
        }
        if (r.remaining() != 0) {
            throw new WireFormatException("Trailing bytes in bridge control message: " + r.remaining());
        }
        return out;
    }

    private record SlotPairs(short[] indices, long[] hashes) {}

    private static void writeSlotPairs(WireBytes.Writer w, short[] indices, long[] hashes) {
        w.writeVarInt(indices.length);
        for (int i = 0; i < indices.length; i++) {
            w.writeByte(indices[i] & 0xFF);
            w.writeLong(hashes[i]);
        }
    }

    private static SlotPairs readSlotPairs(WireBytes.Reader r) {
        int n = r.readVarIntCount("slotCount");
        if (n > CdnUrlSchema.COLUMNS_PER_BASE || (long) n * 9L > r.remaining()) {
            throw new WireFormatException("Slot pair count out of bounds: " + n);
        }
        short[] indices = new short[n];
        long[] hashes = new long[n];
        for (int i = 0; i < n; i++) {
            indices[i] = (short) r.readUnsignedByte();
            hashes[i] = r.readLong();
        }
        return new SlotPairs(indices, hashes);
    }
}
