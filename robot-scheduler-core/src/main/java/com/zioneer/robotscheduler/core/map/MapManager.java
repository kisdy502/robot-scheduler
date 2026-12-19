package com.zioneer.robotscheduler.core.map;

import com.zioneer.robotscheduler.core.repository.MapArchive;
import com.zioneer.robotscheduler.core.repository.MapArchiveRepository;
import com.zioneer.robotscheduler.core.routing.NavigationGraph;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

/** 地图生命周期与任务绑定入口；任务接纳和激活在同一监视器内串行决策。 */
@Slf4j
@Component
public class MapManager {
    public static final String STATUS_PUBLISHED = "published";
    private final MapMetadataParser parser;
    private final MapArchiveRepository archiveRepository;
    private volatile MapSnapshot activeSnapshot;
    private int activeBindings;
    private long generation;
    private Runnable onActivated;
    private Runnable staleRecoveryCleanup;
    private java.util.function.Supplier<java.util.List<String>> activationBlockers = java.util.List::of;
    /** 切图前排队任务批量终止回调：(mapName, version) → 被取消任务清单；仅替换已激活地图时调用。 */
    private java.util.function.BiFunction<String, String, java.util.List<String>> queuedTaskDiscarder;
    private String recoveryMapName;
    private String recoveryMapVersion;

    /** 恢复的占用只能解释为原地图资源；版本不符时停止启动，不能把旧占用套到新图。 */
    public synchronized void requireRecoveryMap(String name, String version) {
        if (name == null || version == null) {
            throw new MapActivationConflictException("恢复占用缺少地图版本，请先核对持久化状态");
        }
        if ((recoveryMapName != null && (!name.equals(recoveryMapName) || !version.equals(recoveryMapVersion)))
                || (activeSnapshot != null && (!name.equals(activeSnapshot.mapName())
                || !version.equals(activeSnapshot.version())))) {
            throw new MapActivationConflictException("恢复占用与加载地图版本不一致");
        }
        recoveryMapName = name;
        recoveryMapVersion = version;
    }

    /** 有恢复占用时不允许悄悄退回无图模式，否则无法解释旧资源和确认实际驻留。 */
    public synchronized void assertRecoveryMapLoaded() {
        if (recoveryMapName != null && activeSnapshot == null) {
            throw new MapActivationConflictException("恢复占用所需地图未加载，停止启动");
        }
    }

    public MapManager(MapMetadataParser parser, MapArchiveRepository archiveRepository) {
        this.parser = parser;
        this.archiveRepository = archiveRepository;
    }

    /** 门禁通过后、快照提交前清理旧运行态；清理失败时中止发布。 */
    public synchronized void setOnActivated(Runnable onActivated) {
        this.onActivated = onActivated;
    }

    /** 启动时恢复占用与存档地图版本不符：丢弃旧图占用（装配层注入，清内存 + 落库空快照）。 */
    public synchronized void setStaleRecoveryCleanup(Runnable staleRecoveryCleanup) {
        this.staleRecoveryCleanup = staleRecoveryCleanup;
    }

    /** 由装配层补充切图阻塞机器人清单（路线预约/停止确认；驻留不算）；空列表=无阻塞，激活时统一清理。 */
    public synchronized void setActivationBlockers(
            java.util.function.Supplier<java.util.List<String>> activationBlockers) {
        this.activationBlockers = java.util.Objects.requireNonNull(activationBlockers);
    }

    /** 由装配层注入排队任务批量终止（引擎 cancelQueuedTasksForMapSwitch）；替换已激活地图时在门禁前调用。 */
    public synchronized void setQueuedTaskDiscarder(
            java.util.function.BiFunction<String, String, java.util.List<String>> queuedTaskDiscarder) {
        this.queuedTaskDiscarder = java.util.Objects.requireNonNull(queuedTaskDiscarder);
    }

    /** 接纳任务时立即绑定，包含排队和自动分配等待阶段。无地图时也阻止中途加载地图。 */
    public synchronized MapBinding bindTask() {
        activeBindings++;
        return new MapBinding(this, activeSnapshot);
    }

    public Optional<MapSnapshot> activeSnapshot() {
        return Optional.ofNullable(activeSnapshot);
    }

    public Optional<MapMetadata> activeMetadata() {
        return activeSnapshot().map(MapSnapshot::metadata);
    }

    public Optional<NavigationGraph> activeGraph() {
        return activeSnapshot().map(MapSnapshot::graph);
    }

    public Instant loadedAt() {
        return activeSnapshot().map(MapSnapshot::loadedAt).orElse(null);
    }

    public boolean isLoaded() {
        return activeSnapshot != null;
    }

    public Optional<String> activeFloorId() {
        return activeSnapshot().map(MapSnapshot::defaultFloorId);
    }

    public boolean loadFromArchive() {
        return archiveRepository.findActive().map(archive -> {
            try {
                activate(parser.parse(archive.getMetadataJson()), archive, false);
                return true;
            } catch (MapMetadataException e) {
                log.error("存档地图解析失败: map={} version={} error={}",
                        archive.getMapName(), archive.getVersion(), e.getMessage());
                return false;
            }
        }).orElse(false);
    }

    public void loadFromFiles(String metadataJsonPath, String pgmPath, String yamlPath) {
        String json;
        try {
            json = Files.readString(Path.of(metadataJsonPath), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new MapMetadataException("地图文件加载失败: " + e.getMessage(), e);
        }
        MapMetadata metadata = parser.parse(json);
        activate(metadata, archive(metadata, json, pgmPath, yamlPath), false);
    }

    /** 上传仅 published 版本；拒绝时不更新地图存档，也不清理运行态。 */
    public MapMetadata activateFromJson(String json, String pgmPath, String yamlPath) {
        MapMetadata metadata = parser.parse(json);
        activate(metadata, archive(metadata, json, pgmPath, yamlPath), true);
        return metadata;
    }

    /** 预读地图名（附件存储 key 用；解析失败返回 _fallback，附件仍可上传仅归属弱化）。 */
    public String peekMapName(String json) {
        try {
            return parser.parse(json).getMapName();
        } catch (RuntimeException e) {
            return "_fallback";
        }
    }

    /** 预读版本（同 {@link #peekMapName}）。 */
    public String peekVersion(String json) {
        try {
            return parser.parse(json).getVersionInfo().getVersion();
        } catch (RuntimeException e) {
            return "_fallback";
        }
    }

    /** 409 文案带阻塞机器人明细（外部作业/任务租约/停止确认挂起），超 20 台截断计数。 */
    private static String blockersMessage(java.util.List<String> blockers) {
        String detail = blockers.size() <= 20 ? String.join("、", blockers)
                : String.join("、", blockers.subList(0, 20)) + " 等共 " + blockers.size() + " 台";
        return "仍有任务执行或交通占用（停止确认中），阻塞机器人: " + detail
                + "；请等待任务结束、机器人静止后再切换";
    }

    private MapArchive archive(MapMetadata metadata, String json, String pgmPath, String yamlPath) {
        MapArchive archive = new MapArchive();
        archive.setMapName(metadata.getMapName());
        archive.setVersion(metadata.getVersionInfo().getVersion());
        archive.setStatus(metadata.getVersionInfo().getStatus());
        archive.setMetadataJson(json);
        archive.setPgmPath(pgmPath);
        archive.setYamlPath(yamlPath);
        return archive;
    }

    private synchronized void activate(MapMetadata metadata, MapArchive archive, boolean persist) {
        if (!STATUS_PUBLISHED.equals(metadata.getVersionInfo().getStatus())) {
            throw new MapMetadataException("只有 published 状态的地图版本才能激活");
        }
        boolean initialLoad = activeSnapshot == null && !persist && recoveryMapName != null;
        if (!initialLoad) {
            // 门禁收敛（2026-12-19）：只有移动中机器人挡切图。机器人门禁先行——
            // 被挡时排队任务原样保留；通过后立刻批量终止排队任务（未获租约、未下发运动，机器人 0 损失）。
            // 激活与准入（bindTask）同监视器串行：不会误杀门禁检查期间新准入的任务。
            java.util.List<String> blockers = activationBlockers.get();
            if (!blockers.isEmpty()) {
                throw new MapActivationConflictException(blockersMessage(blockers));
            }
            if (queuedTaskDiscarder != null) {
                java.util.List<String> discarded = queuedTaskDiscarder.apply(
                        metadata.getMapName(), metadata.getVersionInfo().getVersion());
                if (!discarded.isEmpty()) {
                    log.info("地图切换 {}:{}：旧图排队任务批量取消 {} 个",
                            metadata.getMapName(), metadata.getVersionInfo().getVersion(), discarded.size());
                }
            }
        }
        if (activeBindings > 0) {
            throw new MapActivationConflictException("地图仍有 " + activeBindings + " 个使用绑定，请等待任务退出后再切换");
        }
        if (initialLoad && recoveryMapName != null && (!recoveryMapName.equals(metadata.getMapName())
                || !recoveryMapVersion.equals(metadata.getVersionInfo().getVersion()))) {
            // 旧图资源 ID 在新图无意义：丢弃旧占用（含落库清理）而不是拒绝启动——
            // 在线机器人会随位置帧在新图重新登记驻留；清理失败则中止启动（不能带着无法解释的占用继续）
            log.warn("启动地图 {}:{} 与恢复占用地图 {}:{} 版本不一致，丢弃旧图占用（在线机器人将重新登记驻留）",
                    metadata.getMapName(), metadata.getVersionInfo().getVersion(),
                    recoveryMapName, recoveryMapVersion);
            if (staleRecoveryCleanup != null) {
                staleRecoveryCleanup.run();
            }
            recoveryMapName = null;
            recoveryMapVersion = null;
        }
        // 构图失败时旧快照、存档均不变；门禁通过后才执行清理与存档。
        NavigationGraph graph = NavigationGraph.from(metadata);
        if (onActivated != null && !initialLoad) {
            // 启动恢复加载不触发切图清理：恢复占用的语义就是延续旧图；且此时 activeSnapshot
            // 尚为 null，清理只能清内存无法落库，会把"旧图驻留"变成切图后版本不一致的启动砖
            onActivated.run();
        }
        if (persist) {
            archiveRepository.findByMapNameAndVersion(archive.getMapName(), archive.getVersion())
                    .ifPresentOrElse(existing -> {
                        archive.setId(existing.getId());
                        // 重传同名版本也刷新激活时间：重启按 activated_at 倒序取"最后激活的图"，
                        // 保留旧值会让先激活的旧图在重启后反而被加载
                        archive.setActivatedAt(Instant.now());
                        archiveRepository.update(archive);
                    }, () -> archiveRepository.save(archive));
        }
        activeSnapshot = new MapSnapshot(metadata.getMapName(), metadata.getVersionInfo().getVersion(),
                ++generation, metadata, graph, Instant.now(), archive.getPgmPath(), archive.getYamlPath());
        log.info("地图已激活: map={} version={} generation={}",
                activeSnapshot.mapName(), activeSnapshot.version(), activeSnapshot.generation());
    }

    /** 绑定关闭幂等，可由排队取消和执行线程退出分别调用。 */
    public static final class MapBinding implements AutoCloseable {
        private final MapManager owner;
        private final MapSnapshot snapshot;
        private boolean closed;

        private MapBinding(MapManager owner, MapSnapshot snapshot) {
            this.owner = owner;
            this.snapshot = snapshot;
        }

        public Optional<MapSnapshot> snapshot() {
            return Optional.ofNullable(snapshot);
        }

        @Override
        public void close() {
            synchronized (owner) {
                if (!closed) {
                    closed = true;
                    owner.activeBindings--;
                }
            }
        }
    }
}
