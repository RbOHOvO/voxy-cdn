package dev.vox.lss.common.farplayers;

import dev.vox.lss.common.wire.WireBytes;
import dev.vox.lss.common.wire.WireFormatException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Additive v2 Far Players rich-state codec aligned with VSS while preserving LSS's
 * cross-platform discipline (NeoForge + Paper):
 * <ul>
 *   <li><b>Two explicit equipment profiles</b>:
 *     <ul>
 *       <li>{@link EquipmentProfile#NEOFORGE_NATIVE}: full {@code ItemStack.OPTIONAL_STREAM_CODEC}
 *           bytes per slot (all 1.21.1 {@code DataComponents}, enchantments, dyes, armor trims,
 *           {@code CustomModelData}, modded components).</li>
 *       <li>{@link EquipmentProfile#PAPER_PORTABLE}: portable appearance fields for Paper
 *           backends (item ID, count, enchanted glint, leather dye RGB, armor trim material &amp;
 *           pattern, {@code CustomModelData}) rendered faithfully on NeoForge clients.</li>
 *     </ul>
 *   </li>
 *   <li><b>Curios accessory sync</b>: raw compressed/binary NBT snapshot from Curios slot handlers
 *       (functional + cosmetic + visibility toggles + explicit slot clears) with revision fencing.</li>
 *   <li><b>VSS action &amp; visual parity</b>: {@code crouching}, {@code sprinting}, {@code swimming},
 *       {@code onGround}, {@code onFire}, {@code glowing}, {@code invisible}, {@code pose},
 *       {@code mainArmRight}, {@code modelParts}, {@code usingItem}, {@code usedItemOffhand},
 *       {@code useItemRemainingTicks}, and monotonic {@code swingSeq} + {@code swingOffhand}
 *       (never drops consecutive swings between samples!).</li>
 *   <li><b>Complex modded vehicles &amp; Create 6.x trains</b>: parent chain up to depth 4,
 *       bounded entity NBT + NeoForge {@code IEntityWithComplexSpawn} bytes + optional Create
 *       train/carriage identity ({@code trainUuid}, {@code carriageIndex}, {@code assemblyEpoch})
 *       so distant Create trains and contraptions sync safely with readiness checks.</li>
 * </ul>
 */
public final class FarPlayerRichWire {
    public static final String CHANNEL_FAR_PLAYER_RICH = "vssmctg:far_players_rich";
    public static final int VERSION = 1;
    public static final int EQUIPMENT_SLOTS = 6; // MAINHAND, OFFHAND, HEAD, CHEST, LEGS, FEET
    public static final int MAX_PLAYERS_PER_FRAME = 256;
    public static final int MAX_SLOT_NATIVE_BYTES = 32 * 1024;
    public static final int MAX_CURIOS_NBT_BYTES = 64 * 1024;
    public static final int MAX_VEHICLE_CHAIN_DEPTH = 4;
    public static final int MAX_VEHICLE_NBT_BYTES = 256 * 1024;
    public static final int MAX_VEHICLE_SPAWN_BYTES = 512 * 1024;
    public static final int MAX_FRAME_BYTES = 1_500_000;

    private FarPlayerRichWire() {}

    public enum EquipmentProfile {
        NONE(0),
        NEOFORGE_NATIVE(1),
        PAPER_PORTABLE(2);

        public final byte code;
        EquipmentProfile(int code) { this.code = (byte) code; }

        public static EquipmentProfile fromWire(int code) {
            for (EquipmentProfile p : values()) if ((p.code & 0xFF) == code) return p;
            throw new WireFormatException("Unknown EquipmentProfile: " + code);
        }
    }

    /** Portable appearance slot for Paper backends (zero NeoForge dependency). */
    public record PortableItemAppearance(
            String itemId,        // empty = empty slot
            int count,
            boolean enchantedGlint,
            int dyedColorRgb,     // -1 = undyed
            String trimMaterial,  // empty = none
            String trimPattern,   // empty = none
            int customModelData   // 0 = none
    ) {
        public static final PortableItemAppearance EMPTY =
                new PortableItemAppearance("", 0, false, -1, "", "", 0);
    }

    public record EquipmentPayload(
            EquipmentProfile profile,
            int equipmentRevision,
            byte[][] nativeSlotBytes,                  // len 6 when NEOFORGE_NATIVE
            PortableItemAppearance[] portableSlots     // len 6 when PAPER_PORTABLE
    ) {}

    public record ActionVisualState(
            byte poseOrdinal,
            boolean mainArmRight,
            boolean crouching,
            boolean sprinting,
            boolean swimming,
            boolean onGround,
            boolean onFire,
            boolean glowing,
            boolean invisible,
            int modelPartsMask,
            boolean usingItem,
            boolean usedItemOffhand,
            int useItemRemainingTicks,
            int swingSequence,
            boolean swingOffhand
    ) {}

    public record ComplexVehicleSnapshot(
            int sourceEntityId,
            String entityTypeId,
            double x, double y, double z,
            float yaw, float pitch, float headYaw, float bodyYaw,
            boolean onGround, boolean onFire, boolean invisible, boolean glowing,
            boolean isCreateContraption,
            UUID createTrainUuid,     // nullable
            int createCarriageIndex,
            int assemblyEpoch,
            boolean hasFullData,
            byte[] entityNbtBytes,    // compressed NBT bytes when hasFullData
            byte[] complexSpawnBytes  // IEntityWithComplexSpawn bytes when hasFullData
    ) {}

    public record RichPlayerEntry(
            UUID uuid,
            String name,
            double x, double y, double z,
            float yaw, float pitch, float headYaw, float bodyYaw,
            ActionVisualState actions,
            EquipmentPayload equipment,
            int curiosRevision,
            byte[] curiosNbtBytes, // null = unchanged; empty byte[0] = explicit clear
            List<ComplexVehicleSnapshot> vehicles
    ) {}

    public record RichBatchFrame(
            int rosterEpoch,
            long serverTick,
            int partIndex,
            int totalParts,
            List<RichPlayerEntry> entries
    ) {}

    /** Detailed batch split output reporting exact vehicle keys whose full data actually survived clamping. */
    public record SplitBatchResult(
            List<byte[]> frames,
            java.util.Set<String> encodedFullVehicleKeys
    ) {}

    public static byte[] encode(RichBatchFrame frame) {
        if (frame.entries().size() > MAX_PLAYERS_PER_FRAME) {
            throw new WireFormatException("Too many rich far players: " + frame.entries().size());
        }
        int totalParts = Math.max(1, frame.totalParts());
        int partIndex = Math.max(0, Math.min(frame.partIndex(), totalParts - 1));
        WireBytes.Writer w = new WireBytes.Writer(512 + frame.entries().size() * 256);
        w.writeByte(VERSION);
        w.writeVarInt(frame.rosterEpoch());
        w.writeLong(frame.serverTick());
        w.writeVarInt(partIndex);
        w.writeVarInt(totalParts);
        w.writeVarInt(frame.entries().size());

        for (RichPlayerEntry e : frame.entries()) {
            w.writeLong(e.uuid().getMostSignificantBits());
            w.writeLong(e.uuid().getLeastSignificantBits());
            w.writeUtf(e.name() == null ? "" : e.name());
            writeDouble(w, e.x());
            writeDouble(w, e.y());
            writeDouble(w, e.z());
            writeFloat(w, e.yaw());
            writeFloat(w, e.pitch());
            writeFloat(w, e.headYaw());
            writeFloat(w, e.bodyYaw());

            ActionVisualState a = e.actions();
            w.writeByte(a.poseOrdinal());
            int bits = (a.mainArmRight() ? 1 : 0)
                    | (a.crouching() ? 2 : 0)
                    | (a.sprinting() ? 4 : 0)
                    | (a.swimming() ? 8 : 0)
                    | (a.onGround() ? 16 : 0)
                    | (a.onFire() ? 32 : 0)
                    | (a.glowing() ? 64 : 0)
                    | (a.invisible() ? 128 : 0)
                    | (a.usingItem() ? 256 : 0)
                    | (a.usedItemOffhand() ? 512 : 0)
                    | (a.swingOffhand() ? 1024 : 0);
            w.writeShort(bits);
            w.writeByte(a.modelPartsMask() & 0xFF);
            w.writeVarInt(Math.max(0, Math.min(72_000, a.useItemRemainingTicks())));
            w.writeVarInt(a.swingSequence());

            // Equipment
            EquipmentPayload eq = e.equipment();
            w.writeByte(eq.profile().code);
            w.writeVarInt(eq.equipmentRevision());
            if (eq.profile() == EquipmentProfile.NEOFORGE_NATIVE) {
                for (int i = 0; i < EQUIPMENT_SLOTS; i++) {
                    byte[] slot = eq.nativeSlotBytes() != null && i < eq.nativeSlotBytes().length
                            ? eq.nativeSlotBytes()[i] : null;
                    int len = slot == null ? 0 : slot.length;
                    if (len > MAX_SLOT_NATIVE_BYTES) {
                        throw new WireFormatException("Native slot bytes exceed cap: " + len);
                    }
                    w.writeVarInt(len);
                    if (len > 0) w.writeBytes(slot);
                }
            } else if (eq.profile() == EquipmentProfile.PAPER_PORTABLE) {
                for (int i = 0; i < EQUIPMENT_SLOTS; i++) {
                    PortableItemAppearance p = eq.portableSlots() != null && i < eq.portableSlots().length && eq.portableSlots()[i] != null
                            ? eq.portableSlots()[i] : PortableItemAppearance.EMPTY;
                    w.writeUtf(p.itemId());
                    if (!p.itemId().isEmpty()) {
                        w.writeVarInt(Math.max(0, p.count()));
                        w.writeByte(p.enchantedGlint() ? 1 : 0);
                        w.writeInt(p.dyedColorRgb());
                        w.writeUtf(p.trimMaterial() == null ? "" : p.trimMaterial());
                        w.writeUtf(p.trimPattern() == null ? "" : p.trimPattern());
                        w.writeInt(p.customModelData());
                    }
                }
            }

            // Curios (presence byte: 0 = unchanged/null, 1 = explicit payload/clear)
            w.writeVarInt(e.curiosRevision());
            if (e.curiosNbtBytes() == null) {
                w.writeByte(0);
            } else {
                if (e.curiosNbtBytes().length > MAX_CURIOS_NBT_BYTES) {
                    throw new WireFormatException("Curios NBT exceeds cap: " + e.curiosNbtBytes().length);
                }
                w.writeByte(1);
                w.writeVarInt(e.curiosNbtBytes().length);
                if (e.curiosNbtBytes().length > 0) w.writeBytes(e.curiosNbtBytes());
            }

            // Vehicles
            List<ComplexVehicleSnapshot> vs = e.vehicles() == null ? List.of() : e.vehicles();
            int vCount = Math.min(vs.size(), MAX_VEHICLE_CHAIN_DEPTH);
            w.writeByte(vCount);
            for (int i = 0; i < vCount; i++) {
                ComplexVehicleSnapshot v = vs.get(i);
                w.writeVarInt(v.sourceEntityId());
                w.writeUtf(v.entityTypeId());
                writeDouble(w, v.x());
                writeDouble(w, v.y());
                writeDouble(w, v.z());
                writeFloat(w, v.yaw());
                writeFloat(w, v.pitch());
                writeFloat(w, v.headYaw());
                writeFloat(w, v.bodyYaw());
                int vFlags = (v.onGround() ? 1 : 0)
                        | (v.onFire() ? 2 : 0)
                        | (v.invisible() ? 4 : 0)
                        | (v.glowing() ? 8 : 0)
                        | (v.isCreateContraption() ? 16 : 0)
                        | (v.createTrainUuid() != null ? 32 : 0)
                        | (v.hasFullData() ? 64 : 0);
                w.writeByte(vFlags);
                if (v.createTrainUuid() != null) {
                    w.writeLong(v.createTrainUuid().getMostSignificantBits());
                    w.writeLong(v.createTrainUuid().getLeastSignificantBits());
                    w.writeVarInt(v.createCarriageIndex());
                }
                w.writeVarInt(v.assemblyEpoch());
                if (v.hasFullData()) {
                    byte[] nbt = v.entityNbtBytes() == null ? new byte[0] : v.entityNbtBytes();
                    byte[] sp = v.complexSpawnBytes() == null ? new byte[0] : v.complexSpawnBytes();
                    if (nbt.length > MAX_VEHICLE_NBT_BYTES || sp.length > MAX_VEHICLE_SPAWN_BYTES) {
                        throw new WireFormatException("Vehicle data exceeds cap");
                    }
                    w.writeVarInt(nbt.length);
                    if (nbt.length > 0) w.writeBytes(nbt);
                    w.writeVarInt(sp.length);
                    if (sp.length > 0) w.writeBytes(sp);
                }
            }
        }

        byte[] out = w.toByteArray();
        if (out.length > MAX_FRAME_BYTES) {
            throw new WireFormatException("Rich FarPlayers frame exceeds MAX_FRAME_BYTES: " + out.length);
        }
        return out;
    }

    public static final int SINGLE_ENTRY_HEADER_BYTES = 13;
    private static final int MAX_FRAME_HEADER_BYTES = 32;

    /**
     * Encodes a single {@link RichPlayerEntry} into a reusable wire slice (header stripped) bounded
     * by {@code maxFrameBytes}, returning {@code null} if encoding fails or exceeds the budget.
     */
    public static byte[] encodeSingleEntrySlice(RichPlayerEntry entry, int maxFrameBytes) {
        try {
            byte[] fullFrame = encode(new RichBatchFrame(0, 0L, 0, 1, List.of(entry)));
            int sliceLen = fullFrame.length - SINGLE_ENTRY_HEADER_BYTES;
            if (sliceLen < 0 || fullFrame.length > maxFrameBytes) {
                return null;
            }
            return Arrays.copyOfRange(fullFrame, SINGLE_ENTRY_HEADER_BYTES, fullFrame.length);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Assembles pre-encoded player entry slices into one or more bounded batch frames with exact
     * {@code (partIndex, totalParts)} headers, invoking {@code onIncluded} (if non-null) for every
     * item that survives frame budgeting.
     */
    public static <T> List<byte[]> assemblePreEncodedFrames(
            int rosterEpoch,
            long serverTick,
            List<T> items,
            int maxFrameBytes,
            Function<T, byte[]> sliceExtractor,
            Consumer<T> onIncluded) {
        int cap = Math.max(4096, Math.min(maxFrameBytes, MAX_FRAME_BYTES));
        if (items == null || items.isEmpty()) {
            return List.of(encode(new RichBatchFrame(rosterEpoch, serverTick, 0, 1, List.of())));
        }
        int payloadCap = cap - MAX_FRAME_HEADER_BYTES;
        List<List<T>> parts = new ArrayList<>();
        List<T> current = new ArrayList<>();
        int currentBytes = 0;

        for (T item : items) {
            if (item == null) continue;
            byte[] slice = sliceExtractor.apply(item);
            if (slice == null || slice.length > payloadCap) continue;
            if (!current.isEmpty()
                    && (current.size() >= MAX_PLAYERS_PER_FRAME
                            || currentBytes + slice.length > payloadCap)) {
                parts.add(current);
                current = new ArrayList<>();
                currentBytes = 0;
            }
            current.add(item);
            currentBytes += slice.length;
        }
        if (!current.isEmpty()) {
            parts.add(current);
        }
        if (parts.isEmpty()) {
            return List.of(encode(new RichBatchFrame(rosterEpoch, serverTick, 0, 1, List.of())));
        }

        int totalParts = parts.size();
        List<byte[]> frames = new ArrayList<>(totalParts);
        for (int i = 0; i < totalParts; i++) {
            List<T> part = parts.get(i);
            int payloadLen = 0;
            for (T item : part) {
                payloadLen += sliceExtractor.apply(item).length;
            }
            WireBytes.Writer w = new WireBytes.Writer(MAX_FRAME_HEADER_BYTES + payloadLen);
            w.writeByte(VERSION);
            w.writeVarInt(rosterEpoch);
            w.writeLong(serverTick);
            w.writeVarInt(i);
            w.writeVarInt(totalParts);
            w.writeVarInt(part.size());
            for (T item : part) {
                w.writeBytes(sliceExtractor.apply(item));
                if (onIncluded != null) {
                    onIncluded.accept(item);
                }
            }
            frames.add(w.toByteArray());
        }
        return frames;
    }

    public static RichBatchFrame decode(byte[] data) {
        if (data == null || data.length < 4 || data.length > MAX_FRAME_BYTES) {
            throw new WireFormatException("Invalid rich far players frame size");
        }
        WireBytes.Reader r = new WireBytes.Reader(data);
        if (r.readUnsignedByte() != VERSION) throw new WireFormatException("Unsupported rich far players version");
        int epoch = r.readVarInt();
        long tick = r.readLong();
        int partIndex = r.readVarIntCount("partIndex");
        int totalParts = Math.max(1, r.readVarIntCount("totalParts"));
        if (totalParts > 64 || partIndex >= totalParts) {
            throw new WireFormatException("Invalid batch part index " + partIndex + "/" + totalParts);
        }
        int count = r.readVarIntCount("player count");
        if (count > MAX_PLAYERS_PER_FRAME) throw new WireFormatException("Too many players: " + count);

        List<RichPlayerEntry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            UUID uuid = new UUID(r.readLong(), r.readLong());
            String name = r.readUtf(64);
            double x = readDouble(r), y = readDouble(r), z = readDouble(r);
            float yaw = readFloat(r), pitch = readFloat(r), headYaw = readFloat(r), bodyYaw = readFloat(r);

            byte pose = (byte) r.readByte();
            int bits = r.readShort() & 0xFFFF;
            int modelParts = r.readUnsignedByte();
            int useRemain = r.readVarIntCount("useItemRemainingTicks");
            int swingSeq = r.readVarInt();
            ActionVisualState actions = new ActionVisualState(
                    pose,
                    (bits & 1) != 0, (bits & 2) != 0, (bits & 4) != 0, (bits & 8) != 0,
                    (bits & 16) != 0, (bits & 32) != 0, (bits & 64) != 0, (bits & 128) != 0,
                    modelParts, (bits & 256) != 0, (bits & 512) != 0, useRemain, swingSeq, (bits & 1024) != 0);

            EquipmentProfile profile = EquipmentProfile.fromWire(r.readUnsignedByte());
            int eqRev = r.readVarInt();
            byte[][] nativeSlots = null;
            PortableItemAppearance[] portableSlots = null;
            if (profile == EquipmentProfile.NEOFORGE_NATIVE) {
                nativeSlots = new byte[EQUIPMENT_SLOTS][];
                for (int s = 0; s < EQUIPMENT_SLOTS; s++) {
                    int len = r.readVarIntCount("nativeSlotBytes");
                    if (len > MAX_SLOT_NATIVE_BYTES || len > r.remaining()) {
                        throw new WireFormatException("Native slot bytes OOB: " + len);
                    }
                    nativeSlots[s] = len > 0 ? r.readBytes(len) : new byte[0];
                }
            } else if (profile == EquipmentProfile.PAPER_PORTABLE) {
                portableSlots = new PortableItemAppearance[EQUIPMENT_SLOTS];
                for (int s = 0; s < EQUIPMENT_SLOTS; s++) {
                    String itemId = r.readUtf(192);
                    if (itemId.isEmpty()) {
                        portableSlots[s] = PortableItemAppearance.EMPTY;
                    } else {
                        int cnt = r.readVarIntCount("item count");
                        boolean glint = r.readUnsignedByte() != 0;
                        int dye = r.readInt();
                        String tm = r.readUtf(128);
                        String tp = r.readUtf(128);
                        int cmd = r.readInt();
                        portableSlots[s] = new PortableItemAppearance(itemId, cnt, glint, dye, tm, tp, cmd);
                    }
                }
            }
            EquipmentPayload equipment = new EquipmentPayload(profile, eqRev, nativeSlots, portableSlots);

            int curiosRev = r.readVarInt();
            byte[] curiosBytes = null;
            if (r.readUnsignedByte() != 0) {
                int cLen = r.readVarIntCount("curiosNbtBytes");
                if (cLen > MAX_CURIOS_NBT_BYTES || cLen > r.remaining()) {
                    throw new WireFormatException("Curios NBT OOB: " + cLen);
                }
                curiosBytes = cLen > 0 ? r.readBytes(cLen) : new byte[0];
            }

            int vCount = r.readUnsignedByte();
            if (vCount > MAX_VEHICLE_CHAIN_DEPTH) throw new WireFormatException("Vehicle chain > 4: " + vCount);
            List<ComplexVehicleSnapshot> vehicles = new ArrayList<>(vCount);
            for (int v = 0; v < vCount; v++) {
                int srcId = r.readVarInt();
                String typeId = r.readUtf(192);
                double vx = readDouble(r), vy = readDouble(r), vz = readDouble(r);
                float vyaw = readFloat(r), vpitch = readFloat(r), vhead = readFloat(r), vbody = readFloat(r);
                int vf = r.readUnsignedByte();
                UUID trainId = null;
                int carriageIdx = -1;
                if ((vf & 32) != 0) {
                    trainId = new UUID(r.readLong(), r.readLong());
                    carriageIdx = r.readVarInt();
                }
                int assemblyEpoch = r.readVarInt();
                byte[] nbtBytes = null;
                byte[] spawnBytes = null;
                boolean full = (vf & 64) != 0;
                if (full) {
                    int nLen = r.readVarIntCount("vehicleNbtBytes");
                    if (nLen > MAX_VEHICLE_NBT_BYTES || nLen > r.remaining()) {
                        throw new WireFormatException("Vehicle NBT OOB: " + nLen);
                    }
                    nbtBytes = nLen > 0 ? r.readBytes(nLen) : new byte[0];
                    int sLen = r.readVarIntCount("vehicleSpawnBytes");
                    if (sLen > MAX_VEHICLE_SPAWN_BYTES || sLen > r.remaining()) {
                        throw new WireFormatException("Vehicle spawn bytes OOB: " + sLen);
                    }
                    spawnBytes = sLen > 0 ? r.readBytes(sLen) : new byte[0];
                }
                vehicles.add(new ComplexVehicleSnapshot(
                        srcId, typeId, vx, vy, vz, vyaw, vpitch, vhead, vbody,
                        (vf & 1) != 0, (vf & 2) != 0, (vf & 4) != 0, (vf & 8) != 0,
                        (vf & 16) != 0, trainId, carriageIdx, assemblyEpoch, full, nbtBytes, spawnBytes));
            }
            entries.add(new RichPlayerEntry(
                    uuid, name, x, y, z, yaw, pitch, headYaw, bodyYaw,
                    actions, equipment, curiosRev, curiosBytes, vehicles));
        }
        if (r.remaining() != 0) {
            throw new WireFormatException("Trailing bytes in rich far players frame: " + r.remaining());
        }
        return new RichBatchFrame(epoch, tick, partIndex, totalParts, entries);
    }

    private static void writeDouble(WireBytes.Writer w, double v) {
        w.writeLong(Double.doubleToRawLongBits(v));
    }

    private static double readDouble(WireBytes.Reader r) {
        double v = Double.longBitsToDouble(r.readLong());
        if (!Double.isFinite(v)) throw new WireFormatException("Non-finite double");
        return v;
    }

    private static void writeFloat(WireBytes.Writer w, float v) {
        w.writeInt(Float.floatToRawIntBits(v));
    }

    private static float readFloat(WireBytes.Reader r) {
        float v = Float.intBitsToFloat(r.readInt());
        if (!Float.isFinite(v)) throw new WireFormatException("Non-finite float");
        return v;
    }
}
