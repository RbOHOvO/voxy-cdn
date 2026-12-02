package dev.vox.lss.mixin;

import dev.vox.lss.common.LSSLogger;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Defensive guard against Voxy 1.21.1 {@code Mapper.loadFromStorage()}'s removed-block bug:
 * <ol>
 *   <li>Redirects {@code ConcurrentHashMap.put} to {@code putIfAbsent} so an error placeholder
 *       NEVER silently overwrites an existing valid block's reverse mapping;</li>
 *   <li>Replaces blind random probing ({@code Random.nextInt}) with bounded deterministic linear
 *       probing across {@code Block.BLOCK_STATE_REGISTRY} and aborts with a clear recoverable
 *       {@link IllegalStateException} if all candidate states are exhausted — eliminating the
 *       unbounded {@code while (true)} infinite-loop freeze!</li>
 * </ol>
 */
@Pseudo
@Mixin(targets = "me.cortex.voxy.common.world.other.Mapper", remap = false)
public abstract class VoxyMapperSafetyMixin {
    @Unique
    private int vssmctg$linearProbeCursor = 0;
    @Unique
    private int vssmctg$collisionAttempts = 0;

    @Inject(method = "loadFromStorage()V", at = @At("HEAD"), remap = false, require = 0)
    private void vssmctg$resetProbeState(CallbackInfo ci) {
        this.vssmctg$linearProbeCursor = 0;
        this.vssmctg$collisionAttempts = 0;
    }

    @Redirect(
            method = "loadFromStorage()V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Random;nextInt(I)I"
            ),
            remap = false,
            require = 0
    )
    private int vssmctg$deterministicLinearProbe(Random rand, int bound) {
        if (bound <= 0) return 0;
        // Voxy passes (BLOCK_STATE_REGISTRY.size() - 1) as bound; include the final valid slot
        // by probing across [0, registrySize) so the last state is never skipped (fixes P1 #12)!
        int registrySize = Block.BLOCK_STATE_REGISTRY.size();
        int effectiveSpan = registrySize > bound ? registrySize : bound;
        return Math.floorMod(this.vssmctg$linearProbeCursor++, Math.max(1, effectiveSpan));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Redirect(
            method = "loadFromStorage()V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/concurrent/ConcurrentHashMap;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
            ),
            remap = false,
            require = 0
    )
    private Object vssmctg$safeBoundedReverseMapInsert(ConcurrentHashMap map, Object key, Object value) {
        if (key instanceof BlockState) {
            Object existing = map.putIfAbsent(key, value);
            if (existing == null) {
                this.vssmctg$collisionAttempts = 0;
                return null;
            }
            int limit = Math.max(1024, Block.BLOCK_STATE_REGISTRY.size());
            if (++this.vssmctg$collisionAttempts > limit) {
                String msg = "Voxy Mapper recovery exhausted all " + limit
                        + " BlockState registry slots without finding a free placeholder; aborting instead of looping forever";
                LSSLogger.error(msg);
                throw new IllegalStateException(msg);
            }
            return existing;
        }
        return map.put(key, value);
    }
}
