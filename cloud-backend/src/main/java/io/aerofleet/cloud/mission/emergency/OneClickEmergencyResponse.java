package io.aerofleet.cloud.mission.emergency;

import io.aerofleet.cloud.api.service.EmergencyOrchService;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;


/**
 * 一键应急响应服务。
 * <p>
 * 自动执行完整应急流程：接报→研判→部署→执行，根据事件类型匹配预设方案，
 * 自动分配可用无人机，调用 {@link EmergencyOrchService} 启动编排任务。
 * <p>
 * 基于应急救援行业最佳实践，针对不同灾害类型预设标准响应方案：
 * <ul>
 *   <li>火灾：6 架无人机，2km 半径，指挥中继优先</li>
 *   <li>地震：12 架无人机，5km 半径，搜救优先</li>
 *   <li>洪水：8 架无人机，3km 半径，测绘预警优先</li>
 *   <li>泥石流：8 架无人机，3km 半径，区域测绘优先</li>
 *   <li>安防报警：4 架无人机，1km 半径，监控中继优先</li>
 *   <li>其他：4 架无人机，1km 半径，常规响应</li>
 * </ul>
 */
@Service
public class OneClickEmergencyResponse {

    private static final Logger log = LoggerFactory.getLogger(OneClickEmergencyResponse.class);

    private final EmergencyCommandWorkflow workflow;
    private final EmergencyOrchService orchService;
    private final DeviceRegistry deviceRegistry;

    public OneClickEmergencyResponse(EmergencyCommandWorkflow workflow,
                                     EmergencyOrchService orchService,
                                     DeviceRegistry deviceRegistry) {
        this.workflow = workflow;
        this.orchService = orchService;
        this.deviceRegistry = deviceRegistry;
    }

    /**
     * 自动执行完整应急流程（研判→部署→执行）。
     * <p>
     * 前提：命令已创建（处于 RECEIVED 阶段）。本方法自动完成：
     * <ol>
     *   <li>预设研判：根据事件类型匹配标准方案</li>
     *   <li>自动部署：分配可用无人机、生成部署计划</li>
     *   <li>自动执行：调用 EmergencyOrchService 启动编排；编排启动失败则命令进入 FAILED
     *       （不会进入 EXECUTING，也不会记录虚构的 planId）</li>
     * </ol>
     *
     * @param cmdId 命令 ID
     * @return 更新后的命令（EXECUTING 或 FAILED），若命令不存在返回 null
     */
    public EmergencyCommand execute(String cmdId) {
        EmergencyCommand cmd = workflow.getCommand(cmdId);
        if (cmd == null) {
            log.warn("one-click: command {} not found", cmdId);
            return null;
        }

        log.info("one-click emergency response started: id={} type={}", cmdId, cmd.getIncidentType());

        // 1. 预设研判
        EmergencyCommand assessed = presetAssess(cmd);
        if (assessed == null) {
            log.warn("one-click: assess failed for {}", cmdId);
            return null;
        }

        // 2. 自动部署
        EmergencyCommand deployed = autoDeploy(assessed);
        if (deployed == null) {
            log.warn("one-click: deploy failed for {}", cmdId);
            return null;
        }
        if (deployed.getCurrentPhase() == EmergencyCommandPhase.FAILED) {
            log.warn("one-click: deployment failed for {}, marked FAILED", cmdId);
            return deployed;
        }

        // 3. 先调用 EmergencyOrchService 启动编排；只有真的拿到 planId 才进入 EXECUTING。
        // 失败（startOrchestration 返回 -1）时如实进入 FAILED，不能继续记录 plan -1 started。
        long planId = startOrchestration(deployed);
        if (planId < 0) {
            EmergencyCommand failed = workflow.transitionPhase(cmdId,
                    EmergencyCommandPhase.FAILED, "one-click", "orchestration failed to start");
            if (failed != null) {
                failed.appendExecutionLog("orchestration failed; execution not started");
                log.warn("one-click: orchestration failed for {}, marked FAILED", cmdId);
                return failed;
            }
            log.warn("one-click: orchestration failed for {}, could not mark FAILED", cmdId);
            return null;
        }

        // 4. 编排已启动，再推进到 EXECUTING；若此处状态竞态失败，回滚编排计划并如实失败。
        EmergencyCommand executing = workflow.startExecution(cmdId, "one-click");
        if (executing == null) {
            orchService.abort(planId);
            EmergencyCommand failed = workflow.transitionPhase(cmdId,
                    EmergencyCommandPhase.FAILED, "one-click", "start execution failed");
            if (failed != null) {
                failed.appendExecutionLog("start execution failed; orchestration plan "
                        + planId + " aborted");
                return failed;
            }
            log.warn("one-click: start execution failed for {} after plan {} started", cmdId, planId);
            return null;
        }

        executing.appendExecutionLog("orchestration plan " + planId + " started by one-click");
        log.info("one-click emergency response completed: id={} planId={}", cmdId, planId);

        return executing;
    }

    /**
     * 预设研判逻辑：根据事件类型匹配标准响应方案。
     * <p>
     * 不同事件类型对应不同的研判结论、建议无人机数量、响应半径和优先级。
     *
     * @param cmd 应急指挥命令（应处于 RECEIVED 阶段）
     * @return 研判后的命令，若阶段非法返回 null
     */
    public EmergencyCommand presetAssess(EmergencyCommand cmd) {
        PresetPlan preset = presetFor(cmd.getIncidentType());
        String assessment = buildAssessment(cmd, preset);
        return workflow.assess(cmd.getId(), assessment, "one-click-assess");
    }

    /**
     * 自动部署逻辑：选择当前租户可见的在线无人机、生成部署计划。
     * <p>
     * 只从 {@link DeviceRegistry#all()}（已按租户可见性过滤）里取 {@code online}
     * 设备，先筛掉电量明显不足（&lt; {@value #MIN_DEPLOY_BATTERY_PERCENT}%，电量未知不筛），
     * 再按「距事发点距离 → 电量 → sysid」排序取前 {@code preset.droneCount} 台。无在线可见设备时
     * 不造“1..N 架次”，而是把命令转入 FAILED 并记录原因，随后不会启动编排；
     * 可用数量少于预设时按实际可用数量降级部署，并在 executionLog 记明降级。
     *
     * @param cmd 应急指挥命令（应处于 ASSESSED 阶段）
     * @return 部署后的命令，若阶段非法返回 null
     */
    public EmergencyCommand autoDeploy(EmergencyCommand cmd) {
        PresetPlan preset = presetFor(cmd.getIncidentType());

        // 可见性由 DeviceRegistry.all() 负责（租户/设备 Key）；只能使用真实在线设备。
        List<DroneSnapshot> onlineVisible = deviceRegistry.all().stream()
                .filter(s -> s.online)
                .toList();
        if (onlineVisible.isEmpty()) {
            String reason = "deployment failed: no online drones in current tenant";
            log.warn("one-click {}: {}", cmd.getId(), reason);
            EmergencyCommand failed = workflow.transitionPhase(cmd.getId(),
                    EmergencyCommandPhase.FAILED, "one-click", reason);
            if (failed != null) {
                failed.appendExecutionLog(reason);
                return failed;
            }
            return null;
        }
        // 选机：电量达标优先 → 距事发点距离 → 电量 → sysid，确定性可复现。
        // 电量未知（-1）不排除；位置未知（NaN）视为最远，避免用“不知道在哪”的机器抢占。
        List<DroneSnapshot> ranked = rankDeploymentCandidates(onlineVisible, cmd.getLocation());
        List<Integer> drones = ranked.stream()
                .limit(preset.droneCount)
                .map(s -> s.sysid)
                .toList();
        cmd.assignDrones(new java.util.LinkedHashSet<>(drones));

        EmergencyCommand.DeploymentPlan plan = new EmergencyCommand.DeploymentPlan(
                "auto-" + cmd.getIncidentType().name().toLowerCase(java.util.Locale.ROOT),
                preset.strategy,
                preset.estimatedDurationMin,
                preset.communicationRelay);
        EmergencyCommand deployed = workflow.deploy(cmd.getId(), plan, "one-click-deploy");
        if (deployed != null && drones.size() < preset.droneCount) {
            deployed.appendExecutionLog(String.format(
                    "degraded deployment: assigned %d of %d preferred online drones",
                    drones.size(), preset.droneCount));
        }
        if (deployed != null) {
            deployed.appendExecutionLog(String.format(
                    "selected by distance/battery: %d candidate(s), min battery %d%%",
                    onlineVisible.size(), MIN_DEPLOY_BATTERY_PERCENT));
        }
        return deployed;
    }

    /** 应急部署的最低可用电量（%）。低于此值的在线机只在没有更优候选时使用。 */
    static final int MIN_DEPLOY_BATTERY_PERCENT = 20;

    /**
     * 选机排序：先排除电量低于门限的在线机（电量未知 -1 视为不排除；若全部低于门限则回退用全部），
     * 再按「距事发点距离升序 → 电量降序 → sysid 升序」排序。
     * 位置未知（NaN）按无限远处理；距离相同再比电量，最后用 sysid 保证确定性。
     */
    static List<DroneSnapshot> rankDeploymentCandidates(List<DroneSnapshot> online,
                                                        EmergencyCommand.Location incident) {
        List<DroneSnapshot> capable = online.stream()
                .filter(s -> s.battery < 0 || s.battery >= MIN_DEPLOY_BATTERY_PERCENT)
                .toList();
        List<DroneSnapshot> pool = capable.isEmpty() ? online : capable;
        return pool.stream()
                .sorted(Comparator
                        .comparingDouble((DroneSnapshot s) -> distanceToIncidentM(s, incident))
                        .thenComparing(Comparator.comparingInt((DroneSnapshot s) -> s.battery).reversed())
                        .thenComparingInt(s -> s.sysid))
                .toList();
    }

    /** 无人机到事发点的地面距离（米）；位置未知返回 +∞。 */
    private static double distanceToIncidentM(DroneSnapshot s, EmergencyCommand.Location incident) {
        if (incident == null || Double.isNaN(s.lat) || Double.isNaN(s.lon)) {
            return Double.POSITIVE_INFINITY;
        }
        return haversineM(s.lat, s.lon, incident.getLat(), incident.getLon());
    }

    /** 球面距离（米），与 DefectService/SquadDispatcher 的口径一致。 */
    static double haversineM(double lat1, double lon1, double lat2, double lon2) {
        double earthRadius = 6_371_000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * earthRadius * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    // =====================================================================
    // 内部辅助
    // =====================================================================

    /** 调用 EmergencyOrchService 启动编排任务。 */
    private long startOrchestration(EmergencyCommand cmd) {
        int scenarioType = toScenarioType(cmd.getIncidentType());
        int centerLat = toE7(clamp(cmd.getLocation().getLat(), -90.0, 90.0));
        int centerLon = toE7(clamp(cmd.getLocation().getLon(), -180.0, 180.0));
        PresetPlan preset = presetFor(cmd.getIncidentType());
        List<Integer> droneIds = new ArrayList<>(cmd.getAssignedDrones());
        if (droneIds.isEmpty()) {
            droneIds = Arrays.asList(1);
        }
        try {
            long planId = orchService.start(scenarioType, centerLat, centerLon,
                    preset.radius, droneIds);
            log.info("one-click orchestration started: cmdId={} planId={} scenario={} drones={}",
                    cmd.getId(), planId, scenarioType, droneIds.size());
            return planId;
        } catch (Exception e) {
            log.error("one-click orchestration failed: cmdId={}", cmd.getId(), e);
            cmd.appendExecutionLog("orchestration failed: " + e.getMessage());
            return -1;
        }
    }

    /** 构建研判结果文本。 */
    private String buildAssessment(EmergencyCommand cmd, PresetPlan preset) {
        return String.format(
                "事件类型：%s，严重级别：%s。%s。建议部署 %d 架无人机，响应半径 %d 米，预估时长 %d 分钟。优先级：%s。",
                cmd.getIncidentType().displayName(),
                cmd.getSeverity().name(),
                preset.assessment,
                preset.droneCount,
                preset.radius,
                preset.estimatedDurationMin,
                preset.strategy);
    }

    /** 事件类型 → EmergencyOrchService 场景类型映射。 */
    private static int toScenarioType(EmergencyCommand.IncidentType type) {
        return switch (type) {
            case EARTHQUAKE -> 0;
            case LANDSLIDE -> 1;
            case FIRE -> 2;
            default -> 3; // 自定义
        };
    }

    /** 经纬度（度）→ 1E7 度定点整数（与 AlarmToOrchBridge.toE7 一致，使用 Math.round 避免截断误差）。 */
    private static int toE7(double deg) {
        long scaled = Math.round(deg * 1E7);
        if (scaled > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        if (scaled < Integer.MIN_VALUE) {
            return Integer.MIN_VALUE;
        }
        return (int) scaled;
    }

    /** 将值钳位到 [min, max] 范围。 */
    private static double clamp(double value, double min, double max) {
        if (value < min) {
            return min;
        }
        if (value > max) {
            return max;
        }
        return value;
    }

    /** 事件类型 → 预设方案。 */
    static PresetPlan presetFor(EmergencyCommand.IncidentType type) {
        return switch (type) {
            case FIRE -> new PresetPlan(
                    "火灾现场监控与指挥中继，优先建立通信链路保障指挥调度",
                    "COMMAND_RELAY", 6, 2000, 120, "mesh+haps",
                    "指挥中继优先，6 架无人机组成通信中继网络，2km 范围实时监控火势蔓延");
            case EARTHQUAKE -> new PresetPlan(
                    "地震灾害应急搜救与通信覆盖，优先大面积搜救与生命探测",
                    "SEARCH_RESCUE", 12, 5000, 240, "mesh+leo",
                    "搜救优先，12 架无人机分区搜救，5km 范围生命探测与通信覆盖");
            case FLOOD -> new PresetPlan(
                    "洪水灾害区域测绘与预警，优先水域测绘和危险区域标识",
                    "MAPPING", 8, 3000, 180, "mesh+loro",
                    "测绘预警优先，8 架无人机水域测绘，3km 范围洪水演进监测");
            case LANDSLIDE -> new PresetPlan(
                    "泥石流灾害区域测绘与预警，优先地质灾害范围评估",
                    "MAPPING", 8, 3000, 180, "mesh+loro",
                    "区域测绘优先，8 架无人机地质灾害评估，3km 范围泥石流演进监测");
            case SECURITY_ALARM -> new PresetPlan(
                    "安防报警现场监控，优先目标区域监控和证据采集",
                    "SURVEILLANCE", 4, 1000, 60, "mesh",
                    "监控中继优先，4 架无人机目标区域监控，1km 范围实时视频回传");
            case OTHER -> new PresetPlan(
                    "应急响应，根据现场情况灵活部署",
                    "ROUTINE", 4, 1000, 90, "mesh",
                    "常规响应，4 架无人机现场勘察，1km 范围综合应急");
        };
    }

    /** 预设方案。 */
    static final class PresetPlan {
        final String assessment;
        final String strategy;
        final int droneCount;
        final int radius;
        final int estimatedDurationMin;
        final String communicationRelay;
        final String detail;

        PresetPlan(String assessment, String strategy, int droneCount, int radius,
                   int estimatedDurationMin, String communicationRelay, String detail) {
            this.assessment = assessment;
            this.strategy = strategy;
            this.droneCount = droneCount;
            this.radius = radius;
            this.estimatedDurationMin = estimatedDurationMin;
            this.communicationRelay = communicationRelay;
            this.detail = detail;
        }
    }
}
