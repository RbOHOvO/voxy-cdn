package dev.vox.lss.mctg.server;

import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.SimpleYamlMap;
import net.minecraft.server.level.ServerPlayer;

import java.nio.file.Path;
import java.util.Map;

/**
 * Server-side YAML configuration for {@code vss-mctg} NeoForge backend servers
 * ({@code config/vss-mctg-server.yaml}), extending {@link MctgSubServerConfig} with
 * NeoForge OP-level fallback and mod visual parity options.
 */
public final class MctgServerConfig extends MctgSubServerConfig {
    public boolean cdnFallbackAllowOps = false;
    public int cdnFallbackOpLevel = 2;

    public boolean enableCreateCopycatProjection = true;
    public boolean enableCreateRailwaySync = true;
    public boolean enableCuriosSync = true;

    public boolean isFallbackWhitelisted(ServerPlayer player) {
        return player != null && isFallbackWhitelisted(player.getGameProfile().getName(), player.getUUID());
    }

    public static MctgServerConfig loadOrCreate(Path file) {
        return MctgSubServerConfig.loadOrCreate(
                file, "vss-mctg-server.yaml", MctgServerConfig::new, MctgServerConfig::fromYaml);
    }

    public static MctgServerConfig fromYaml(String text) {
        MctgServerConfig c = new MctgServerConfig();
        Map<?, ?> m = SimpleYamlMap.parse(text);
        if (m.isEmpty()) return c;
        c.populateBaseFromYaml(m);
        c.cdnFallbackAllowOps = SimpleYamlMap.bool(m, "cdn_fallback_allow_ops", c.cdnFallbackAllowOps);
        c.cdnFallbackOpLevel = (int) Math.clamp(
                SimpleYamlMap.num(m, "cdn_fallback_op_level", c.cdnFallbackOpLevel), 0L, 4L);
        c.enableCreateCopycatProjection = SimpleYamlMap.bool(
                m, "enable_create_copycat_projection", c.enableCreateCopycatProjection);
        c.enableCreateRailwaySync = SimpleYamlMap.bool(
                m, "enable_create_railway_sync", c.enableCreateRailwaySync);
        c.enableCuriosSync = SimpleYamlMap.bool(
                m, "enable_curios_sync", c.enableCuriosSync);
        return c;
    }

    @Override
    public String toYaml() {
        StringBuilder sb = new StringBuilder(1536);
        sb.append("# vss-mctg NeoForge Server Configuration\n");
        sb.append("# Set enabled: true after pairing tunnel_shared_secret with Velocity Bridge!\n");
        appendBaseYaml(sb,
                "cdn_fallback_allow_ops: " + cdnFallbackAllowOps + "\n"
                        + "cdn_fallback_op_level: " + cdnFallbackOpLevel + "\n");
        sb.append("\n# Mod & visual parity features\n");
        sb.append("enable_create_copycat_projection: ").append(enableCreateCopycatProjection).append('\n');
        sb.append("enable_create_railway_sync: ").append(enableCreateRailwaySync).append('\n');
        sb.append("enable_curios_sync: ").append(enableCuriosSync).append('\n');
        return sb.toString();
    }
}
