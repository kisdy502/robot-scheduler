package com.zioneer.robotscheduler.core.traffic;

import lombok.extern.slf4j.Slf4j;
import org.jgrapht.alg.connectivity.KosarajuStrongConnectivityInspector;
import org.jgrapht.graph.DefaultDirectedGraph;
import org.jgrapht.graph.DefaultEdge;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 等待环检测与解环（死锁止损）。
 *
 * <p>检测：WaitIntent（谁在等什么资源）× occupationSnapshot（资源归谁）→ 等待有向图，
 * Kosaraju 强连通分量 > 1 即循环等待组。</p>
 *
 * <p>解环（2026-12-01 小图 3 车实测死锁后补全）：单行环上两车各持窗口互相等待时，
 * 纯互斥永远无法自行解开——victim 选择后任务级失败止损，由上层重派。
 * 选择规则：环内被依赖最深者（多少人直接/间接等它释放）退让——释放收益最大；
 * 并列时取离目标更远者（沉没成本最小，由引擎按路线剩余长度评估）。
 * 不选物理 stop 后退：单行道无法倒车，任务级失败+重派是唯一现实解法，
 * 且复用现有终态/释放链路，对 RMS 零新协议。</p>
 *
 * <p>防抖：同一环组 90 秒只解一次（首次标记后等待方收口需要数个重试周期，
 * 期间重复标记会让两名成员同时失败，扩大化死锁损失）。</p>
 */
@Slf4j
@Component
public class DeadlockMonitor {

    /** 同一环组的解环冷却（毫秒）：victim 标记需要数个重试周期才被消费，期间不得重复选 victim。 */
    static final long RESOLVE_COOLDOWN_MILLIS = 90_000;

    private final WaitIntentRegistry waitIntents;
    private final TrafficRegistry trafficRegistry;
    /** victim 标记消费回调：robotCode → 引擎失败该机器人的当前任务（引擎注入，测试可替换）。 */
    private volatile VictimSink victimSink = VictimSink.NOOP;
    /** victim 评估回调：robotCode → 离目标剩余路线长度（米；未知返回 null）。 */
    private volatile RemainingDistance remainingDistance = robot -> null;
    /** 环组签名 → 最近一次解环时间（冷却防抖）。 */
    private final Map<String, Long> lastResolvedAt = new ConcurrentHashMap<>();

    public DeadlockMonitor(WaitIntentRegistry waitIntents, TrafficRegistry trafficRegistry) {
        this.waitIntents = waitIntents;
        this.trafficRegistry = trafficRegistry;
    }

    public void setVictimSink(VictimSink sink) {
        this.victimSink = sink == null ? VictimSink.NOOP : sink;
    }

    public void setRemainingDistance(RemainingDistance evaluator) {
        this.remainingDistance = evaluator == null ? robot -> null : evaluator;
    }

    public interface VictimSink {
        VictimSink NOOP = (robot, reason) -> false;
        /** 通知引擎将 robot 的当前任务以死锁原因失败；返回 false = 该机器人无可失败任务（环已自然解开）。 */
        boolean failTask(String robotCode, String reason);
    }

    public interface RemainingDistance {
        Double remainingMeters(String robotCode);
    }

    public Map<String, List<String>> waitingFor() {
        var occupied = trafficRegistry.occupationSnapshot();
        Map<String, List<String>> waiting = new TreeMap<>();
        for (var intent : waitIntents.snapshot()) {
            List<String> blockers = waitIntents.blockers(intent, occupied).stream()
                    .map(WaitIntentRegistry.Blocker::robotCode).toList();
            if (!blockers.isEmpty()) waiting.put(intent.robotCode(), blockers);
        }
        return java.util.Collections.unmodifiableMap(waiting);
    }

    @Scheduled(fixedDelay = 5000)
    public List<List<String>> detect() {
        var waiting = waitingFor();
        var graph = new DefaultDirectedGraph<String, DefaultEdge>(DefaultEdge.class);
        waiting.forEach((robot, blockers) -> {
            graph.addVertex(robot);
            blockers.forEach(graph::addVertex);
        });
        waiting.forEach((robot, blockers) -> blockers.forEach(blocker -> graph.addEdge(robot, blocker)));
        List<List<String>> groups = new KosarajuStrongConnectivityInspector<>(graph).stronglyConnectedSets()
                .stream().filter(group -> group.size() > 1)
                .map(group -> group.stream().sorted().toList())
                .sorted(java.util.Comparator.comparing(group -> group.get(0))).toList();
        for (var group : groups) {
            String victim = resolveVictim(group, waiting);
            log.warn("检测到循环等待组: {}，等待关系={}，victim={}",
                    group, waiting.entrySet().stream()
                            .filter(entry -> group.contains(entry.getKey())).toList(), victim);
            if (victim != null && victimSink.failTask(victim, String.format(
                    "检测到交通死锁（循环等待组 %s），本任务作为退让方失败止损，请重新派发", group))) {
                log.warn("死锁解环: 已将 {} 的当前任务标记为失败（退让方），其余成员将随后续资源释放恢复",
                        victim);
            }
        }
        return groups;
    }

    /**
     * victim 选择：① 出度最大者（多少人在等它 → 释放收益）② 并列取离目标更远者（沉没成本）。
     * 环已处于冷却期（成员的任务尚在失败收口中）返回 null 不重复解。
     */
    private String resolveVictim(List<String> group, Map<String, List<String>> waiting) {
        String signature = String.join("|", group);
        long now = System.currentTimeMillis();
        Long lastAt = lastResolvedAt.get(signature);
        if (lastAt != null && now - lastAt < RESOLVE_COOLDOWN_MILLIS) {
            return null;
        }
        String victim = group.stream()
                .max(Comparator.<String>comparingInt(robot -> robotInDegree(robot, waiting))
                        .thenComparing(remainingDistance::remainingMeters,
                                Comparator.nullsLast(Comparator.reverseOrder())))
                .orElse(null);
        if (victim != null) {
            lastResolvedAt.put(signature, now);
        }
        return victim;
    }

    /** robot 作为被等待者的直接入度（多少机器人直接等它）。 */
    private int robotInDegree(String robot, Map<String, List<String>> waiting) {
        int degree = 0;
        for (List<String> blockers : waiting.values()) {
            if (blockers.contains(robot)) degree++;
        }
        return degree;
    }
}
