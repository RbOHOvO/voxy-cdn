# `voxy-cdn` 部署与配置指南 / Deployment & Configuration Guide

> **[简体中文](#简体中文)** | **[English](#english)**

---

## 简体中文

### 1. 网络拓扑

```text
客户端 (NeoForge + Voxy)
  ├── MC 通道 (透传控制面: vssmctg:identity_cfg / vssmctg:bridge_ctrl) ──► Velocity Proxy ──► 子服
  └── 明文 HTTP(S) GET (/v22/health | .v22r | .v22c) ──► 商用 CDN ──► Velocity Bridge (:25580)
                                                                            ▲ (子服主动出站反向 WS /v22/tunnel)
                                                                            │ (双向 HMAC-SHA256 认证)
                                                                 ┌──────────┴──────────┐
                                                           NeoForge 子服           Paper/Folia 子服
```

- **极简独立端口架构**：Velocity Bridge 在独立回源端口（默认 `25580`）同时提供明文 HTTP/1.1 回源（`/v22/health`、`.v22r`、`.v22c`）与反向 WebSocket 隧道端点 `/v22/tunnel`；子服主动出站连接 Bridge，无需在子服额外暴露入站端口。
- v22 已彻底移除 `SHARED_MC_PORT` 端口复用、内建 TLS、Ticket/Session 加密 HTTP 与 URL 签名；建议通过商用 CDN（HTTPS 终止）+ 可选 `X-MCTG-Origin-Secret` 回源头 + 防火墙白名单保护 Bridge 的 `25580` 端口。

### 2. Velocity Bridge 配置 (`plugins/vss-mctg-bridge/config.yml`)

首次启动自动生成；**新服主只需修改 `cdn_public_base_url` 并将生成的 `tunnel_shared_secret` 复制到各子服即可跑通**：

```yaml
cluster_id: "mctg"
cdn_public_base_url: "https://lod.example.com"   # 商用 CDN 加速域名（必填，替换默认占位域名）
cdn_required: true                               # true = CDN 故障时禁止普通玩家回退原生 MC 传输

# 可选静态回源校验头 X-MCTG-Origin-Secret（留空 "" = 关闭校验，直接明文回源）
origin_secret: ""
tunnel_shared_secret: "<启动自动生成的随机密钥，须 >= 16 字节>"
allow_dynamic_shared_secret_registration: true   # sub_servers 为空时默认 true；列出 sub_servers 后默认 false
dynamic_server_id_prefix: ""

dedicated_origin_host: "0.0.0.0"
dedicated_origin_port: 25580                     # 独立 HTTP/WS 回源端口（也是子服 WS 隧道连接端口）
origin_worker_threads: 8                         # 默认 max(4, CPU核数)
max_concurrent_origin_pulls_per_server: 64       # 单子服并发回源闸门（1..4096）
global_origin_upload_kbps: 0                     # 全局回源上传总上限 (kbps)，0 = 不限
per_ip_origin_upload_kbps: 0                     # 未鉴权直连单 IP 限速 (kbps)，0 = 不限；通过 X-MCTG-Origin-Secret 鉴权的 CDN 节点自动豁免
global_max_inflight_origin_bytes: 134217728      # 全局在途回源字节预算硬顶（默认 128 MiB）
per_server_max_inflight_origin_bytes: 67174400   # 单子服在途回源字节预算硬顶（默认 ~64 MiB）
zstd_provider: "AUTO"                            # AUTO | EXTERNAL | BUNDLED | DISABLED

sub_servers: {}                                  # 可选按子服配置独立 tunnel_secret，留空则走共享密钥
```

### 3. 子服配置

- **NeoForge 配置文件路径**：`config/vss-mctg-server.yaml`（存储目录 `<world>/vss-mctg-v22/<identityDir>/`）
- **Paper / Folia 配置文件路径**：`plugins/<插件目录>/vss-mctg-paper.yaml`（存储目录 `plugins/<插件目录>/vss-mctg-v22/<identityDir>/`）

首次启动默认 `enabled: false`。**最小跑通改动**：改 `enabled: true`、粘贴与 Bridge 一致的 `tunnel_shared_secret`、设置唯一 `server_id`（建议与 `velocity.toml` 中的服务器名一致）、按需修改 `bridge_tunnel_url` 的主机与端口。

以下以 **32 逻辑核宿主机（预留 `0-15` 给 MC 主线程与原生跑图）** 为例（括号内标注首次自动生成的默认值）：

```yaml
enabled: true                                    # 首次生成默认 false
cluster_id: "mctg"
server_id: "survival-1"                          # Paper 默认 "lobby-paper"；各子服须唯一
world_uid: "<首次启动自动生成并持久化>"
incarnation: 1                                   # 换周目/回档时 +1 即可切入全新隔离命名空间（不删旧目录）

# 隧道模式：REVERSE_TO_BRIDGE | DISABLED
tunnel_mode: "REVERSE_TO_BRIDGE"
bridge_tunnel_url: "ws://127.0.0.1:25580/v22/tunnel"
tunnel_shared_secret: "<与 Velocity config.yml 保持一致>"
cdn_public_base_url: ""                          # 留空自动继承 Bridge HelloAck 下发的 cdn_public_base_url
max_concurrent_streams_per_player: 6             # 首次生成默认 6（兼顾高延迟 CDN 吞吐与客户端解码平滑度）

cdn_required: true
# NeoForge 专有回退开关（仅 vss-mctg-server.yaml）：
# cdn_fallback_allow_ops: false
# cdn_fallback_op_level: 2
# Paper 专有回退权限节点（仅 vss-mctg-paper.yaml）：
# cdn_fallback_permission: "vss.cdn.fallback"
cdn_fallback_groups: []
cdn_fallback_players: []

# v22 压缩、两拍 15s 发布与 64-Delta Base 自动合并
zstd_provider: "AUTO"                            # AUTO | EXTERNAL | BUNDLED | DISABLED
zstd_compression_level: 3                        # 1..6，默认 3
publish_interval_sec: 15                         # 两拍整点推送周期（1..300 秒，默认 15）
compact_delta_threshold: 64                      # 同 16x16 区域活跃 Delta 达阈值后自动合并为新 .v22r（1..256）
grace_period_sec: 600                            # 旧版本文件保留宽限期（0..86400 秒，默认 10 分钟）
dirty_publish_budget_per_tick: 32

# Rich Far Players
enable_rich_far_players: true
far_player_rich_interval_ticks: 5
far_player_max_distance_blocks: 2048

# 按需读盘转化 + DH 式三档离屏地形生成 + Linux 逻辑核隔离
include_registry_in_policy_hash: false           # false = 增删/更新 Mod 不作废已有缓存
on_demand_lod:
  enabled: true
  max_client_requested_distance_chunks: 256

  # 已有 .mca 存档 → 读盘批量直出 .v22r Base
  disk_convert_enabled: true
  disk_convert_max_distance_chunks: 256          # 首次生成默认 256（须 >= max_client_requested_distance_chunks 防止外圈断层）
  disk_read_threads: 4                           # 首次生成默认 2
  disk_read_cpu_cores: "16-19"                   # 首次生成默认 ""（不绑核）；留空或 "auto" 表示不绑核
  lod_generate_threads: 4                        # 首次生成默认 2
  lod_generate_cpu_cores: "20-23"                # 首次生成默认 ""

  # 未生成地形 → 离屏三档生成（原生优先）
  terrain_gen_enabled: true
  terrain_gen_mode: "FEATURES"                   # SURFACE | FEATURES | FULL_CHUNK
  terrain_gen_max_distance_chunks: 128
  terrain_gen_threads: 6                         # 首次生成默认 2
  terrain_gen_cpu_cores: "24-29"                 # 首次生成默认 ""
  prioritize_native_terrain_gen: true            # 原生地形生成活跃时自动退让
  terrain_gen_pause_above_mspt: 35.0             # 主线程 MSPT 超阈值暂停 LOD 生成
  max_pending_tiles: 1024
  max_tiles_per_player_per_sec: 32

# NeoForge 专有模组视觉兼容项（仅 vss-mctg-server.yaml）：
# enable_create_copycat_projection: true
# enable_create_railway_sync: true
# enable_curios_sync: true
```

> **反矿透与身份分目录隔离**：`V22RegionStore` 按完整 `CdnIdentity`（含 `policyHash`、`incarnation`）分目录存放缓存。修改反矿透配置后重启或运行时策略切换，会自动切入新隔离目录重新生成无矿缓存，**绝不删除本地和线上旧目录**。

### 4. CDN 缓存与回源规则建议（含华为云 CDN 必配要点）

| 路径匹配 | Bridge 响应头 | 建议 CDN 策略 |
| :--- | :--- | :--- |
| `*.v22r`、`*.v22c` | `200 OK` · `Cache-Control: public, max-age=31536000, immutable` · `Accept-Ranges: none` · `ETag` | 遵循源站长期缓存 1 年；开启「忽略 URL 参数」缓存键 |
| `/v22/health` | `200 OK` · `Cache-Control: no-store` · `Accept-Ranges: none` | 不缓存，用于 CDN/负载均衡健康检查（不校验 `X-MCTG-Origin-Secret`） |
| `403` / `404` / `429` / `502` / `503` | `Cache-Control: no-store`（`503` 附带 `Retry-After: 1` 或 `2`） | **严禁缓存错误响应（状态码缓存时间必须设为 `0 秒`）** |

#### 华为云 CDN / 商用 CDN 必配检查项
1. **将 `404` / `5xx`（及全部非 `200` 状态码）缓存时间设为 `0 秒`**：华为云 CDN 默认可能对源站 `404` 做数秒至数分钟的边缘负缓存。必须在控制台「缓存配置 -> 状态码缓存时间」中将 `403`、`404`、`429`、`502`、`503` 的缓存 TTL 显式设为 **`0 秒`**（或严格遵循源站 `Cache-Control: no-store`），防止子服重启或瞬时未就绪响应被边缘节点负缓存放大为玩家侧空洞。
2. **关闭 `Range 回源`（分片回源）**：Bridge 对 `.v22r` / `.v22c` 显式返回 `Accept-Ranges: none` 并整包回源；请在华为云 CDN「回源配置」中**关闭 Range 回源**，避免边缘分片回源引发多倍流量放大或拼包异常。
3. **忽略 URL 查询参数**：建议在 CDN 缓存规则中开启「忽略 URL 参数」以提高缓存命中率；同时 Bridge `CdnUrlSchema` 会安全剥离 `?` 查询串（原生兼容华为云 Type-A/B/C URL 鉴权透传参数与探针参数）。
4. **公网回源建议前置 HTTPS（TLS 1.3）+ `X-MCTG-Origin-Secret`**：Bridge 独立端口（默认 `25580`）提供明文 HTTP/1.1；若 CDN 跨公网回源，强烈建议在 Velocity 同机前置 Nginx / Caddy 反向代理启用 **HTTPS（TLS 1.3）回源**，并在 Bridge 配置非空 `origin_secret`、在 CDN「回源自定义请求头」注入 `X-MCTG-Origin-Secret: <origin_secret>`（防止静态密钥在公网明文暴露）。通过 `X-MCTG-Origin-Secret` 鉴权的可信 CDN 回源节点会自动豁免 Bridge 的单 IP 速率桶限流（避免少量 CDN 回源出口 IP 汇聚多玩家请求时被误判 `429`）。

### 5. 常用管理命令

- **Velocity 代理**（权限节点 `vssmctg.bridge.admin`，主命令 `/mctgbridge`，别名 `/vssmctg`）：
  - `/mctgbridge status`：查看监听地址、已连子服、在途回源数与已发送字节统计
  - `/mctgbridge reload`：原子切换不可变 `RuntimeSnapshot` 热重载 `config.yml`（即时生效 `cdn_public_base_url`、`origin_secret`、`tunnel_shared_secret`、`sub_servers`、并发与限速；修改 `dedicated_origin_host`/`dedicated_origin_port` 需重启 Velocity）
  - `/mctgbridge limits <globalOriginKbps> [maxConcurrentPullsPerServer]`：在线调整全局回源限速（`0` 为不限）与单服并发上限
- **NeoForge / Paper 子服**（`voxy-server-side` 构件用 `/vsslod`，`lod-server-support` 构件用 `/lsslod`）：
  - `/lsslod mctg status`（或 `/vsslod mctg status`）：查看隧道连接状态、Zstd 运行时、已发布区域/活跃 Delta/宽限文件数、按需队列、预加载进度及绑核状态
  - `/lsslod mctg resume`（或 `/vsslod mctg resume`）：磁盘空间恢复后解除存储写保护停机锁并重扫已加载区块
  - `/lsslod mctg backfill start [all|<维度>]` / `stop` / `status`（或 `/vsslod mctg backfill ...`）：后台扫描已保存的 `.mca` 区域文件，纯磁盘转换为 v22 CDN `.v22r`（不生成新地形，自动避让在线玩家与高 MSPT）
  - `/lsslod mctg pregen start <半径区块数> [中心Cx 中心Cz]` / `stop` / `status`（或 `/vsslod mctg pregen ...`）：以指定中心（或执行者/出生点）向外螺旋预加载 v22 CDN LOD（已有 `.mca` 直接转换；开启 `terrain_gen_enabled: true` 时同步离屏生成未探索地形，自动避让在线玩家、原生世界生成与高 MSPT）
- **客户端（NeoForge）**：
  - `/mctgstatus`：查看当前 v22 CDN 拉取进度、0 字节快进次数与 Voxy 隔离目录。

### 6. 从 v21 升级到 v22 注意事项

1. **更新子服隧道路径**：将旧配置 `bridge_tunnel_url` 中的 `/v1/tunnel` 改为 `/v22/tunnel`；若旧配置使用 `tunnel_mode: SHARED_MC_PORT` 或 `DEDICATED_PORT`，请改为 `REVERSE_TO_BRIDGE`。
2. **检查 Bridge `origin_secret`**：v21 首次启动曾自动生成非空随机 `origin_secret`。升级到 v22 后，若未在 CDN 侧配置 `X-MCTG-Origin-Secret` 回源头，请将 `plugins/vss-mctg-bridge/config.yml` 中的 `origin_secret` 清空为 `""`，否则所有 `.v22r`/`.v22c` 请求将返回 `403`。
3. **移除项说明**：v21 的 `auth_mode`、`tls_enabled`、`listener_mode: SHARED_MC_PORT`、`limit_cdn_cache_hit`、`per_player_cdn_bandwidth_kbps`、`persist_dynamic_lods`、SQLite `band-archive.db` 及离线工具 `McaBandExporter`/`V20StoreBandExporter` 已在 v22 移除（旧配置中的废弃键会被忽略并输出 WARN 日志；已有旧冷库目录不会被自动删除，v22 会在按需读盘转化时自动生成全新的 `.v22r`/`.v22c` 缓存）。

---

## English

### 1. Topology

```text
Client (NeoForge + Voxy)
  ├── MC Channels (Transparent: vssmctg:identity_cfg / vssmctg:bridge_ctrl) ──► Velocity Proxy ──► Backend
  └── Plain HTTP(S) GET (/v22/health | .v22r | .v22c) ──► Commercial CDN ──► Velocity Bridge (:25580)
                                                                                  ▲ (Outbound Reverse WS /v22/tunnel)
                                                                                  │ (Mutual HMAC-SHA256)
                                                                       ┌──────────┴──────────┐
                                                                 NeoForge Backend       Paper/Folia Backend
```

- **Dedicated Origin Port**: Velocity Bridge serves both plain HTTP/1.1 origin pulls (`/v22/health`, `.v22r`, `.v22c`) and the reverse WebSocket tunnel (`/v22/tunnel`) on a single dedicated port (default `25580`). Backends dial outbound to Bridge with no inbound backend port required.
- v22 removes `SHARED_MC_PORT` port multiplexing, built-in TLS, encrypted HTTP tickets/sessions, and URL signing. Terminate HTTPS at your CDN and optionally protect port `25580` with `X-MCTG-Origin-Secret` plus firewall allowlisting.

### 2. Velocity Bridge (`plugins/vss-mctg-bridge/config.yml`)

Auto-generated on first boot. **Minimal setup**: set `cdn_public_base_url` and copy `tunnel_shared_secret` to each backend.

```yaml
cluster_id: "mctg"
cdn_public_base_url: "https://lod.example.com"   # Replace placeholder with your CDN domain
cdn_required: true

# Optional static X-MCTG-Origin-Secret required on .v22r/.v22c origin pulls ("" = disabled)
origin_secret: ""
tunnel_shared_secret: "<auto-generated >= 16-byte secret>"
allow_dynamic_shared_secret_registration: true
dynamic_server_id_prefix: ""

dedicated_origin_host: "0.0.0.0"
dedicated_origin_port: 25580
origin_worker_threads: 8                         # Default: max(4, CPU cores)
max_concurrent_origin_pulls_per_server: 64       # Range: 1..4096
global_origin_upload_kbps: 0                     # 0 = unlimited
per_ip_origin_upload_kbps: 0                     # Untrusted direct-IP cap (0 = unlimited; X-MCTG-Origin-Secret bypasses)
global_max_inflight_origin_bytes: 134217728      # Global in-flight byte budget (default: 128 MiB)
per_server_max_inflight_origin_bytes: 67174400   # Per-server in-flight byte budget (default: ~64 MiB)
zstd_provider: "AUTO"                            # AUTO | EXTERNAL | BUNDLED | DISABLED

sub_servers: {}
```

### 3. Sub-Server Configuration

- **NeoForge**: `config/vss-mctg-server.yaml` (store root: `<world>/vss-mctg-v22/<identityDir>/`)
- **Paper / Folia**: `plugins/<pluginDir>/vss-mctg-paper.yaml` (store root: `plugins/<pluginDir>/vss-mctg-v22/<identityDir>/`)

Defaults to `enabled: false`. **Minimal setup**: set `enabled: true`, copy `tunnel_shared_secret` from Velocity `config.yml`, assign a unique `server_id` (matching `velocity.toml`), and adjust `bridge_tunnel_url` if Bridge is on another host/port.

Example tuned for a **32-logical-core host** (reserving cores `0-15` for MC main tick and native chunk gen; auto-generated defaults noted inline):

```yaml
enabled: true                                    # Auto-generated default: false
cluster_id: "mctg"
server_id: "survival-1"                          # Paper default: "lobby-paper"
world_uid: "<auto-generated UUID>"
incarnation: 1                                   # Increment on world reset for a fresh isolated directory

tunnel_mode: "REVERSE_TO_BRIDGE"                 # REVERSE_TO_BRIDGE | DISABLED
bridge_tunnel_url: "ws://127.0.0.1:25580/v22/tunnel"
tunnel_shared_secret: "<match Velocity config.yml>"
cdn_public_base_url: ""                          # Empty inherits Bridge HelloAck URL
max_concurrent_streams_per_player: 6             # Auto-generated default: 6

cdn_required: true
# NeoForge-only (vss-mctg-server.yaml):
# cdn_fallback_allow_ops: false
# cdn_fallback_op_level: 2
# Paper-only (vss-mctg-paper.yaml):
# cdn_fallback_permission: "vss.cdn.fallback"
cdn_fallback_groups: []
cdn_fallback_players: []

zstd_provider: "AUTO"                            # AUTO | EXTERNAL | BUNDLED | DISABLED
zstd_compression_level: 3                        # Range: 1..6, default 3
publish_interval_sec: 15                         # Range: 1..300s, default 15
compact_delta_threshold: 64                      # Range: 1..256, default 64
grace_period_sec: 600                            # Range: 0..86400s, default 600
dirty_publish_budget_per_tick: 32

enable_rich_far_players: true
far_player_rich_interval_ticks: 5
far_player_max_distance_blocks: 2048

include_registry_in_policy_hash: false           # false = mod updates preserve caches
on_demand_lod:
  enabled: true
  max_client_requested_distance_chunks: 256

  disk_convert_enabled: true
  disk_convert_max_distance_chunks: 256          # Default: 256 (keep >= max_client_requested_distance_chunks)
  disk_read_threads: 4                           # Auto-generated default: 2
  disk_read_cpu_cores: "16-19"                   # Auto-generated default: "" (empty / "auto" disables pinning)
  lod_generate_threads: 4                        # Auto-generated default: 2
  lod_generate_cpu_cores: "20-23"                # Auto-generated default: ""

  terrain_gen_enabled: true
  terrain_gen_mode: "FEATURES"                   # SURFACE | FEATURES | FULL_CHUNK
  terrain_gen_max_distance_chunks: 128
  terrain_gen_threads: 6                         # Auto-generated default: 2
  terrain_gen_cpu_cores: "24-29"                 # Auto-generated default: ""
  prioritize_native_terrain_gen: true
  terrain_gen_pause_above_mspt: 35.0
  max_pending_tiles: 1024
  max_tiles_per_player_per_sec: 32

# NeoForge-only mod visual parity (vss-mctg-server.yaml):
# enable_create_copycat_projection: true
# enable_create_railway_sync: true
# enable_curios_sync: true
```

> **Anti-Xray & Zero-Deletion Isolation**: `V22RegionStore` isolates files per full `CdnIdentity` subdirectory (`policyHash`, `incarnation`, etc.). Enabling or changing Anti-Xray cleanly switches to a new directory and regenerates masked blobs without deleting historical local or CDN caches.

### 4. CDN Edge Rules (Huawei Cloud & Commercial CDN Checklist)

| Pattern | Origin Headers | Recommended CDN Policy |
| :--- | :--- | :--- |
| `*.v22r`, `*.v22c` | `200 OK` · `Cache-Control: public, max-age=31536000, immutable` · `Accept-Ranges: none` · `ETag` | Honor origin (1-year immutable cache); ignore query strings in cache key |
| `/v22/health` | `200 OK` · `Cache-Control: no-store` · `Accept-Ranges: none` | Do not cache; use for origin health checks (exempt from `X-MCTG-Origin-Secret`) |
| `403` / `404` / `429` / `502` / `503` | `Cache-Control: no-store` (`503` includes `Retry-After: 1` or `2`) | **Never cache error responses (set status-code TTL = `0s`)** |

#### Huawei Cloud CDN / Commercial CDN Mandatory Settings
1. **Set `404` / `5xx` Status-Code Cache TTL to `0 seconds`**: Disable negative caching on edge nodes (`403`, `404`, `429`, `502`, `503` TTL = `0s`, honoring `Cache-Control: no-store`) so transient backend restarts are never cached at the edge.
2. **Disable `Range Origin Pull`**: Bridge explicitly advertises `Accept-Ranges: none` and serves complete `.v22r`/`.v22c` blobs; disable Range-based origin fetching in your CDN console to prevent redundant multi-pull amplification.
3. **Ignore Query Strings in Cache Keys**: Enable "Ignore URL Parameters" for edge cache keys; Bridge's `CdnUrlSchema` safely strips `?query` parameters on origin pulls (compatible with Huawei Cloud Type-A/B/C URL auth tokens and probes).
4. **Use Reverse-Proxy HTTPS (TLS 1.3) + `X-MCTG-Origin-Secret` Over Public Networks**: Bridge listens on plain HTTP (`25580`). When your CDN pulls across the public internet, place Nginx or Caddy in front of Bridge with **HTTPS (TLS 1.3)** and configure a non-empty `origin_secret` (`X-MCTG-Origin-Secret: <origin_secret>` custom origin header) so static credentials are encrypted in transit. Requests passing `X-MCTG-Origin-Secret` verification are automatically treated as trusted CDN PoPs and exempted from Bridge's per-IP rate limiter (`429`).

### 5. Admin Commands

- **Velocity** (`vssmctg.bridge.admin`, `/mctgbridge` or alias `/vssmctg`):
  - `/mctgbridge status`
  - `/mctgbridge reload` (atomically swaps immutable `RuntimeSnapshot` for URL/secret/sub-servers/limits; host/port changes require restart)
  - `/mctgbridge limits <globalOriginKbps> [maxConcurrentPullsPerServer]`
- **NeoForge / Paper** (`/lsslod mctg ...` for `lod-server-support` jars, `/vsslod mctg ...` for `voxy-server-side` jars):
  - `/lsslod mctg status`
  - `/lsslod mctg resume`
  - `/lsslod mctg backfill start [all|<dimension>]` / `stop` / `status` — disk-only `.mca` → `.v22r` conversion for existing saved regions (yields to live players and high MSPT)
  - `/lsslod mctg pregen start <radiusChunks> [centerChunkX centerChunkZ]` / `stop` / `status` — outward-spiral v22 CDN LOD preload (converts existing `.mca` and, when `terrain_gen_enabled: true`, offscreen-generates ungenerated terrain while yielding to live players, native worldgen, and high MSPT)
- **Client (NeoForge)**:
  - `/mctgstatus`

### 6. Upgrading from v21 to v22

1. **Update backend tunnel URL**: Change `/v1/tunnel` in `bridge_tunnel_url` to `/v22/tunnel`, and replace legacy `tunnel_mode` values (`SHARED_MC_PORT` / `DEDICATED_PORT`) with `REVERSE_TO_BRIDGE`.
2. **Verify Bridge `origin_secret`**: v21 auto-generated a random non-empty `origin_secret` in `plugins/vss-mctg-bridge/config.yml`. If your CDN does not send `X-MCTG-Origin-Secret`, set `origin_secret: ""` to avoid `403 Forbidden` responses.
3. **Removed v21 options**: `auth_mode`, `tls_enabled`, `listener_mode: SHARED_MC_PORT`, `limit_cdn_cache_hit`, `per_player_cdn_bandwidth_kbps`, `persist_dynamic_lods`, SQLite `band-archive.db`, and offline exporters (`McaBandExporter` / `V20StoreBandExporter`) are removed in v22. Obsolete keys log a warning and are ignored; existing disk archives are left untouched while v22 builds fresh `.v22r`/`.v22c` caches on demand.
