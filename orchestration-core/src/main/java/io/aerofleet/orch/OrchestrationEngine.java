package io.aerofleet.orch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * 应急任务编排引擎（M9 应急任务编排，T2 编排引擎核心）。
 * <p>
 * 核心职责：
 * <ul>
 *   <li>管理多个并发 OrchestrationPlan（ConcurrentHashMap + AtomicLong 生成 planId）</li>
 *   <li>驱动 5 阶段状态机：DISASTER_MAPPING → COVERAGE_PLANNING → NETWORK_DEPLOYMENT
 *       → CONTINUOUS_SERVICE → SELF_HEALING</li>
 *   <li>通过 4 个集成接口（Mesh/CellTower/SatRelay/Terrain）与各子系统协作，
 *       接口可为 null（表示该模块未启用），调用前 null 检查</li>
 *   <li>通过 {@link FleetCommandSink}（可 null）请求宿主执行部署——引擎只发请求，
 *       审批/仅空中机/载荷仅记录由宿主实现负责（PR3b-3）</li>
 *   <li>响应无人机丢失、低电量、地形变化等事件</li>
 *   <li>由 tick(nowMs) 周期驱动持续服务阶段</li>
 * </ul>
 * 线程安全：plans 用 ConcurrentHashMap，planId 用 AtomicLong，plan 内部自身线程安全。
 */
public class OrchestrationEngine {

    private static final Logger ORCH_LOG = Logger.getLogger("aerofleet.orch");

    private final ConcurrentHashMap<Long, OrchestrationPlan> plans;
    private final OrchestrationConfig config;
    private final AtomicLong planIdGenerator;

    // 集成接口（可为 null，表示该模块未启用）
    private final MeshIntegration meshIntegration;
    private final CellTowerIntegration cellIntegration;
    private final SatRelayIntegration satIntegration;
    private final TerrainIntegration terrainIntegration;

    // 机队状态端口（可为 null：回退到「电量 100%、位置=灾区中心」占位默认值）
    private final FleetStateProvider fleetStateProvider;

    // 机队执行端口（可为 null：阶段 2 仅记录部署台账，不下发部署请求）
    private final FleetCommandSink fleetCommandSink;

    // 动态重构器（PR4 自愈决策：MESH_SELF_HEAL vs FULL_REPLAN，阈值来自 config）
    private final DynamicReconfigurator reconfigurator;

    /**
     * 构造器（无机队状态端口：覆盖规划使用占位默认值，行为与迁移前一致）。
     *
     * @param config             编排配置
     * @param meshIntegration    mesh 集成接口（可 null）
     * @param cellIntegration    基站集成接口（可 null）
     * @param satIntegration     卫星中继集成接口（可 null）
     * @param terrainIntegration 地形集成接口（可 null）
     */
    public OrchestrationEngine(OrchestrationConfig config,
                               MeshIntegration meshIntegration,
                               CellTowerIntegration cellIntegration,
                               SatRelayIntegration satIntegration,
                               TerrainIntegration terrainIntegration) {
        this(config, meshIntegration, cellIntegration, satIntegration, terrainIntegration, null);
    }

    /**
     * 构造器（可注入机队状态端口）。
     *
     * @param config             编排配置
     * @param meshIntegration    mesh 集成接口（可 null）
     * @param cellIntegration    基站集成接口（可 null）
     * @param satIntegration     卫星中继集成接口（可 null）
     * @param terrainIntegration 地形集成接口（可 null）
     * @param fleetStateProvider 机队状态端口（可 null；null 时覆盖规划用占位默认值）
     */
    public OrchestrationEngine(OrchestrationConfig config,
                               MeshIntegration meshIntegration,
                               CellTowerIntegration cellIntegration,
                               SatRelayIntegration satIntegration,
                               TerrainIntegration terrainIntegration,
                               FleetStateProvider fleetStateProvider) {
        this(config, meshIntegration, cellIntegration, satIntegration, terrainIntegration,
                fleetStateProvider, null);
    }

    /**
     * 构造器（可注入机队状态端口 + 机队执行端口）。
     *
     * @param config             编排配置
     * @param meshIntegration    mesh 集成接口（可 null）
     * @param cellIntegration    基站集成接口（可 null）
     * @param satIntegration     卫星中继集成接口（可 null）
     * @param terrainIntegration 地形集成接口（可 null）
     * @param fleetStateProvider 机队状态端口（可 null；null 时覆盖规划用占位默认值）
     * @param fleetCommandSink   机队执行端口（可 null；null 时阶段 2 仅记录台账，
     *                           不下发部署请求——迁移前行为）
     */
    public OrchestrationEngine(OrchestrationConfig config,
                               MeshIntegration meshIntegration,
                               CellTowerIntegration cellIntegration,
                               SatRelayIntegration satIntegration,
                               TerrainIntegration terrainIntegration,
                               FleetStateProvider fleetStateProvider,
                               FleetCommandSink fleetCommandSink) {
        if (config == null) {
            throw new IllegalArgumentException("config must not be null");
        }
        this.config = config;
        this.plans = new ConcurrentHashMap<Long, OrchestrationPlan>();
        this.planIdGenerator = new AtomicLong(1);
        this.meshIntegration = meshIntegration;
        this.cellIntegration = cellIntegration;
        this.satIntegration = satIntegration;
        this.terrainIntegration = terrainIntegration;
        this.fleetStateProvider = fleetStateProvider;
        this.fleetCommandSink = fleetCommandSink;
        this.reconfigurator = new DynamicReconfigurator(config.heartbeatTimeoutMs,
                config.lowBatteryThreshold, config.criticalBatteryThreshold,
                config.coverageDeclineReplanThreshold);
    }

    /**
     * 启动一次应急任务编排。
     *
     * @param scenarioType 场景类型（0~3）
     * @param centerLat    灾区中心纬度（degE7）
     * @param centerLon    灾区中心经度（degE7）
     * @param radius       灾区半径（m）
     * @param droneIds     参与无人机 ID 列表
     * @return planId（全局唯一）
     */
    public long startOrchestration(int scenarioType, int centerLat, int centerLon,
                                   int radius, List<Integer> droneIds) {
        if (!config.enabled) {
            throw new IllegalStateException("OrchestrationEngine is disabled (config.enabled=false)");
        }
        if (plans.size() >= config.maxConcurrentPlans) {
            throw new IllegalStateException("Max concurrent plans reached: " + config.maxConcurrentPlans);
        }
        if (droneIds == null || droneIds.size() > config.maxDrones) {
            throw new IllegalArgumentException("droneIds count must be in [1," + config.maxDrones + "]");
        }

        long planId = planIdGenerator.getAndIncrement();
        OrchestrationPlan plan = new OrchestrationPlan(planId, scenarioType,
                centerLat, centerLon, radius, droneIds);
        plans.put(planId, plan);

        logEvent(plan, "PlanCreated scenario=" + scenarioType + " drones=" + droneIds.size());
        ORCH_LOG.info("Orchestration plan " + planId + " created (scenario=" + scenarioType + ")");

        // 从阶段 0 开始执行
        executePhase(plan, 0);
        return planId;
    }

    /**
     * 中止编排计划：当前阶段 → ABORTED。
     *
     * @param planId 计划 ID
     */
    public void abortOrchestration(long planId) {
        OrchestrationPlan plan = plans.get(planId);
        if (plan == null) {
            ORCH_LOG.warning("abortOrchestration: plan " + planId + " not found");
            return;
        }
        OrchestrationState current = plan.getCurrentPhaseState();
        current.abort();
        logEvent(plan, "PlanAborted phase=" + current.getPhase().label);
        ORCH_LOG.info("Orchestration plan " + planId + " aborted at phase " + current.getPhase().label);
    }

    /**
     * 移除计划（释放计划表）。用于宿主侧计划生命周期管理（云端 abort/淘汰后不再需要
     * 引擎侧状态），避免 plans 只增不减导致 maxConcurrentPlans 被永久占满。
     * <p>
     * 幂等：计划不存在返回 false。
     *
     * @param planId 计划 ID
     * @return true=已移除；false=计划不存在
     */
    public boolean removePlan(long planId) {
        return plans.remove(planId) != null;
    }

    /**
     * 查询计划。
     *
     * @param planId 计划 ID
     * @return 计划对象，不存在返回 null
     */
    public OrchestrationPlan getPlan(long planId) {
        return plans.get(planId);
    }

    /**
     * 无人机丢失事件：从 mesh 移成移除节点，记录日志。
     *
     * @param droneId 无人机 ID
     */
    public void onDroneLost(int droneId) {
        if (meshIntegration != null) {
            meshIntegration.removeNode(droneId);
        }
        if (cellIntegration != null) {
            cellIntegration.removeCellTower(droneId);
        }
        for (OrchestrationPlan plan : plans.values()) {
            if (!plan.getDroneIds().contains(droneId)) {
                continue;
            }
            logEvent(plan, "DroneLost droneId=" + droneId);
            plan.setCurrentPriority(2);  // 提升优先级
            // PR4 自愈闭环：持续服务中丢机 → 结束 phase3、进入 phase4 重规划
            if (plan.getCurrentPhase() == OrchestrationPhase.CONTINUOUS_SERVICE
                    && plan.getCurrentPhaseState().getStatus()
                    == OrchestrationState.Status.RUNNING) {
                plan.setLastLostDroneId(droneId);
                OrchestrationState service = plan.getCurrentPhaseState();
                service.complete();
                logEvent(plan, "PhaseComplete " + service.getPhase().label);
                if (plan.advancePhase()) {
                    executePhase(plan, plan.getCurrentPhaseIndex());
                }
            }
        }
        ORCH_LOG.warning("Drone lost: " + droneId);
    }

    /**
     * 低电量事件。
     *
     * @param droneId 无人机 ID
     * @param battery 当前电量（%）
     */
    public void onLowBattery(int droneId, int battery) {
        for (OrchestrationPlan plan : plans.values()) {
            if (plan.getDroneIds().contains(droneId)) {
                if (battery <= config.criticalBatteryThreshold) {
                    logEvent(plan, "CriticalBattery droneId=" + droneId + " battery=" + battery);
                    plan.setCurrentPriority(2);
                } else if (battery <= config.lowBatteryThreshold) {
                    logEvent(plan, "LowBattery droneId=" + droneId + " battery=" + battery);
                }
            }
        }
        if (battery <= config.criticalBatteryThreshold) {
            ORCH_LOG.warning("Critical battery: droneId=" + droneId + " battery=" + battery);
        }
    }

    /**
     * 地形变化事件：触发灾区重测绘（简化为记录日志）。
     *
     * @param gridX 网格 X
     * @param gridY 网格 Y
     */
    public void onTerrainChanged(int gridX, int gridY) {
        for (OrchestrationPlan plan : plans.values()) {
            logEvent(plan, "TerrainChanged grid=(" + gridX + "," + gridY + ")");
        }
        ORCH_LOG.info("Terrain changed at grid (" + gridX + "," + gridY + ")");
    }

    /**
     * 执行指定阶段：启动状态、调用对应 doXxx、完成或失败。
     *
     * @param plan       计划
     * @param phaseIndex 阶段序号
     */
    private void executePhase(OrchestrationPlan plan, int phaseIndex) {
        OrchestrationState state = plan.getPhaseState(phaseIndex);
        try {
            state.start();
            logEvent(plan, "PhaseStart " + state.getPhase().label);

            switch (phaseIndex) {
                case 0:
                    doDisasterMapping(plan);
                    break;
                case 1:
                    doCoveragePlanning(plan);
                    break;
                case 2:
                    doNetworkDeployment(plan);
                    break;
                case 3:
                    doContinuousService(plan);
                    break;
                case 4:
                    doSelfHealing(plan);
                    break;
                default:
                    throw new IllegalStateException("Unknown phase index: " + phaseIndex);
            }

            // CONTINUOUS_SERVICE 不立即 complete，由 tick 驱动
            if (phaseIndex != 3) {
                state.complete();
                logEvent(plan, "PhaseComplete " + state.getPhase().label);
                // 自动推进到下一阶段（CONTINUOUS_SERVICE 除外，由 tick 推进）
                if (plan.advancePhase()) {
                    executePhase(plan, plan.getCurrentPhaseIndex());
                }
            }
        } catch (Exception e) {
            failPhase(plan, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    /**
     * 阶段 0：灾区测绘。调用 terrainIntegration 获取地形信息。
     * terrainIntegration 为 null 时跳过（空实现）。
     */
    private void doDisasterMapping(OrchestrationPlan plan) {
        if (terrainIntegration == null) {
            logEvent(plan, "DisasterMapping skipped (terrainIntegration=null)");
            return;
        }
        double centerLat = plan.getDisasterCenterLat() / 1e7;
        double centerLon = plan.getDisasterCenterLon() / 1e7;
        int terrainType = terrainIntegration.getTerrainType(centerLat, centerLon);
        boolean flightAllowed = terrainIntegration.isFlightAllowed(centerLat, centerLon, 100.0);
        logEvent(plan, "DisasterMapping terrainType=" + terrainType + " flightAllowed=" + flightAllowed);
    }

    /**
     * 阶段 1：覆盖规划。调用 {@link CoverageOptimizer} 生成最优部署方案。
     * <p>
     * 用配置参数构造 CoverageOptimizer，将参与无人机 ID 列表转换为 DroneInfo
     * （编排引擎仅有 ID，电量/位置/基站类型用默认值填充），执行覆盖优化后
     * 将 DeploymentPlan 与覆盖率写入 plan。
     */
    private void doCoveragePlanning(OrchestrationPlan plan) {
        double centerLat = plan.getDisasterCenterLat() / 1e7;
        double centerLon = plan.getDisasterCenterLon() / 1e7;
        List<Integer> droneIds = plan.getDroneIds();

        // 构建 DroneInfo 列表：优先用宿主注入的机队状态端口（真实电量/位置/能力）；
        // 未注入或端口返回空时回退到占位默认值（电量 100%、位置=灾区中心、LTE+WiFi），
        // 保证既有仿真/单测行为不变。
        Set<Integer> defaultCellTypes = new HashSet<>(Arrays.asList(1, 2));
        List<DroneInfo> drones = null;
        if (fleetStateProvider != null) {
            List<DroneInfo> snapshot = fleetStateProvider.snapshot(droneIds);
            if (snapshot != null && !snapshot.isEmpty()) {
                drones = snapshot;
                logEvent(plan, "CoveragePlanning fleetSnapshot drones=" + snapshot.size()
                        + "/" + droneIds.size());
            }
        }
        if (drones == null) {
            drones = new ArrayList<>();
            for (int id : droneIds) {
                drones.add(new DroneInfo(id, 100, centerLat, centerLon, defaultCellTypes));
            }
        }

        DeploymentPlan deploymentPlan = optimize(plan, drones);
        plan.setDeploymentPlan(deploymentPlan);
        int coveragePct = (int) Math.round(deploymentPlan.getCoverageRate());
        plan.setCoverageRate(coveragePct);
        logEvent(plan, "CoveragePlanning done (drones=" + deploymentPlan.getDeployments().size()
                + ", coverage=" + coveragePct + "%)");
    }

    /**
     * 用给定机队状态跑覆盖优化（阶段 1 与自愈重规划共用，PR4）。
     *
     * @param plan   计划（提供灾区中心/半径/场景）
     * @param drones 参与优化的机队状态
     * @return 部署方案
     */
    private DeploymentPlan optimize(OrchestrationPlan plan, List<DroneInfo> drones) {
        CoverageOptimizer optimizer = new CoverageOptimizer(
                config.coverageOptStepM, config.localOptRangeM,
                config.localOptIterations, config.meshOneHopRangeM);
        return optimizer.optimize(plan.getDisasterCenterLat() / 1e7,
                plan.getDisasterCenterLon() / 1e7, plan.getDisasterRadius(),
                drones, plan.getScenarioType());
    }

    /**
     * 阶段 2：组网部署。调用 mesh/cell/sat 集成接口部署。
     * 各接口为 null 时跳过对应子步骤。
     */
    private void doNetworkDeployment(OrchestrationPlan plan) {
        double centerLat = plan.getDisasterCenterLat() / 1e7;
        double centerLon = plan.getDisasterCenterLon() / 1e7;
        List<Integer> drones = plan.getDroneIds();

        // mesh 部署
        if (meshIntegration != null) {
            for (int id : drones) {
                meshIntegration.addNode(id, centerLat, centerLon);
            }
            logEvent(plan, "NetworkDeployment mesh nodes=" + drones.size());
        }

        // 基站部署（每 5 架选一架做基站，简化）
        if (cellIntegration != null) {
            int towerCount = 0;
            for (int i = 0; i < drones.size(); i += 5) {
                cellIntegration.createCellTower(drones.get(i), 0, centerLat, centerLon, 23);
                towerCount++;
            }
            logEvent(plan, "NetworkDeployment cellTowers=" + towerCount);
        }

        // 卫星中继（如果星链可用）
        if (satIntegration != null && satIntegration.isSatLinkAvailable()) {
            if (!drones.isEmpty()) {
                satIntegration.assignRelayRole(drones.get(0), 1);
                satIntegration.enableHapsRelay(drones.get(0));
            }
            logEvent(plan, "NetworkDeployment satRelay enabled");
        }

        // PR3b-3：机队执行端口。引擎只发部署请求，宿主负责「仅空中机 + 逐机审批」；
        // 单机拒绝/排队是正常控制面结果（accepted < requested），不让阶段失败。
        if (fleetCommandSink != null) {
            issueDeployments(plan, plan.getDeploymentPlan());
        }

        plan.setConnectRate(100);
    }

    /**
     * 经执行端口逐机请求部署 + 记录载荷（阶段 2 与自愈重规划共用，PR3b-3/PR4）。
     *
     * @param plan    计划
     * @param rawPlan plan 的 deploymentPlan 字段（Object 历史占位，显式收窄）
     */
    private void issueDeployments(OrchestrationPlan plan, Object rawPlan) {
        DeploymentPlan deploymentPlan = rawPlan instanceof DeploymentPlan dp ? dp : null;
        int requested = 0;
        int accepted = 0;
        if (deploymentPlan != null) {
            String missionRef = "orch-plan:" + plan.getPlanId();
            for (DroneDeployment deployment : deploymentPlan.getDeployments()) {
                requested++;
                try {
                    boolean ok = fleetCommandSink.reposition(deployment.droneId,
                            deployment.targetLat, deployment.targetLon,
                            deployment.targetAlt, missionRef);
                    if (ok) {
                        accepted++;
                    }
                    fleetCommandSink.recordPayload(deployment.droneId,
                            deployment.cellType, deployment.relayRole,
                            deployment.txPower, missionRef);
                } catch (Exception e) {
                    logEvent(plan, "FleetDeployment error drone=" + deployment.droneId
                            + " reason=" + (e.getMessage() != null
                            ? e.getMessage() : e.getClass().getSimpleName()));
                }
            }
        } else {
            logEvent(plan, "FleetDeployment skipped (no DeploymentPlan)");
        }
        logEvent(plan, "FleetDeployment requested=" + requested + " accepted=" + accepted);
    }

    /**
     * 阶段 3：持续服务。空实现，由 tick 驱动监控。
     */
    private void doContinuousService(OrchestrationPlan plan) {
        logEvent(plan, "ContinuousService entered (tick-driven)");
    }

    /**
     * 阶段 4：自愈重构（PR4）。
     * <p>
     * 由 {@link #onDroneLost} 在持续服务阶段触发：用宿主机队状态端口取「仍可用」的
     * 成员重跑覆盖优化，经 {@link DynamicReconfigurator} 决策：
     * <ul>
     *   <li>MESH_SELF_HEAL（覆盖下降 &lt; 阈值）：仅记录，不重发位置变更；</li>
     *   <li>FULL_REPLAN（覆盖下降 ≥ 阈值）：更新部署方案并经执行端口逐机请求
     *       （宿主审批后由分发器执行）。</li>
     * </ul>
     * 无状态端口/无可用成员时跳过（记录事件，不伪造重构）。
     */
    private void doSelfHealing(OrchestrationPlan plan) {
        int lost = plan.getLastLostDroneId();
        if (fleetStateProvider == null) {
            logEvent(plan, "SelfHealing skipped (fleetStateProvider=null) lostDrone=" + lost);
            return;
        }
        List<DroneInfo> remaining = fleetStateProvider.snapshot(plan.getDroneIds());
        if (remaining == null || remaining.isEmpty()) {
            logEvent(plan, "SelfHealing skipped (no available drones) lostDrone=" + lost);
            return;
        }
        int before = plan.getCoverageRate();
        DeploymentPlan replanned = optimize(plan, remaining);
        int after = (int) Math.round(replanned.getCoverageRate());
        ReconfigResult decision = reconfigurator.onDroneLost(
                plan.getPlanId(), lost, before, after);
        logEvent(plan, "SelfHealing decision=" + decision.type
                + " drones=" + remaining.size() + " coverage=" + before + "->" + after
                + " reason=" + decision.description);
        plan.setDeploymentPlan(replanned);
        plan.setCoverageRate(after);
        if (decision.type == ReconfigResult.Type.FULL_REPLAN && fleetCommandSink != null) {
            issueDeployments(plan, replanned);
        }
    }

    /**
     * 阶段转换：推进到新阶段并执行。
     *
     * @param plan     计划
     * @param newIndex 新阶段序号
     */
    private void transitionPhase(OrchestrationPlan plan, int newIndex) {
        logEvent(plan, "PhaseTransition " + plan.getCurrentPhase().label + " -> "
                + OrchestrationPhase.fromCode(newIndex).label);
        executePhase(plan, newIndex);
    }

    /**
     * 阶段失败处理：记录失败原因，可重试则重试，否则中止。
     *
     * @param plan   计划
     * @param reason 失败原因
     */
    private void failPhase(OrchestrationPlan plan, String reason) {
        OrchestrationState state = plan.getCurrentPhaseState();
        if (state.getStatus() == OrchestrationState.Status.RUNNING) {
            state.fail(reason);
        }
        logEvent(plan, "PhaseFail " + state.getPhase().label + " reason=" + reason
                + " retry=" + state.getRetryCount() + "/" + OrchestrationState.MAX_RETRY);

        if (state.canRetry() && state.getRetryCount() < config.maxRetryPerPhase) {
            try {
                state.retry();
                logEvent(plan, "PhaseRetry " + state.getPhase().label);
                executePhase(plan, plan.getCurrentPhaseIndex());
            } catch (IllegalStateException e) {
                logEvent(plan, "PhaseRetryExhausted " + state.getPhase().label);
                state.abort();
            }
        } else {
            state.abort();
            logEvent(plan, "PhaseAborted " + state.getPhase().label + " (retries exhausted)");
        }
    }

    /** 记录事件日志（带 planId 前缀）。 */
    private void logEvent(OrchestrationPlan plan, String event) {
        plan.logEvent(event);
    }

    /**
     * 周期 tick：由 VirtualDrone 调用驱动持续服务阶段。
     * 检查各 plan 当前阶段是否超时，超时则失败处理。
     *
     * @param nowMs 当前时间戳（ms）
     */
    public void tick(long nowMs) {
        for (OrchestrationPlan plan : plans.values()) {
            OrchestrationState current = plan.getCurrentPhaseState();
            if (current.getStatus() != OrchestrationState.Status.RUNNING) {
                continue;
            }
            // 超时检查
            long timeout = current.getPhase().timeoutMs;
            if (timeout != Long.MAX_VALUE && current.getStartTimeMs() > 0) {
                if (nowMs - current.getStartTimeMs() > timeout) {
                    failPhase(plan, "Timeout " + current.getPhase().label);
                }
            }
            // CONTINUOUS_SERVICE 阶段：可在此添加持续监控逻辑
        }
    }

    // ---- getters for testing/diagnostics ----

    public OrchestrationConfig getConfig() {
        return config;
    }

    public int getPlanCount() {
        return plans.size();
    }

}