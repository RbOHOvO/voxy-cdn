# `voxy-cdn` 架构与协议参考 / Architecture & Protocol Reference

> **[简体中文](#简体中文)** | **[English](#english)**

---

## 简体中文

### 1. 模块与核心协作类划分

| 模块 | 职责与核心协作类 |
| :--- | :--- |
| `:common` | 纯 Java 21（**零 MC / NeoForge / Paper / Velocity / Netty 依赖**；`SubServerTunnelService` 基于 JDK 21 标准 `java.net.http.WebSocket`）：`V22Codec`（`.v22r`/`.v22c`）、`V22RegionStore` + `V22StorePersistence`（身份分目录文件存储 + `index.bin` + `commit.log` + 单调 `mtime` + 宽限回收）、`V22BaseCompactor`、`V22PublishPipeline` + `V22BeatStageBuffer`、`V22ServerSyncHelper`（`BeatBroadcastPlan` 空间裁剪与共享编码）、`V22ClientSyncState`、`SubServerTunnelService`、`SingleFlightCoalescer`、`TokenBucketRateLimiter`、`Xxh3Hash64`、`CdnIdentity`、`CdnUrlSchema`、`BridgeControlWire`（v22）、`TunnelWireCodec`（v22）、`AnvilRegionReader`、`OnDemandLodScheduler`、`CpuAffinityBinder`、私有 `ZstdRuntime` 胶囊 |
| `:velocity-bridge` | Velocity 3.4+ 无状态明文 HTTP/1.1 + WS 回源代理：`BridgeOriginServer`（独立回源端口默认 `25580`，WS `/v22/tunnel`）、`BridgeOriginHttpHandler`（零二次拷贝 `decodeBlobRespDirectly`、15s 鉴权死线与 60s 僵尸看门狗）、`BridgeConfig`（不可变 `RuntimeSnapshot` 热重载）、`SubServerRegistry`（双向 HMAC 隧道与单服并发闸门）、`VssMctgVelocityPlugin`；**零 Catalog、零业务 Zstd 解压、零 MC 控制面拦截透传** |
| `:neoforge` | NeoForge 1.21.1 服务端与客户端：客户端 `CdnClientSessionState`（纯状态机）+ `CdnLodFetcher` + `BandAwareVoxyIngester` + `MctgClientNetBridge` + `VoxyVelocityLifecycleBridge`；服务端 `MctgNeoServer` + `NeoForgePlayerSyncTracker` + `NeoForgeYBandPublisher` + `NeoForgeOnDemandLodService` + `NeoForgeOffscreenTerrainGen` + `MctgServerConfig`；Create/Curios/Embeddium 软适配 |
| `:paper` | Paper / Folia 1.21.1 服务端插件：`MctgPaperModule`、`PaperPlayerSyncManager`、`PaperYBandPublisher`、`PaperWorldHandler`（真实改块脏事件桥接）、`PaperOnDemandLodService`、`PaperOffscreenTerrainGen`、`PaperIdentityConfigurationHook`、`PaperMctgConfig`、`PaperFarPlayerRichBroadcaster`（全路径 Folia 区域线程安全） |
| `:xplat` / `:fabric` | 继承自上游 LSS 0.23.0 的共享基础层与 Fabric 兼容构建 |

### 2. 七段式端到端逻辑链条（7-Stage End-to-End Pipeline）

1. **① 采样、走过零重写与 Anti-Xray Fail-Closed 门禁（`NeoForgeYBandPublisher` / `PaperYBandPublisher` + `PaperWorldHandler`）**
   - **真实改块触发与走过零重写**：Paper 由 `PaperWorldHandler` 桥接真实方块变更脏事件；两侧 `markLoaded` 均先查内存已发布位图，仅对新生成或未发布区块入队，玩家路过已发布区块（0 改块）不入脏队列、不重编码、不引发压缩放大。
   - **游戏线程零 Zstd / 零磁盘 I/O**：主线程 / Folia 区域线程仅做轻量 `DetachedSection` 快照剥离，实际调色板打包、反矿透与提交卸载至后台 `livePackExecutor` / `packExecutor` 与 `unloadAsyncExecutor`；队列溢出退化直写前先释放游戏线程共享锁条带，绝不阻塞 MSPT。
   - **Fail-Closed 反矿透**：所有路径（实时、卸载、`.mca` 读盘、离屏生成）强制校验 `PublishedPolicySnapshot`（`catalogEpoch` + `CdnIdentity` + 维度 Xray 指纹）；NeoForge 先执行 Create Copycat 伪装投影再反矿透，Paper 离屏先反矿透再计算自发光方块光，策略变更期间旧任务因 epoch 失配自动作废。

2. **② 两拍 15s 发布与跨通道单调 `commitOrder` 门禁（`V22PublishPipeline` + `V22BeatStageBuffer`）**
   - **双拍分离**：第 1 拍（0–15s）由 `encodePool` 编码并落盘 `.v22c`，仅将**已落盘**哈希登记至 `V22BeatStageBuffer`；第 2 拍（15s 整点）原子交换就绪快照下发 `Beat15sUpdate`，彻底杜绝「先广播后落盘」导致的 404 竞态。
   - **跨通道乱序防护**：后台 64 路分片 `columnCommitLocks` 串行化单列 `store.putDelta` 与 `committedLiveSeq` 单调递增 `commitOrder` 校验，确保 `encodePool` 与卸载溢出直写通道绝不会以旧快照覆盖新改块；区分活跃采集 `inFlightLiveSeq` 与已落盘 `committedLiveSeq`，确保被取消的未调度采集不会永久阻挡冷区 `.mca` 回填。
   - **冷区直出 Base**：`.mca` 读盘转化与离屏三档地形生成（`SURFACE`/`FEATURES`/`FULL_CHUNK`，沙盒 `OffscreenWorldGenRegion` 零 `.mca` 膨胀、自适应自定义高度、原生优先/MSPT 退让）经 `V22PublishPipeline.encodeAndCommitBaseBatch` 直接批量落盘 `.v22r` Base，同时跳过存在实时改块的活列。

3. **③ 内容寻址文件存储、崩溃恢复与 64-Delta 免解包合并（`V22RegionStore` + `V22StorePersistence` + `V22BaseCompactor`）**
   - **全身份分目录隔离（零 SQLite、零删盘）**：按 `<storeRoot>/<identity.localStorageDirectoryName()>/<dim>/` 物理隔离 `.v22r` / `.v22c`，`switchIdentity` 原子切换至新目录并递增 `epoch`，**绝不删除任何历史身份目录与线上缓存**。
   - **崩溃安全与 `A→B→A` 单调 `mtime`**：每次写入在 `commitLogLock` 下追加带 `XXH3-64` 校验和的 `commit.log` 记录，定期原子快照 `index.bin` 后截断日志；写入与恢复通过 `V22StorePersistence` 强制单调 `mtime`（含 1 秒粗粒度文件系统 `+1000ms` 兜底），避免方块回滚 `A→B→A` 时全盘重建误判新旧版本。
   - **10 分钟宽限期与 64 阈值合并**：旧版本文件进入 10 分钟 `GraceReaper` 队列防止在途拉取 404；当 16×16 区域活跃 Delta ≥ `compact_delta_threshold`（默认 `64`）时，`V22BaseCompactor` 通过 `O(paletteSize)` 字典重映射免体素解包合并为新 `.v22r` Base，仅摘除与合并快照哈希一致的 Delta 保留并发新改块，失败按 `30s → 60s → 300s` 指数退避，并在下一拍广播 `BaseMergeItem` 供在线客户端 0 字节快进。

4. **④ 服务端玩家视距同步与空间裁剪广播（`V22ServerSyncHelper` + `NeoForgePlayerSyncTracker` / `PaperPlayerSyncManager`）**
   - **控制面零拷贝透传**：Velocity 3.4 原生透传 `vssmctg:identity_cfg`（Configuration 阶段明文 `CanonicalIdentityMsg`，确保 Voxy 在 `ClientboundLoginPacket` 前打开隔离目录 `.voxy/saves/mctg_<cluster>_<server>_<sha256_24>/`）与 `vssmctg:bridge_ctrl`（Play 阶段 `SyncBootstrap` / `ClientViewSync` / `RegionBaselineBatch` / `Beat15sUpdate`）。
   - **跨维严格隔离与静止冷却重扫**：玩家登录、切维或策略轮换立即清空 `sentBaseRegions` 并等待新维 `ClientViewSync` 校验通过后再推基线，杜绝跨维错位与切维早包丢失；Paper 侧在视距内剩余区块均处于调度冷却期时按 `5s` 节流重扫，全程零 `BukkitScheduler`、兼容 Folia。
   - **`BeatBroadcastPlan` 空间包围盒共享编码**：对 15s 整点更新先做 O(1) 视距包围盒不相交跳过；视距完全覆盖包围盒的同维玩家共享同一份延迟编码的不可变 `List<byte[]>`（主城 N 人同屏仅编码 1 次）；边缘相交玩家按 `mergeLimit = deltaLimit + 8` 精确逐项裁剪并优先打包 `BaseMergeItem` 再打包 `DeltaItem`（单片 ≤ 192 KiB）。

5. **⑤ 双队列优先控制帧反向 WS 隧道（`SubServerTunnelService`）**
   - 子服基于纯 JDK 21 `java.net.http.WebSocket` 主动出站连向 Bridge `/v22/tunnel`，双向 HMAC-SHA256 握手（±60s 时间窗 + 300s 单次 Nonce 防重放）。
   - **双优先级出站队列**：高优先级 `controlSendQueue` 独享 `64 KiB` 专享额度（`Heartbeat` / `BlobNotFound` / `HelloAuth`），保证大数据块回源高峰期心跳永不饿死；`dataSendQueue` 默认 `32 MiB` 背压上限，同时在空队列时放行单帧上限 ~`64 MiB`（`TunnelWireCodec.MAX_FRAME_BYTES`）的超大 `.v22r` Base。
   - **45s 读空闲看门狗与 O(1) 内存预判**：收包空闲超 45s 主动重建连接；处理 `BlobReq` 先经 `store.isBlobAvailableInRam` 检查活跃+宽限表，未知哈希零磁盘 I/O 秒回 `BlobNotFound`（`404 no-store`）。

6. **⑥ 无状态零二次拷贝回源代理（`:velocity-bridge`）**
   - **单次分配直解**：`BridgeOriginHttpHandler.decodeBlobRespDirectly` 直接从 Netty `ByteBuf` 解析 `BlobResp` 帧头并仅分配 1 次 `byte[len]` 承载原始 `.v22r`/`.v22c` 载荷，将 Bridge 回源堆分配与内存拷贝减半。
   - **合并、限流与大对象透支**：`SingleFlightCoalescer` 合并并发同哈希回源，配合单服并发 `Semaphore` 与 `TokenBucketRateLimiter`（单大对象透支机制：只要 `availableTokens > 0` 即放行超过 `burstBytes` 的大 `.v22r` Base 并由后续令牌偿还债务，杜绝低限速下大 Base 永久 503）。
   - **安全与热重载**：未鉴权 WS 帧上限 **4 KiB**、升级后 **15s 绝对握手死线**（非二进制帧直接断开无法续命）、鉴权后 **60s 读空闲僵尸看门狗**自动注销并断连；`/mctgbridge reload` 与 `/mctgbridge limits` 原子切换不可变 `BridgeConfig.RuntimeSnapshot`，HTTP 热路径无锁读取。

7. **⑦ 客户端纯状态机与高吞吐 Voxy 写入（`CdnClientSessionState` + `CdnLodFetcher` + `BandAwareVoxyIngester`）**
   - **纯状态机与单调版本号/墓碑**：`CdnClientSessionState` 与网络/Voxy 彻底解耦，基于增强 AVL `RankedTable` 维护按距离排序的有界队列与目标表（`MAX_QUEUED_TASKS = 4096`，`O(log N)` 最远淘汰与溢出回填），并通过 `TargetBase` / `TargetDelta` 单调 `seq` 与 `0L` 墓碑防止乱序回包覆盖新状态或旧 Delta 复活；本地同步状态每 10s 原子刷盘至 `v22-sync.bin`。
   - **切服平滑重试**：当 Velocity 切服或 Voxy 引擎切换隔离目录尚未就绪时，`BandAwareVoxyIngester` 返回 `IngestOutcome.RETRYABLE_NOT_READY`，状态机执行 8 次指数退避重试（`250ms → 500ms → 1s → 2s×5`，总计 **11.75s** 窗口）而非丢弃数据。
   - **原生 0-bit 调色板、无除法解包与 `sky=15` 零分配空气填充**：`BandAwareVoxyIngester` 对 `bits == 0` 直接构造单值 `PalettedContainer`，位宽 `>0` 时按 `long` 移位循环免除热循环除法/取模；天空光照维度中 `sy > maxNonAirSy` 的高空段与全空列直接写入 `VOXY_SKY_LIT_AIR_ID`（`0x0F00_0000_0000_0000L`，`skyLight=15, blockLight=0`），避免暗色高空瑕疵与多余调色板分配，地下洞穴及无天空维度保持 `skyLight=0`。

### 3. 核心并发不变量与锁序 DAG

所有锁严格遵循下列有向无环图（**严禁反向加锁**，且**游戏主线程 / Folia 区域线程严禁获取任何磁盘 I/O 或压缩锁**）：

```text
[1] 游戏线程采集/脏标记（极短纯内存锁，零 Zstd/磁盘 I/O）
    Paper:    captureLocks[64]  ──► V22PublishPipeline.dirtyLock (纯内存叶子锁)
    NeoForge: packLocks[64]     ──► V22PublishPipeline.dirtyLock (纯内存叶子锁)

[2] 后台活区块提交 & 卸载溢出直写（游戏线程永不获取 directCommitLocks/columnCommitLocks）
    directCommitLocks[64] (可选；NeoForge 溢出路径先做极短纯内存 directCommitLocks[64] -> packLocks[64] 校验并立即释放 packLocks，绝不在 packLocks 内做 Zstd/磁盘 I/O)
      ──► V22PublishPipeline.columnCommitLocks[64]
            ──► { V22RegionStore.namespaceLock.readLock() -> RegionEntry.lock -> commitLogLock,
                  V22BeatStageBuffer.beatLock (释放 store 锁后在 columnCommitLocks 内获取) }

[3] 后台 64-Delta Base 合并 & 冷区 .mca/离屏直出 Base
    RegionEntry.mergeLock
      ──► { V22PublishPipeline.dirtyLock (纯内存活列检查),
            V22RegionStore.namespaceLock.readLock() -> RegionEntry.lock -> commitLogLock,
            V22BeatStageBuffer.beatLock (释放 store 锁后在 mergeLock 内获取) }

[4] 隧道状态切换 / 命名空间切换 / index.bin 原子快照 / 关闭
    SubServerTunnelService.stateLock (可选外层，ws.sendBinary / readBlobBytes / 回调均在锁外)
      ──► { ConnectionState.sendLock (纯叶子锁，保护 controlSendQueue + dataSendQueue),
            V22RegionStore.namespaceLock.writeLock() -> RegionEntry.lock -> commitLogLock }

[5] 客户端同步落盘与独立叶子锁（互不嵌套、不回调 V22RegionStore）
    - V22ClientSyncState: 热路径仅锁叶子 ClientRegionEntry；10s flushIfDirty 按 synchronized(this) -> synchronized(ClientRegionEntry) 拷贝快照，释放 ClientRegionEntry 后在 synchronized(this) 下原子写盘
    - BridgeOriginHttpHandler.responseQueue（保护 HTTP/1.1 有序流水线响应）
    - TokenBucketRateLimiter (synchronized this)
    - BandAwareVoxyIngester.columnLocks[256]（256 路串行化同列 Voxy 写入，不持有 CdnClientSessionState 锁）
```

### 4. 协议格式、存储与安全不变量

- **协议版本**：`BridgeControlWire.VERSION == 22`、`TunnelWireCodec.VERSION == 22`、`V22Codec.FORMAT_VERSION == 22`、`CdnIdentity.CURRENT_SCHEMA_VERSION == 22`。
- **明文 HTTP URL 规范**：
  - `GET /v22/health` → `200 OK`（`Cache-Control: no-store`，豁免 `X-MCTG-Origin-Secret`）
  - `GET /v22/<cluster>/<server>/<worldHash12>/<incarnation>/<policyHash>/v22/base/<dim>/<rx16>_<rz16>/<xxh3Hex16>.v22r`
  - `GET /v22/<cluster>/<server>/<worldHash12>/<incarnation>/<policyHash>/v22/delta/<dim>/<rx16>_<rz16>/<cx>_<cz>/<xxh3Hex16>.v22c`
- **v22 二进制帧头（19 字节明文）**：`magic="VML2"`（4B）+ `version=22`（1B）+ `kind`（`0=BASE .v22r` / `1=DELTA .v22c`，1B）+ `codec`（`0=RAW` / `1=ZSTD`，1B）+ `rawLen`（4B）+ 非零 `XXH3-64`（8B）。支持完整 Voxy 安全高度 `sectionY ∈ [-256, 255]`（最高 512 层，原生兼容 `[-4, 126]` 等超高自定义世界）；Base 解压上限 **64 MiB**，Delta 解压上限 **8 MiB**；解压前校验 Zstd `frameContentSize == declaredRaw <= maxRaw`，解压后全量校验 `XXH3-64`。
- **安全边界**：可选静态 `X-MCTG-Origin-Secret` 使用常量时间 `MessageDigest.isEqual`；零正则 `CdnUrlSchema.parse` 杜绝路径穿越；外部 `.mcc` 上限 **16 MiB**、NBT `NbtAccounter` 上限 **64 MiB**；默认 `include_registry_in_policy_hash=false` 保证增删/更新 Mod 不作废已有缓存。
- **线程级逻辑核绑定 (`CpuAffinityBinder`)**：通过反射 JNA 调用 Linux `libc.sched_setaffinity(0, 128, mask)` 仅绑定目标工作线程并与 `/proc/self/status` `Cpus_allowed_list` 取交集，非 Linux 自动降级。
- **Zstd 隔离 (`ZstdRuntime`)**：内置私有 `zstd-jni` 胶囊，`AUTO` 模式下检测并复用外部安全提供者（如 Axiom），跨端零冲突。

---

## English

### 1. Modules & Core Collaborators

| Module | Responsibility & Key Collaborators |
| :--- | :--- |
| `:common` | Pure Java 21 (**zero MC / NeoForge / Paper / Velocity / Netty dependencies**; `SubServerTunnelService` uses JDK 21 `java.net.http.WebSocket`): `V22Codec` (`.v22r`/`.v22c`), `V22RegionStore` + `V22StorePersistence` (identity-isolated file store + `index.bin` + `commit.log` + monotonic `mtime` + grace reaper), `V22BaseCompactor`, `V22PublishPipeline` + `V22BeatStageBuffer`, `V22ServerSyncHelper` (`BeatBroadcastPlan` spatial culling & shared encoding), `V22ClientSyncState`, `SubServerTunnelService`, `SingleFlightCoalescer`, `TokenBucketRateLimiter`, `Xxh3Hash64`, `CdnIdentity`, `CdnUrlSchema`, `BridgeControlWire` (v22), `TunnelWireCodec` (v22), `AnvilRegionReader`, `OnDemandLodScheduler`, `CpuAffinityBinder`, and private `ZstdRuntime` capsule |
| `:velocity-bridge` | Velocity 3.4+ stateless plain-HTTP/1.1 + WebSocket origin proxy: `BridgeOriginServer` (dedicated port `25580`, WS `/v22/tunnel`), `BridgeOriginHttpHandler` (zero-secondary-copy `decodeBlobRespDirectly`, 15s handshake deadline & 60s zombie watchdog), `BridgeConfig` (immutable `RuntimeSnapshot` hot reload), `SubServerRegistry` (mutual-HMAC registry & per-server concurrency gate), `VssMctgVelocityPlugin`; **zero catalog, zero business Zstd decompression, zero MC control-plane interception** |
| `:neoforge` | NeoForge 1.21.1 server & client: client `CdnClientSessionState` (pure state machine) + `CdnLodFetcher` + `BandAwareVoxyIngester` + `MctgClientNetBridge` + `VoxyVelocityLifecycleBridge`; server `MctgNeoServer` + `NeoForgePlayerSyncTracker` + `NeoForgeYBandPublisher` + `NeoForgeOnDemandLodService` + `NeoForgeOffscreenTerrainGen` + `MctgServerConfig`; Create/Curios/Embeddium soft compat |
| `:paper` | Paper / Folia 1.21.1 server plugin: `MctgPaperModule`, `PaperPlayerSyncManager`, `PaperYBandPublisher`, `PaperWorldHandler` (real block-edit dirty hook), `PaperOnDemandLodService`, `PaperOffscreenTerrainGen`, `PaperIdentityConfigurationHook`, `PaperMctgConfig`, `PaperFarPlayerRichBroadcaster` (100% Folia region-safe) |
| `:xplat` / `:fabric` | Upstream LSS 0.23.0 shared base and Fabric compatibility build |

### 2. 7-Stage End-to-End Logical Pipeline

1. **① Capture, Walk-By Zero-Rewrite & Fail-Closed Anti-Xray (`NeoForgeYBandPublisher` / `PaperYBandPublisher` + `PaperWorldHandler`)**
   - **Real dirty events & walk-by zero rewrite**: On Paper, `PaperWorldHandler` forwards real block-change dirty marks; both backends short-circuit `markLoaded` via O(1) published masks so passing through already-published chunks (0 edits) triggers zero dirty enqueue, zero re-encoding, and zero compaction amplification.
   - **Zero Zstd / disk I/O on gameplay threads**: Main / Folia region threads capture lightweight `DetachedSection` snapshots only; palette packing, masking, and submission run off-thread on `livePackExecutor` / `packExecutor` and `unloadAsyncExecutor`. Queue-overflow direct writes release gameplay-shared lock stripes before running Zstd/disk I/O.
   - **Fail-closed Anti-Xray**: Every path (live, unload, `.mca` conversion, offscreen terrain gen) validates `PublishedPolicySnapshot` (`catalogEpoch`, `CdnIdentity`, per-dimension Xray fingerprint). NeoForge projects Create Copycats before Anti-Xray; Paper offscreen masks before computing emissive block light. Stale tasks drop automatically on epoch mismatch.

2. **② Two-Beat 15s Publication & Cross-Channel Monotonic `commitOrder` Gate (`V22PublishPipeline` + `V22BeatStageBuffer`)**
   - **Two-beat decoupling**: Beat 1 (0–15s) encodes and atomically writes `.v22c` blobs before staging committed hashes into `V22BeatStageBuffer`; Beat 2 (15s boundary) atomically swaps staged sets into `Beat15sUpdate` broadcasts, eliminating client 404 races by design.
   - **Cross-channel ordering**: Background-only 64-way `columnCommitLocks` serialize per-column `store.putDelta` with monotonic `commitOrder` checks (`committedLiveSeq`) across `encodePool` and overflow direct-commit workers, while separating `inFlightLiveSeq` from `committedLiveSeq` so abandoned unscheduled captures never block `.mca` backfill.
   - **Cold direct `.v22r` Base baking**: `.mca` disk conversion and 3-mode offscreen terrain gen (`SURFACE`/`FEATURES`/`FULL_CHUNK` inside isolated `OffscreenWorldGenRegion`, yielding to native gen and high MSPT) commit directly via `V22PublishPipeline.encodeAndCommitBaseBatch` into 16×16 `.v22r` Bases without overwriting live edits.

3. **③ Content-Addressed Storage, Crash Recovery & 64-Delta Compaction (`V22RegionStore` + `V22StorePersistence` + `V22BaseCompactor`)**
   - **Full-identity isolated directories (zero SQLite, zero deletion)**: Blobs live under `<storeRoot>/<identity.localStorageDirectoryName()>/<dim>/`. `switchIdentity` atomically switches to a fresh subdirectory and bumps `epoch` without deleting any historical local or CDN caches.
   - **Crash recovery & `A→B→A` monotonic `mtime`**: Mutations append `XXH3-64`-checksummed records to `commit.log`, truncated after atomic `index.bin` snapshots. `V22StorePersistence` stamps strictly monotonic file `mtime` (with `+1000ms` fallback for coarse 1-second filesystems) so `A→B→A` terrain reverts survive full directory rebuilds accurately.
   - **10-minute grace period & 64-delta compaction**: Superseded blobs remain readable for 10 minutes (`GraceReaper`). At `compact_delta_threshold` (default `64`), `V22BaseCompactor` merges via `O(paletteSize)` dictionary remapping (no voxel unpacking), drops only snapshot-matching Deltas to preserve concurrent edits, backs off `30s → 60s → 300s` on failure, and emits `BaseMergeItem` on the next beat for 0-byte client fast-forward.

4. **④ Server-Side Player View Sync & Spatial Broadcast (`V22ServerSyncHelper` + `NeoForgePlayerSyncTracker` / `PaperPlayerSyncManager`)**
   - **Zero-copy transparent control plane**: Velocity 3.4 forwards `vssmctg:identity_cfg` (Configuration-phase `CanonicalIdentityMsg`, ensuring Voxy opens `.voxy/saves/mctg_<cluster>_<server>_<sha256_24>/` before `ClientboundLoginPacket`) and `vssmctg:bridge_ctrl` (`SyncBootstrap` / `ClientViewSync` / `RegionBaselineBatch` / `Beat15sUpdate`) untouched.
   - **Cross-dimension isolation & idle cooldown rescan**: Login, dimension change, and policy rotation clear `sentBaseRegions` and wait for a live-dimension-matched `ClientViewSync` before pushing baselines. Paper throttles idle cooldown rescans at `5s` with zero `BukkitScheduler` usage (Folia-safe).
   - **`BeatBroadcastPlan` bounding-box shared encoding**: Skips disjoint players in O(1), shares a single lazily encoded immutable `List<byte[]>` among all players whose horizon encloses the beat bounding box (`1/N` hub cost), and falls back to exact edge culling (`mergeLimit = deltaLimit + 8`, packing `BaseMergeItem` before `DeltaItem`, ≤ 192 KiB/slice).

5. **⑤ Dual-Queue Priority Control-Frame WS Tunnel (`SubServerTunnelService`)**
   - Pure JDK 21 `java.net.http.WebSocket` outbound tunnel to Bridge `/v22/tunnel` with mutual HMAC-SHA256 (±60s clock skew, 300s single-use nonce window).
   - **Dual outbound queues**: High-priority `controlSendQueue` reserves `64 KiB` dedicated headroom for `Heartbeat` / `BlobNotFound` / `HelloAuth` so keepalives never starve behind bulk pulls; `dataSendQueue` enforces `32 MiB` backpressure while admitting a single legal ~`64 MiB` (`TunnelWireCodec.MAX_FRAME_BYTES`) frame when idle.
   - **45s read-idle watchdog & O(1) RAM gate**: Reconnects after 45s read silence; `BlobReq` checks `store.isBlobAvailableInRam` first so unknown hashes return `BlobNotFound` (`404 no-store`) with zero disk I/O.

6. **⑥ Stateless Zero-Second-Copy Origin Proxy (`:velocity-bridge`)**
   - **Single-allocation decode**: `BridgeOriginHttpHandler.decodeBlobRespDirectly` parses `BlobResp` headers directly from Netty `ByteBuf` and allocates `byte[len]` once, halving origin-pull heap allocation and `memcpy`.
   - **Coalescing, throttling & large-object overdraft**: `SingleFlightCoalescer` deduplicates concurrent misses; per-server `Semaphore` bounds fan-out; `TokenBucketRateLimiter` permits single-object overdraft whenever `availableTokens > 0` so large `.v22r` Bases never suffer permanent HTTP 503 under low upload caps.
   - **Auth hardening & immutable hot reload**: Unauthenticated WS frames cap at **4 KiB** with an absolute **15s handshake deadline** (non-binary frames close immediately); authenticated tunnels enforce a **60s read-idle zombie watchdog**. `/mctgbridge reload` and `/mctgbridge limits` atomically swap an immutable `BridgeConfig.RuntimeSnapshot` (lock-free HTTP hot path).

7. **⑦ Client Pure State Machine & High-Throughput Voxy Ingestion (`CdnClientSessionState` + `CdnLodFetcher` + `BandAwareVoxyIngester`)**
   - **Pure state machine with monotonic seq & tombstones**: `CdnClientSessionState` decouples scheduling from HTTP/Voxy I/O using an augmented AVL `RankedTable` for `O(log N)` distance-ranked queue/table management (`MAX_QUEUED_TASKS = 4096`, farthest-eviction & overflow refill) plus `TargetBase`/`TargetDelta` monotonic `seq` and `0L` tombstones; `v22-sync.bin` flushes atomically every 10s when dirty.
   - **Server-switch retry window**: When Voxy is still switching directories/engines, `BandAwareVoxyIngester` returns `IngestOutcome.RETRYABLE_NOT_READY`, triggering up to 8 exponential retries (`250ms → 500ms → 1s → 2s×5`, **11.75s** total window).
   - **Native 0-bit palette, division-free unpacking & `sky=15` air fill**: `bits == 0` constructs a native `SingleValuePalette` `PalettedContainer`; `bits > 0` unpacks via bit-shift loops with zero division/modulo. In sky-lit dimensions, high-altitude air (`sy > maxNonAirSy`) and cleared columns fill directly with `VOXY_SKY_LIT_AIR_ID` (`0x0F00_0000_0000_0000L`, `skyLight=15, blockLight=0`), while underground caves and non-skylight dimensions remain `skyLight=0`.

### 3. Concurrency Invariants & Lock-Ordering DAG

All locks strictly obey the acyclic ordering below (**never invert edges**, and **gameplay / Folia region threads must never acquire disk I/O or Zstd locks**):

```text
[1] Gameplay Capture / Dirty Mark (ultra-short pure-RAM locks; zero Zstd/disk I/O)
    Paper:    captureLocks[64]  ──► V22PublishPipeline.dirtyLock (pure-RAM leaf monitor)
    NeoForge: packLocks[64]     ──► V22PublishPipeline.dirtyLock (pure-RAM leaf monitor)

[2] Background Live Commit & Unload-Overflow Direct Write (gameplay threads never acquire directCommitLocks/columnCommitLocks)
    directCommitLocks[64] (optional; NeoForge overflow performs a brief RAM-only directCommitLocks[64] -> packLocks[64] check and releases packLocks before any Zstd/disk I/O)
      ──► V22PublishPipeline.columnCommitLocks[64]
            ──► { V22RegionStore.namespaceLock.readLock() -> RegionEntry.lock -> commitLogLock,
                  V22BeatStageBuffer.beatLock (acquired under columnCommitLocks after releasing store locks) }

[3] Background 64-Delta Base Compaction & Cold .mca / Offscreen Base Batch
    RegionEntry.mergeLock
      ──► { V22PublishPipeline.dirtyLock (pure-RAM live-column check),
            V22RegionStore.namespaceLock.readLock() -> RegionEntry.lock -> commitLogLock,
            V22BeatStageBuffer.beatLock (acquired under mergeLock after releasing store locks) }

[4] Tunnel Rotation / Namespace Switch / Atomic index.bin Snapshot / Close
    SubServerTunnelService.stateLock (optional outer lock; ws.sendBinary, readBlobBytes & callbacks run outside locks)
      ──► { ConnectionState.sendLock (leaf lock guarding controlSendQueue + dataSendQueue),
            V22RegionStore.namespaceLock.writeLock() -> RegionEntry.lock -> commitLogLock }

[5] Client Sync Persistence & Independent Leaf Monitors (never nested with V22RegionStore)
    - V22ClientSyncState: hot path locks leaf ClientRegionEntry only; 10s flushIfDirty snapshots under synchronized(this) -> synchronized(ClientRegionEntry), releasing ClientRegionEntry before atomic disk write under synchronized(this)
    - BridgeOriginHttpHandler.responseQueue (guards ordered HTTP/1.1 pipelining)
    - TokenBucketRateLimiter (synchronized this)
    - BandAwareVoxyIngester.columnLocks[256] (256-way per-column Voxy write stripes; never holds CdnClientSessionState locks)
```

### 4. Wire Formats, Storage & Security Invariants

- **Protocol Versions**: `BridgeControlWire.VERSION == 22`, `TunnelWireCodec.VERSION == 22`, `V22Codec.FORMAT_VERSION == 22`, `CdnIdentity.CURRENT_SCHEMA_VERSION == 22`.
- **Plain-HTTP URL Schema**:
  - `GET /v22/health` → `200 OK` (`Cache-Control: no-store`, exempt from `X-MCTG-Origin-Secret`)
  - `GET /v22/<cluster>/<server>/<worldHash12>/<incarnation>/<policyHash>/v22/base/<dim>/<rx16>_<rz16>/<xxh3Hex16>.v22r`
  - `GET /v22/<cluster>/<server>/<worldHash12>/<incarnation>/<policyHash>/v22/delta/<dim>/<rx16>_<rz16>/<cx>_<cz>/<xxh3Hex16>.v22c`
- **v22 Wire Framing (19-byte plaintext header)**: `magic="VML2"` (4B) + `version=22` (1B) + `kind` (`0=BASE .v22r`, `1=DELTA .v22c`, 1B) + `codec` (`0=RAW`, `1=ZSTD`, 1B) + `rawLen` (4B) + non-zero `XXH3-64` (8B). Supports the full Voxy safe vertical range `sectionY ∈ [-256, 255]` (up to 512 sections, natively handling tall custom worlds such as `[-4, 126]`). Decompression caps: **64 MiB** (Base) / **8 MiB** (Delta), checking Zstd `frameContentSize == declaredRaw <= maxRaw` before allocation and full `XXH3-64` after decompression.
- **Security Boundaries**: Optional static `X-MCTG-Origin-Secret` uses constant-time `MessageDigest.isEqual`; zero-regex `CdnUrlSchema.parse` prevents path traversal; external `.mcc` cap **16 MiB** and NBT `NbtAccounter` cap **64 MiB**; default `include_registry_in_policy_hash=false` preserves caches across mod updates.
- **Per-Thread CPU Pinning (`CpuAffinityBinder`)**: Reflective JNA `libc.sched_setaffinity(0, 128, mask)` scoped strictly to worker OS threads and intersected with Linux `Cpus_allowed_list` (Docker-safe), falling back cleanly off Linux.
- **Zstd Capsule (`ZstdRuntime`)**: Opaque private `zstd-jni` capsule with `AUTO` external-provider reuse (e.g. Axiom) for zero classpath/native conflicts.
