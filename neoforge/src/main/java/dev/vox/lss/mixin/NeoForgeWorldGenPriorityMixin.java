package dev.vox.lss.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.vox.lss.mctg.server.NeoForgeOnDemandLodService;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.concurrent.CompletableFuture;

/**
 * Passive, non-invasive observer of native (non-LOD) chunk generation steps on MC 1.21.1 NeoForge.
 *
 * <p>Uses MixinExtras {@link WrapMethod} with {@code require = 0} to wrap {@code ChunkMap.applyStep}
 * so exceptions thrown inside {@code applyStep} (e.g. {@code IllegalStateException}) always release
 * the active native-generation counter in {@code finally}, and skipped steps ({@code EMPTY}, LOD
 * tickets, disk-loaded chunks already at target status) never touch or desync outer frames.
 * Never mutates return values or scheduling queues, guaranteeing safe coexistence with C2ME,
 * Moonrise, and minor NeoForge patches.
 */
@Mixin(ChunkMap.class)
public abstract class NeoForgeWorldGenPriorityMixin {
    @Shadow
    @Final
    ServerLevel level;

    @WrapMethod(method = "applyStep", require = 0)
    private CompletableFuture<ChunkAccess> vssmctg$wrapApplyStep(
            GenerationChunkHolder holder,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            Operation<CompletableFuture<ChunkAccess>> original) {
        if (holder == null || step == null) {
            return original.call(holder, step, cache);
        }
        ChunkStatus target = step.targetStatus();
        if (target == null || target == ChunkStatus.EMPTY) {
            return original.call(holder, step, cache);
        }
        ChunkPos pos = holder.getPos();
        ChunkAccess parent = null;
        if (cache != null) {
            GenerationChunkHolder cached = cache.get(pos.x, pos.z);
            if (cached != null) {
                parent = cached.getChunkIfPresentUnchecked(target.getParent());
            }
        }
        return NeoForgeOnDemandLodService.trackNativeGenStep(
                this.level, pos, target, parent,
                () -> original.call(holder, step, cache));
    }
}
