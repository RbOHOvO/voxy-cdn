package dev.vox.lss.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

public final class LssNeoForgeMixinPlugin implements IMixinConfigPlugin {
    private static final Logger LOGGER = LoggerFactory.getLogger("lss");

    private record OptionalMixin(String name, String target) {}
    private static final List<OptionalMixin> VOXY = List.of(
            new OptionalMixin("VoxyStoragePathMixin", "me.cortex.voxy.client.VoxyClientInstance"),
            new OptionalMixin("VoxyClientShutdownMixin", "me.cortex.voxy.client.VoxyClientInstance"),
            new OptionalMixin("VoxyInstanceLifecycleMixin", "me.cortex.voxy.commonImpl.VoxyInstance"),
            new OptionalMixin("VoxyClientSessionMixin", "me.cortex.voxy.client.ClientSessionEvents"),
            new OptionalMixin("VoxyNativeReloadMixin", "me.cortex.voxy.client.VoxyCommands"),
            new OptionalMixin("VoxyMapperSafetyMixin", "me.cortex.voxy.common.world.other.Mapper"));

    @Override
    public List<String> getMixins() {
        return selectMixins(MixinEnvironment.getCurrentEnvironment().getSide(),
                target -> MixinService.getService().getClassTracker().isClassLoaded(target));
    }

    // Mixin checks the class tracker before it calls shouldApplyMixin.
    static List<String> selectMixins(MixinEnvironment.Side side, Predicate<String> alreadyLoaded) {
        if (side != MixinEnvironment.Side.CLIENT) return List.of();
        List<String> selected = new ArrayList<>();
        for (OptionalMixin mixin : VOXY) {
            try {
                if (alreadyLoaded.test(mixin.target())) {
                    LOGGER.warn("Skipping optional {} because {} is already loaded", mixin.name(), mixin.target());
                } else {
                    selected.add(mixin.name());
                }
            } catch (Throwable failure) {
                LOGGER.warn("Skipping optional {} because the load state of {} is unavailable",
                        mixin.name(), mixin.target(), failure);
            }
        }
        return selected;
    }

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public boolean shouldApplyMixin(String target, String mixin) { return true; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
}
