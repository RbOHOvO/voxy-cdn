package dev.vox.lss.paper.mctg;

import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.SimpleYamlMap;
import org.bukkit.entity.Player;

import java.nio.file.Path;
import java.util.Map;

/**
 * Paper / Folia v22 server configuration for {@code vss-mctg} ({@code vss-mctg-paper.yaml}).
 *
 * <p>Extends {@link MctgSubServerConfig} with Paper defaults ({@code server_id="lobby-paper"})
 * and the Bukkit permission node ({@code cdn_fallback_permission}) used alongside LuckPerms
 * groups and player whitelists for per-player CDN outage fallback.
 */
public final class PaperMctgConfig extends MctgSubServerConfig {
    public String cdnFallbackPermission = "vss.cdn.fallback";
    public boolean cdnFallbackAllowOps = false;

    public PaperMctgConfig() {
        this.serverId = "lobby-paper";
    }

    public boolean isFallbackWhitelisted(Player player) {
        return player != null && isFallbackWhitelisted(player.getName(), player.getUniqueId());
    }

    public static PaperMctgConfig loadOrCreate(Path file) {
        return MctgSubServerConfig.loadOrCreate(
                file, "vss-mctg-paper.yaml", PaperMctgConfig::new, PaperMctgConfig::fromYaml);
    }

    public static PaperMctgConfig fromYaml(String text) {
        PaperMctgConfig c = new PaperMctgConfig();
        Map<?, ?> m = SimpleYamlMap.parse(text);
        if (m.isEmpty()) return c;
        c.populateBaseFromYaml(m);
        c.cdnFallbackPermission = SimpleYamlMap.str(m, "cdn_fallback_permission", c.cdnFallbackPermission);
        c.cdnFallbackAllowOps = SimpleYamlMap.bool(m, "cdn_fallback_allow_ops", c.cdnFallbackAllowOps);
        return c;
    }

    @Override
    public String toYaml() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("# vss-mctg v22 Paper Server Configuration\n");
        sb.append("# Set enabled: true after pairing tunnel_shared_secret with Velocity Bridge!\n");
        appendBaseYaml(sb, "cdn_fallback_permission: " + SimpleYamlMap.yamlQuote(cdnFallbackPermission) + "\n"
                + "cdn_fallback_allow_ops: " + cdnFallbackAllowOps);
        return sb.toString();
    }
}
