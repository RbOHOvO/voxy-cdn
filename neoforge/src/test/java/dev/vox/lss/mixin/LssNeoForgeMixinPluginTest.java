package dev.vox.lss.mixin;

import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.MixinEnvironment.Side;

import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LssNeoForgeMixinPluginTest {
    @Test
    void onlyUnloadedClientTargetsAreSubmittedToMixin() {
        var probed = new HashSet<String>();
        var selected = LssNeoForgeMixinPlugin.selectMixins(Side.CLIENT, target -> {
            probed.add(target);
            if (target.endsWith(".ClientSessionEvents")) throw new LinkageError("tracker unavailable");
            return target.endsWith(".VoxyClientInstance");
        });
        assertEquals(List.of("VoxyInstanceLifecycleMixin", "VoxyNativeReloadMixin", "VoxyMapperSafetyMixin"), selected);
        assertEquals(5, probed.size());
        assertFalse(probed.contains("me.cortex.voxy.commonImpl.VoxyCommon"));
    }

    @Test
    void dedicatedServerAndUnknownSideNeverProbeVoxy() {
        for (Side side : List.of(Side.SERVER, Side.UNKNOWN)) {
            assertEquals(List.of(), LssNeoForgeMixinPlugin.selectMixins(side,
                    target -> fail("Unexpected class-tracker probe for " + target)));
        }
    }
}
