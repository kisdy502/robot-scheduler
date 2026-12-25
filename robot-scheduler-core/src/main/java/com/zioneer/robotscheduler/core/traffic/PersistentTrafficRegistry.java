package com.zioneer.robotscheduler.core.traffic;

import com.zioneer.robotscheduler.core.map.MapManager;
import com.zioneer.robotscheduler.core.repository.RobotRuntimeRepository;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** 单实例交通正本：写盘成功才确认申请/释放，提交结果不明时保守冻结候选资源，不能无记录放车。 */
@lombok.extern.slf4j.Slf4j
public class PersistentTrafficRegistry implements TrafficRegistry {
    private final InMemoryTrafficRegistry delegate = new InMemoryTrafficRegistry();
    private final RobotRuntimeRepository repository;
    private final MapManager maps;
    private TrafficEventSink eventSink = TrafficEventSink.NOOP;
    private final java.util.List<Audit> pendingEvents = new java.util.ArrayList<>();
    private record Audit(String robot, String action, List<String> resources, String detail) { }

    public PersistentTrafficRegistry(RobotRuntimeRepository repository, MapManager maps) {
        this.repository = repository;
        this.maps = maps;
        delegate.setEventSink((robot, action, resources, detail) ->
                pendingEvents.add(new Audit(robot, action, resources, detail)));
        for (TrafficSnapshot state : repository.findTraffic()) {
            if (!state.hasResources() && !state.awaitingStop()) continue;
            maps.requireRecoveryMap(state.mapName(), state.mapVersion());
            // 不能信任上次进程的 stop 接受标记；必须重新停止、重新采集连续位置帧。
            delegate.restoreState(new TrafficSnapshot(state.robotCode(), state.segmentIds(), state.waypointIds(),
                    state.dwellWaypointId(), state.dwellSegmentId(), state.needsStopConfirmation(), false,
                    state.acquiredAtMillis(), state.mapName(), state.mapVersion()));
        }
    }

    public synchronized void setEventSink(TrafficEventSink sink) {
        eventSink = sink == null ? TrafficEventSink.NOOP : sink;
    }

    private <T> T change(String robot, Supplier<T> action) {
        TrafficSnapshot before = delegate.stateOf(robot);
        TrafficSnapshot candidate = before;
        boolean storageAttempted = false;
        pendingEvents.clear();
        try {
            T result = action.get();
            TrafficSnapshot after = delegate.stateOf(robot);
            candidate = after;
            if (!before.equals(after)) {
                var map = maps.activeSnapshot().orElseThrow(() ->
                        new IllegalStateException("交通占用持久化需要已加载的地图版本"));
                storageAttempted = true;
                repository.saveTraffic(new TrafficSnapshot(robot, after.segmentIds(), after.waypointIds(),
                        after.dwellWaypointId(), after.dwellSegmentId(), after.awaitingStop(), after.stopAccepted(),
                        after.acquiredAtMillis(), map.mapName(), map.version()));
            }
            for (Audit event : pendingEvents) {
                try {
                    eventSink.record(event.robot(), event.action(), event.resources(), event.detail());
                } catch (RuntimeException failure) {
                    // 审计不是运行正本，写盘已经成功，审计故障不能回滚已确认的占用。
                    log.warn("交通审计失败: robot_code={} action={} error={}",
                            event.robot(), event.action(), failure.getMessage());
                }
            }
            return result;
        } catch (RuntimeException failure) {
            delegate.restoreState(before);
            if (storageAttempted) {
                // 连接在提交时断开，结果可能不确定；保守保留新旧资源并集，确认停止并成功落库后才收缩。
                Set<String> segments = new java.util.HashSet<>(before.segmentIds());
                segments.addAll(candidate.segmentIds());
                Set<String> points = new java.util.HashSet<>(before.waypointIds());
                points.addAll(candidate.waypointIds());
                if (before.dwellWaypointId() != null) points.add(before.dwellWaypointId());
                if (candidate.dwellWaypointId() != null) points.add(candidate.dwellWaypointId());
                if (before.dwellSegmentId() != null) segments.add(before.dwellSegmentId());
                if (candidate.dwellSegmentId() != null) segments.add(candidate.dwellSegmentId());
                delegate.restoreState(new TrafficSnapshot(robot, segments, points, before.dwellWaypointId(),
                        before.dwellSegmentId(), true, false, candidate.acquiredAtMillis(), null, null));
                log.error("运行正本写入失败，冻结候选资源等待停止确认: robot_code={}", robot, failure);
            }
            throw failure;
        } finally {
            pendingEvents.clear();
        }
    }

    @Override
    public synchronized boolean tryAcquire(String robot, List<String> segments, Set<String> points, Duration lease) {
        return change(robot, () -> delegate.tryAcquire(robot, segments, points, lease));
    }
    @Override
    public synchronized void releaseBehind(String robot, String point) {
        change(robot, () -> { delegate.releaseBehind(robot, point); return null; });
    }
    @Override
    public synchronized void releaseSegments(String robot, List<String> segments) {
        change(robot, () -> { delegate.releaseSegments(robot, segments); return null; });
    }
    @Override
    public synchronized void releaseAll(String robot) {
        change(robot, () -> { delegate.releaseAll(robot); return null; });
    }
    @Override
    public synchronized void releaseResources(String robot, List<String> segmentIds, Set<String> waypointIds) {
        change(robot, () -> { delegate.releaseResources(robot, segmentIds, waypointIds); return null; });
    }
    @Override
    public synchronized void releaseAllAndDwell(String robot, String point) {
        change(robot, () -> { delegate.releaseAllAndDwell(robot, point); return null; });
    }
    @Override
    public synchronized void updateDwell(String robot, String point, String segment) {
        if (!maps.isLoaded()) {
            // 无图模式：驻留是观测态而非互斥授予，只更新内存不落盘（无地图版本可写），
            // 不再每帧抛栈——地图上传激活后自动恢复落盘。申请/释放类操作仍走完整落盘校验。
            delegate.updateDwell(robot, point, segment);
            return;
        }
        change(robot, () -> { delegate.updateDwell(robot, point, segment); return null; });
    }
    @Override
    public synchronized boolean retainUntilStopped(String robot, String reason) {
        return change(robot, () -> delegate.retainUntilStopped(robot, reason));
    }
    @Override
    public synchronized void markStopAccepted(String robot) {
        change(robot, () -> { delegate.markStopAccepted(robot); return null; });
    }
    @Override
    public synchronized boolean confirmStopped(String robot, String point, String segment) {
        return change(robot, () -> delegate.confirmStopped(robot, point, segment));
    }
    @Override
    public synchronized java.util.List<String> degradeStaleStopHolds(long timeoutMillis, long offlineTimeoutMillis,
                                                                     java.util.function.Predicate<String> isOffline) {
        java.util.List<String> degraded = delegate.degradeStaleStopHolds(timeoutMillis, offlineTimeoutMillis, isOffline);
        // 降级落盘：释放的预约必须同步清库，否则重启恢复把冻结复活（0.5.0 触发④教训）
        var map = maps.activeSnapshot().orElse(null);
        for (String robot : degraded) {
            try {
                repository.saveTraffic(new TrafficSnapshot(robot, Set.of(), Set.of(),
                        null, null, false, false, 0,
                        map == null ? null : map.mapName(), map == null ? null : map.version()));
            } catch (RuntimeException failure) {
                log.warn("停止确认降级落库失败（重启后将重新降级）: robot_code={}", robot, failure);
            }
        }
        return degraded;
    }

    @Override
    public synchronized boolean forceReleaseStopHold(String robot, String reason) {
        boolean released = delegate.forceReleaseStopHold(robot, reason);
        if (!released) return false;
        // 与超时降级同通路落盘：清空行，重启不复活冻结预约（0.5.0 触发④教训）
        var map = maps.activeSnapshot().orElse(null);
        try {
            repository.saveTraffic(new TrafficSnapshot(robot, Set.of(), Set.of(),
                    null, null, false, false, 0,
                    map == null ? null : map.mapName(), map == null ? null : map.version()));
        } catch (RuntimeException failure) {
            log.warn("停止确认强制降级落库失败（重启后将重新降级）: robot_code={} error={}",
                    robot, failure.getMessage());
        }
        return true;
    }

    /** 幽灵占用强制清空：与停止确认强制降级同通路落盘——清空行，重启不复活幽灵占用。 */
    @Override
    public synchronized boolean forceReleaseTraffic(String robot, String reason) {
        boolean released = delegate.forceReleaseTraffic(robot, reason);
        if (!released) return false;
        var map = maps.activeSnapshot().orElse(null);
        try {
            repository.saveTraffic(new TrafficSnapshot(robot, Set.of(), Set.of(),
                    null, null, false, false, 0,
                    map == null ? null : map.mapName(), map == null ? null : map.version()));
        } catch (RuntimeException failure) {
            log.warn("幽灵占用强制清空落库失败（重启后将需再次清理）: robot_code={} error={}",
                    robot, failure.getMessage());
        }
        return true;
    }

    @Override
    public synchronized boolean isAwaitingStop(String robot) { return delegate.isAwaitingStop(robot); }
    @Override
    public synchronized boolean isStopAccepted(String robot) { return delegate.isStopAccepted(robot); }
    @Override
    public synchronized Set<String> occupiedSegments() { return delegate.occupiedSegments(); }
    @Override
    public synchronized Set<String> occupiedWaypoints() { return delegate.occupiedWaypoints(); }
    @Override
    public synchronized Set<String> occupiedSegmentsExcluding(String robot) {
        return delegate.occupiedSegmentsExcluding(robot);
    }
    @Override
    public synchronized Set<String> occupiedWaypointsExcluding(String robot) {
        return delegate.occupiedWaypointsExcluding(robot);
    }
    @Override
    public synchronized Map<String, OccupiedResources> occupationSnapshot() { return delegate.occupationSnapshot(); }
    @Override
    public synchronized boolean hasBlockingOccupations() { return delegate.hasBlockingOccupations(); }

    /** 切图清理必须落盘：内存清了但 DB 残留旧图驻留，重启恢复会因地图版本不符拒绝启动。
     *  落盘不依赖当前激活地图（启动丢弃场景地图尚未激活，空行带空图名，恢复时按无资源跳过）。 */
    @Override
    public synchronized void clearAllForMapSwitch() {
        java.util.Set<String> robots = new java.util.HashSet<>(delegate.occupationSnapshot().keySet());
        if (robots.isEmpty()) {
            return;
        }
        java.util.List<TrafficSnapshot> before = new java.util.ArrayList<>();
        for (String robot : robots) {
            before.add(delegate.stateOf(robot));
        }
        delegate.clearAllForMapSwitch();
        var map = maps.activeSnapshot().orElse(null);
        try {
            for (String robot : robots) {
                repository.saveTraffic(new TrafficSnapshot(robot, Set.of(), Set.of(), null, null,
                        false, false, 0, map == null ? null : map.mapName(),
                        map == null ? null : map.version()));
            }
        } catch (RuntimeException failure) {
            for (TrafficSnapshot state : before) {
                delegate.restoreState(state);
            }
            throw failure;
        }
    }
    @Override
    public synchronized String dwellOwner(String point) { return delegate.dwellOwner(point); }
    @Override
    public synchronized String dwellSegmentOwner(String segment) { return delegate.dwellSegmentOwner(segment); }
    @Override
    public synchronized Set<String> heldSegmentsOf(String robot) { return delegate.heldSegmentsOf(robot); }
    @Override
    public synchronized Set<String> heldWaypointsOf(String robot) { return delegate.heldWaypointsOf(robot); }
    @Override
    public synchronized int activeLeaseHolderCount() { return delegate.activeLeaseHolderCount(); }
    @Override
    public synchronized int tryAcquireWithCapacity(String robot, List<String> segmentIds, Set<String> waypointIds,
                                                   Duration lease, int capacity) {
        return change(robot, () -> delegate.tryAcquireWithCapacity(robot, segmentIds, waypointIds, lease, capacity));
    }
    @Override
    public synchronized String waypointOwnerOf(String waypointId) { return delegate.waypointOwnerOf(waypointId); }
    @Override
    public synchronized String segmentOwnerOf(String segmentId) { return delegate.segmentOwnerOf(segmentId); }
}
