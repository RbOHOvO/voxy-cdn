# voxy-cdn

> **[简体中文](#简体中文)** | **[English](#english)** | **License: [MIT](LICENSE)** | **Mirrors**: [GitHub](https://github.com/RbOHOvO/voxy-cdn) · [CNB](https://cnb.cool/DeepMC-Launcher/voxy-cdn)

Minecraft **1.21.1** 集群级 CDN 远景（LOD）分发系统（原名 `vss-mctg`），基于 [VoX/lod-server-support](https://github.com/VoX/lod-server-support)（`v0.23.0`）深度定制，采用 **v22 极简明文 HTTP（16×16 Base + 1×1 Delta 两拍架构）**，面向 **Voxy + Velocity + NeoForge / Paper / Folia**。

Cluster-grade CDN-accelerated LOD streaming for **Minecraft 1.21.1** (**Voxy + Velocity + NeoForge / Paper / Folia**), formerly `vss-mctg`, forked and heavily extended from `VoX/lod-server-support` (`v0.23.0`) on the **v22 plain-HTTP 16×16 Base + 1×1 Delta two-beat architecture**.

---

## 简体中文

### 核心能力

- **v22 极简明文 HTTP + 内容寻址不可变分发（`.v22r` / `.v22c`）**：
  - 将全部远景地形流量剥离出 MC 游戏 TCP 连接；彻底移除加密 HTTP、Ticket/Session、URL 签名与端口复用。
  - **16×16 全高 Base (`.v22r`)**（256-bit 列存在位图 + 区域级共享字符串字典 + Zstd 3 级整包压缩）与 **1×1 全高 Delta (`.v22c`)**（全空气列自然表示为 0 Section），文件名采用纯 Java `XXH3-64` 16 位小写十六进制内容哈希，天然支持 CDN `public, max-age=31536000, immutable` 长期边缘缓存与方块回滚秒级复 hit。
  - **无状态零二次拷贝 Velocity Bridge 回源代理**：独立明文 HTTP/1.1 + WebSocket 端口（默认 `25580`，WS `/v22/tunnel`，双向 HMAC-SHA256 握手），`ByteBuf` 单次分配直解 `BlobResp`、可选静态 `X-MCTG-Origin-Secret`、`SingleFlight` 回源合并、单服并发闸门、大对象令牌桶透支、15s 握手死线 + 60s 僵尸看门狗与不可变 `RuntimeSnapshot` 无锁热重载；零 Catalog、零业务 Zstd 解压、零 MC 控制面拦截透传。
- **两拍 15s 发布、走过零重写与 64-Delta 自动合并（在线客户端 0 字节快进）**：
  - 真实改块触发采样，玩家路过已发布区块 0 重写、主线程/Folia 区域线程零 Zstd 与磁盘 I/O；变更列经后台 64 路分片单调 `commitOrder` 门禁编码、去重并原子落盘 `.v22c`，15s 整点通过 `BeatBroadcastPlan` 包围盒空间裁剪与单次共享编码推送 `Beat15sUpdate`（`vssmctg:bridge_ctrl`），从设计上杜绝客户端 404。
  - 16×16 区域活跃 Delta 达到 `compact_delta_threshold`（默认 `64`）时，后台免体素解包重映射字典合并为新 `.v22r` Base 并在下一拍推送 `BaseMergeItem`，在线客户端直接 0 字节快进本地基线；冷区 `.mca` 读盘与离屏生成直接批量烘焙 `.v22r` Base。
- **双队列优先控制帧隧道 & 客户端纯状态机高吞吐入库**：
  - 子服纯 JDK 21 反向 WS 隧道采用高优先级 `controlSendQueue`（`64 KiB` 专享额度防心跳饿死）+ `dataSendQueue`（`32 MiB` 背压 + 空队列放行 ~`64 MiB` 单帧）与 45s 读看门狗。
  - 客户端采用纯状态机 `CdnClientSessionState`（单调 `seq` + `0L` 墓碑 + 切服 `11.75s` 退避重试）与 `BandAwareVoxyIngester`（原生 0-bit `SingleValuePalette`、无除法位解包、天空维度 `sky=15` 零分配空气填充、每 10s 原子刷盘 `v22-sync.bin`）。
- **按需 `.mca` 读盘转化 & DH 式三档离屏地形生成（NeoForge + Paper/Folia）**：
  - 客户端通过 `ClientViewSync` 声明视距；服务端权威校验距离与权限并推进按需转化/生成。
  - **已有 `.mca` 存档**：4 KiB 头部 O(1) 探测 + 单次打开批量转码（含 fail-closed 反矿透与 Create Copycat 投影），永不覆盖活区块实时改块。
  - **未生成地形**：支持 `SURFACE` / `FEATURES`（默认）/ `FULL_CHUNK` 三档切换，离屏沙盒 `OffscreenWorldGenRegion` 零 `.mca` 膨胀、自适应 Tectonic/Terralith 自定义高度，并在原生地形生成活跃或 MSPT 超阈值时自动退让。
  - **Linux 线程级逻辑核硬隔离 (`CpuAffinityBinder`)**：读盘、LOD 编码、地形生成三组线程池可独立指定线程数与逻辑核范围（如 `"16-19"`、`"20-23"`、`"24-29"`），自动适配 Docker `cpuset`。
- **内容寻址文件存储 & 身份目录隔离（零 SQLite、零删盘）**：
  - `V22RegionStore` + `V22StorePersistence` 直接读写 `.v22r`/`.v22c`，配合 `index.bin` + 校验和追加 `commit.log`、`A→B→A` 单调 `mtime` 保护与 10 分钟宽限期（`GraceReaper`），彻底告别 SQLite 锁竞争。
  - 按完整 `CdnIdentity`（`clusterId`/`serverId`/`worldUid`/`incarnation`/`policyHash`）物理分目录隔离，反矿透策略变更或重启自动切入新目录且**绝不删除本地和线上旧目录**；默认 `include_registry_in_policy_hash=false`，增删/更新 Mod 不作废已有缓存。
- **群组与大型模组服适配**：修复 Voxy 1.21.1 Velocity 切服死锁与多子服缓存串台；软兼容 **Create 6.x**（Copycat 伪装块 + 火车/Flywheel GPU 防泄漏）、**Curios**、增强版 **FarPlayers** 与 **Embeddium** 设置页；私有 Zstd 胶囊自动检测复用外部库（如 Axiom），跨端零冲突。

### 安装对应关系

| 运行端 | 选用构件 | 说明 |
| :--- | :--- | :--- |
| **Velocity 3.4+ 代理** | `vss-mctg-velocity-bridge-0.23.0.jar` | 无状态明文 HTTP/WS CDN 回源代理（默认监听 `:25580`） |
| **NeoForge 1.21.1（服 & 客通用）** | `voxy-server-side-neoforge.jar` | 含 v22 CDN 客户端、两拍发布、按需读盘/生成、Create/Curios/Embeddium 适配 |
| **Paper / Folia 1.21.1 服务端** | `voxy-server-side-paper.jar` | 含两拍发布、按需读盘/生成、绑核、反矿透与内容寻址文件库 |
| **Fabric 1.21.1** | `voxy-server-side-fabric.jar` | 上游 LSS 基础兼容包 |

*(同名 `lod-server-support-*.jar` 与 `voxy-server-side-*.jar` 功能一致，仅命令前缀分别为 `/lsslod` 与 `/vsslod`。)*

### 构建与测试（Java 21）

```bash
# 运行全部核心模块测试
./gradlew :common:test --tests "dev.vox.lss.common.cdn.*" --tests "dev.vox.lss.common.store.ZstdRuntimeTest" \
          :velocity-bridge:test :neoforge:test :paper:test

# 打包全部发行 JAR
./gradlew :neoforge:vssJar :paper:vssJar :fabric:vssJar :velocity-bridge:shadowJar
```

### 文档索引

- 部署与配置指南：[docs/DEPLOYMENT.md](docs/DEPLOYMENT.md)
- 架构与协议参考（含 7 段式端到端链条与锁序 DAG）：[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)

---

## English

### Highlights

- **v22 Plain-HTTP Content-Addressed Delivery (`.v22r` / `.v22c`)**:
  - Offloads all LOD terrain traffic from Minecraft TCP connections with zero encrypted HTTP, tickets/sessions, URL signing, or shared-port multiplexing.
  - Combines **16×16 full-height Bases (`.v22r`)** (256-bit presence bitmap, region-wide shared string dictionary, Zstd level 3) with **1×1 full-height Deltas (`.v22c`)** (all-air = 0 sections), addressed by pure-Java `XXH3-64` 16-char lowercase hex digests for `public, max-age=31536000, immutable` CDN caching and automatic cache hits on terrain reverts.
  - **Stateless Zero-Second-Copy Velocity Bridge**: Dedicated plain-HTTP/1.1 + WebSocket origin port (default `25580`, WS `/v22/tunnel`, mutual HMAC-SHA256), single-allocation `ByteBuf` `BlobResp` decoding, optional static `X-MCTG-Origin-Secret`, `SingleFlight` miss coalescing, per-server concurrency gate, large-object token-bucket overdraft, 15s handshake deadline + 60s zombie watchdog, and lock-free immutable `RuntimeSnapshot` hot reload; zero catalog, zero business Zstd decompression, zero MC control-plane interception.
- **Two-Beat 15s Publication, Walk-By Zero Rewrite & 64-Delta Auto-Compaction**:
  - Real block edits drive capture while walk-by loads of published chunks perform zero rewrites and gameplay/Folia threads perform zero Zstd or disk I/O. Background 64-way monotonic `commitOrder` gates flush `.v22c` blobs before 15s `Beat15sUpdate` broadcasts (`BeatBroadcastPlan` bounding-box skip + lazy single-encode sharing), eliminating client 404 races by design.
  - Regions reaching `compact_delta_threshold` (default `64`) compact off-thread via O(palette) dictionary remapping into a new `.v22r` Base and broadcast `BaseMergeItem` on the next beat for 0-byte online client fast-forward; cold `.mca` / offscreen batches bake directly into `.v22r` Bases.
- **Dual-Queue Priority Tunnel & Pure Client State Machine**:
  - Pure JDK 21 reverse WS tunnel pairs a high-priority `controlSendQueue` (`64 KiB` dedicated headroom so heartbeats never starve) with a `32 MiB` `dataSendQueue` (~`64 MiB` single-frame idle allowance) and a 45s read watchdog.
  - Client `CdnClientSessionState` (pure state machine with monotonic `seq`, `0L` tombstones, and `11.75s` server-switch retry window) feeds `BandAwareVoxyIngester` (native 0-bit `SingleValuePalette`, division-free bit unpacking, zero-alloc `sky=15` air fill in sky-lit dimensions, atomic 10s `v22-sync.bin` snapshots).
- **On-Demand `.mca` Conversion & DH-Style 3-Mode Offscreen Worldgen (NeoForge + Paper/Folia)**:
  - Driven by client `ClientViewSync` radius declarations with authoritative server-side distance & permission checks.
  - **Existing `.mca` chunks**: 4 KiB Anvil header probe + single-open batch conversion with fail-closed Anti-Xray masking, Create Copycat projection, and live-edit protection.
  - **Ungenerated terrain**: Switchable `SURFACE` / `FEATURES` (default) / `FULL_CHUNK` modes inside isolated `OffscreenWorldGenRegion` (zero `.mca` bloat, Tectonic/Terralith custom-height safe) yielding to native chunk generation and high MSPT.
  - **Per-Thread Linux CPU Core Pinning (`CpuAffinityBinder`)**: Independent thread counts and logical core ranges (e.g. `"16-19"`, `"20-23"`, `"24-29"`) per pool, Docker `cpuset`-aware.
- **Direct File Storage & Identity-Isolated Directories (Zero SQLite, Zero Deletion)**:
  - `V22RegionStore` + `V22StorePersistence` serve `.v22r`/`.v22c` files directly with `index.bin`, checksummed append-only `commit.log`, `A→B→A` monotonic `mtime` protection, and a 10-minute `GraceReaper`.
  - Physically isolates storage per full `CdnIdentity` (`clusterId`/`serverId`/`worldUid`/`incarnation`/`policyHash`): Anti-Xray changes or restarts cleanly switch to a fresh directory without deleting historical local or CDN caches. Default `include_registry_in_policy_hash=false` preserves caches across mod updates.
- **Cluster & Modpack Compatibility**: Fixes Voxy 1.21.1 Velocity reconfiguration deadlocks and cross-server cache collisions; soft compatibility for **Create 6.x** (Copycat + Flywheel GPU cleanup), **Curios**, rich **FarPlayers**, and **Embeddium**; opaque private Zstd capsule with automatic external-provider reuse (e.g. Axiom).

### Artifacts

| Target | Artifact | Notes |
| :--- | :--- | :--- |
| **Velocity 3.4+ Proxy** | `vss-mctg-velocity-bridge-0.23.0.jar` | Stateless plain-HTTP/WS CDN origin proxy (default `:25580`) |
| **NeoForge 1.21.1 (Server & Client)** | `voxy-server-side-neoforge.jar` | v22 CDN client, two-beat publisher, on-demand disk/worldgen, Create/Curios/Embeddium |
| **Paper / Folia 1.21.1 Server** | `voxy-server-side-paper.jar` | Two-beat publisher, on-demand disk/worldgen, CPU pinning, Anti-Xray, file-backed store |
| **Fabric 1.21.1** | `voxy-server-side-fabric.jar` | Upstream LSS compatibility build |

*(Companion `lod-server-support-*.jar` builds are functionally identical, using `/lsslod` instead of `/vsslod`.)*

### Build & Test (Java 21)

```bash
# Run test suites
./gradlew :common:test --tests "dev.vox.lss.common.cdn.*" --tests "dev.vox.lss.common.store.ZstdRuntimeTest" \
          :velocity-bridge:test :neoforge:test :paper:test

# Build all release JARs
./gradlew :neoforge:vssJar :paper:vssJar :fabric:vssJar :velocity-bridge:shadowJar
```

### Documentation

- Deployment & Configuration: [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md)
- Architecture, 7-Stage Pipeline & Lock-Ordering DAG: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)

---

## License & Credits

MIT License ([LICENSE](LICENSE)) · Third-party notices: [THIRD-PARTY-NOTICES](THIRD-PARTY-NOTICES) · Upstream base: `VoX/lod-server-support` · Client renderer: `MCRcortex/voxy`.
