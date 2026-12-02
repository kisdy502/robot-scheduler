package com.zioneer.robotscheduler.core.traffic;

import com.zioneer.robotscheduler.core.map.MapManager;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 活动路线注册表：机器人当前任务规划路线的有序快照（前端可视化数据源）。
 *
 * <p>生命周期与任务租约一致：TaskExecutionEngine 获取交通租约成功时 register（整条途经点序列），
 * 分段导航每到达一个途经点 advance（进度推进），任务终态/取消/机器人下线时 clear。
 * 内存态（随任务生灭的瞬时数据，不落库）；历史审计走任务终态事件的 detail.route_waypoints。</p>
 */
@Component
public class ActiveRouteRegistry {

    private final MapManager mapManager;
    private final Map<String, ActiveRoute> routesByRobot = new ConcurrentHashMap<>();

    /** 机器人是否在移动（对向威胁判定的资格谓词）：等待中的机器人没在动，其 claim 不构成对向。 */
    private volatile java.util.function.Predicate<String> robotMoving = robot -> false;

    public ActiveRouteRegistry(MapManager mapManager) {
        this.mapManager = mapManager;
    }

    public void setRobotMovingPredicate(java.util.function.Predicate<String> predicate) {
        this.robotMoving = predicate == null ? robot -> false : predicate;
    }

    /** 注册/覆盖机器人路线（同机新任务或停靠段导航会覆盖旧路线）。 */
    public void register(String robotCode, String taskId, String floorId, List<String> waypointIds) {
        register(robotCode, taskId, floorId, waypointIds, mapManager.activeGraph().orElse(null));
    }

    /** 使用任务绑定的图解析坐标，避免注册路线时再次读取当前地图。 */
    public void register(String robotCode, String taskId, String floorId, List<String> waypointIds,
                         com.zioneer.robotscheduler.core.routing.NavigationGraph graph) {
        List<RouteWaypoint> waypoints = new ArrayList<>(waypointIds.size());
        for (String id : waypointIds) {
            Double x = null;
            Double y = null;
            if (graph != null && graph.isLoaded()) {
                var waypoint = graph.waypoint(floorId, id)
                        .or(() -> graph.waypointByIdOrName(floorId, id))
                        .orElse(null);
                if (waypoint != null) {
                    x = waypoint.getX();
                    y = waypoint.getY();
                }
            }
            waypoints.add(new RouteWaypoint(id, x, y));
        }
        routesByRobot.put(robotCode, new ActiveRoute(robotCode, taskId, floorId,
                List.copyOf(waypoints), 0, System.currentTimeMillis()));
    }

    /** 机器人到达某途经点后推进进度（已到达索引）。 */
    public void advance(String robotCode, String reachedWaypointId) {
        ActiveRoute route = routesByRobot.get(robotCode);
        if (route == null) {
            return;
        }
        for (int i = 0; i < route.waypoints().size(); i++) {
            if (route.waypoints().get(i).id().equals(reachedWaypointId)) {
                if (i > route.progressIndex()) {
                    routesByRobot.put(robotCode, new ActiveRoute(robotCode, route.taskId(),
                            route.floorId(), route.waypoints(), i, System.currentTimeMillis()));
                }
                return;
            }
        }
    }

    /** 清除机器人路线（任务结束/取消/下线）。 */
    public void clear(String robotCode) {
        routesByRobot.remove(robotCode);
    }

    /** 清空全部路线（地图热切换：旧图点位坐标失效）。 */
    public void clearAll() {
        routesByRobot.clear();
    }

    /** 当前全部活动路线（按机器人排序，快照只读）。 */
    public List<ActiveRoute> snapshot() {
        return routesByRobot.values().stream()
                .sorted(Comparator.comparing(ActiveRoute::robotCode))
                .toList();
    }

    /**
     * 对向冲突检测：候选有序途经序列是否与其他机器人的活动路线在共享路段上反向 traversal。
     *
     * <p>双向车道路段两台机器人从两端各持窗口进入、中间相遇 = 对向死锁（无法倒车），
     * 必须在窗口申请时预防。判据：本方路线含相邻对 (a,b)，其他机器人剩余路线（progressIndex
     * 之后）含相邻对 (b,a)。同向重叠（convoy）不算冲突——纯互斥已保证串行通过。</p>
     *
     * <p>只统计正在移动的机器人（movingPredicate）：等待中机器人的 claim 只是意图，
     * 它没在动，把它算作对向威胁会把等待车也拦下（rolling 压测实测"改道后新窗口仍被
     * 对向占"的误伤来源）。等待车真正放行时它自身会重检对向，双向检查闭环不缺。</p>
     *
     * @param robotCode 本机（排除自己的路线）
     * @param orderedWaypointIds 候选窗口的有序途经点（单段边界扩展传 [from, to] 两元素即可）
     * @return 对向占用者（无冲突 null）；同段多方对向时返回路线更新时间最早者（先派发先行为）
     */
    public String findOpposingRobot(String robotCode, List<String> orderedWaypointIds) {
        if (orderedWaypointIds == null || orderedWaypointIds.size() < 2) {
            return null;
        }
        String winner = null;
        long winnerUpdatedAt = Long.MAX_VALUE;
        for (ActiveRoute route : routesByRobot.values()) {
            if (route.robotCode().equals(robotCode) || route.waypoints().size() < 2) {
                continue;
            }
            if (!robotMoving.test(route.robotCode())) {
                continue;
            }
            // 只看剩余路线：已走过的路段不会与本方未来窗口形成对向
            int from = Math.min(route.progressIndex(), route.waypoints().size() - 2);
            for (int i = 0; i < orderedWaypointIds.size() - 1; i++) {
                String a = orderedWaypointIds.get(i);
                String b = orderedWaypointIds.get(i + 1);
                if (a.equals(b)) continue;
                for (int j = from; j < route.waypoints().size() - 1; j++) {
                    if (b.equals(route.waypoints().get(j).id())
                            && a.equals(route.waypoints().get(j + 1).id())) {
                        if (route.updatedAtMillis() < winnerUpdatedAt) {
                            winnerUpdatedAt = route.updatedAtMillis();
                            winner = route.robotCode();
                        }
                        break;
                    }
                }
            }
        }
        return winner;
    }

    /** 路线途经点（坐标在注册时从活动地图解析；无图/点位缺失时为 null）。 */
    public record RouteWaypoint(String id, Double x, Double y) {
    }

    /** 机器人活动路线。 */
    public record ActiveRoute(String robotCode, String taskId, String floorId,
                              List<RouteWaypoint> waypoints, int progressIndex,
                              long updatedAtMillis) {
    }
}
