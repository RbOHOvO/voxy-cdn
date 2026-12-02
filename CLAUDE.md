# Development Guide (`voxy-cdn`)

Repository: `voxy-cdn` (formerly `vss-mctg`; Minecraft **1.21.1**, **Java 21**, forked from `VoX/lod-server-support` `v0.23.0`, **v22 plain-HTTP 16×16 Base + 1×1 Delta two-beat architecture**).

## Module Map

- `:common` — Pure Java 21 core (zero Minecraft, NeoForge, Paper, Velocity, or Netty dependencies; `SubServerTunnelService` uses pure JDK 21 `java.net.http.WebSocket`). Houses `V22Codec`, `V22RegionStore` + `V22StorePersistence`, `V22BaseCompactor`, `V22PublishPipeline` + `V22BeatStageBuffer`, `V22ServerSyncHelper` (`BeatBroadcastPlan`), `V22ClientSyncState`, `SubServerTunnelService`, `SingleFlightCoalescer`, `TokenBucketRateLimiter`, `Xxh3Hash64`, `CdnIdentity`, `CdnUrlSchema`, `BridgeControlWire`, `TunnelWireCodec`, `AnvilRegionReader`, `OnDemandLodScheduler`, `CpuAffinityBinder`, and `ZstdRuntime`.
- `:velocity-bridge` — Velocity 3.4+ stateless plain-HTTP/1.1 + WebSocket origin proxy (`BridgeOriginServer`, `BridgeOriginHttpHandler`, `BridgeConfig` with immutable `RuntimeSnapshot` hot reload, `SubServerRegistry`, `VssMctgVelocityPlugin`; default port `25580`, WS `/v22/tunnel`, optional `X-MCTG-Origin-Secret`, zero-secondary-copy `decodeBlobRespDirectly`, zero Catalog / zero business Zstd decompression / zero MC control-plane interception).
- `:neoforge` — NeoForge 1.21.1 server + client mod: client pure state machine `CdnClientSessionState`, `CdnLodFetcher`, `BandAwareVoxyIngester`, `MctgClientNetBridge`, `VoxyVelocityLifecycleBridge`; server `MctgNeoServer`, `NeoForgePlayerSyncTracker`, `NeoForgeYBandPublisher`, `NeoForgeOnDemandLodService`, `NeoForgeOffscreenTerrainGen` (`SURFACE`/`FEATURES`/`FULL_CHUNK` with `CpuAffinityBinder`), `MctgServerConfig`, plus Create/Curios/Embeddium soft compat.
- `:paper` — Paper / Folia 1.21.1 plugin (compile-time Mojang-mapped NMS via Paperweight): `MctgPaperModule`, `PaperPlayerSyncManager`, `PaperYBandPublisher`, `PaperWorldHandler` dirty-event bridge, `PaperOnDemandLodService`, `PaperOffscreenTerrainGen` (`CpuAffinityBinder`), `PaperIdentityConfigurationHook`, `PaperMctgConfig`, Folia-safe schedulers, fail-closed Anti-Xray, Rich FarPlayers.
- `:xplat` / `:fabric` — Upstream LSS shared base & Fabric compatibility build.

## Build & Test Commands

```bash
# Core test suites
./gradlew :common:test --tests "dev.vox.lss.common.cdn.*" --tests "dev.vox.lss.common.store.ZstdRuntimeTest" \
          :velocity-bridge:test :neoforge:test :paper:test

# Release JARs
./gradlew :neoforge:vssJar :paper:vssJar :fabric:vssJar :velocity-bridge:shadowJar

# Packaging guardrails
python3 scripts/release_check.py --selftest
python3 tools/tests/check_artifacts.py
```

## Guardrails

- **Protected files (do not edit)**:
  1. `neoforge/src/main/java/dev/vox/lss/neoforge/LSSNeoPermissions.java`
  2. `neoforge/src/main/java/dev/vox/lss/neoforge/LSSNeoClientBootstrap.java`
  3. `paper/src/main/resources/plugin.yml`
  4. `.github/workflows/build.yml`
- **v22 Wire & Storage Invariants**:
  - Protocol versions: `BridgeControlWire.VERSION == 22`, `TunnelWireCodec.VERSION == 22`, `V22Codec.FORMAT_VERSION == 22`, `CdnIdentity.CURRENT_SCHEMA_VERSION == 22`.
  - Keep `:common` strictly free of MC/NeoForge/Paper/Velocity/Netty imports.
  - Keep Anti-Xray masking fail-closed before every CDN encode/publish path (live, unload, `.mca`, and offscreen terrain gen) and isolate `V22RegionStore` per full `CdnIdentity` subdirectory without deleting historical cache directories on policy switches.
  - Retain `CpuAffinityBinder` per-pool Linux thread core pinning and `FULL_CHUNK` offscreen terrain-gen mode.
- **Concurrency & Lock-Ordering DAG (never invert edges; gameplay threads must never hold Zstd/disk locks)**:
  - Gameplay capture/dirty mark: `captureLocks[64]` (Paper) / `packLocks[64]` (NeoForge) `->` `V22PublishPipeline.dirtyLock` (pure-RAM leaf monitor; zero Zstd/disk I/O).
  - Background live/overflow commit: optional `directCommitLocks[64]` (NeoForge performs a brief RAM-only `directCommitLocks[64] -> packLocks[64]` check and releases `packLocks[64]` before Zstd/disk I/O) `->` `V22PublishPipeline.columnCommitLocks[64] -> {V22RegionStore.namespaceLock.readLock() -> RegionEntry.lock -> commitLogLock, V22BeatStageBuffer.beatLock}`.
  - Background Base compaction & cold `.v22r` batching: `RegionEntry.mergeLock -> {V22PublishPipeline.dirtyLock, V22RegionStore.namespaceLock.readLock() -> RegionEntry.lock -> commitLogLock, V22BeatStageBuffer.beatLock}`.
  - Namespace switch / tunnel rotation / atomic `index.bin` snapshot / close: `SubServerTunnelService.stateLock -> {ConnectionState.sendLock (leaf), V22RegionStore.namespaceLock.writeLock() -> RegionEntry.lock -> commitLogLock}` (`ws.sendBinary`, `readBlobBytes`, and callbacks run outside both tunnel locks).
  - Client sync & independent leaf monitors: `V22ClientSyncState` snapshots under `synchronized (this) -> synchronized (ClientRegionEntry)` and releases leaf `ClientRegionEntry` before atomic disk write under `synchronized (this)`; `BridgeOriginHttpHandler.responseQueue`, `TokenBucketRateLimiter`, and `BandAwareVoxyIngester.columnLocks[256]` are independent leaf monitors that never nest with `V22RegionStore` or `CdnClientSessionState`.
- Never commit credentials, tokens, or test scratch directories.
