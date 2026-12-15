package io.aerofleet.cloud.dock;

import io.aerofleet.cloud.api.ListLimits;
import io.aerofleet.cloud.security.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 机巢核心服务（spec R1/R2/R3）：
 * <ul>
 *   <li>OSD 摄取：心跳、温度、电量落地；稳态迁移经状态机裁决（过渡态不被云端覆盖）</li>
 *   <li>命令下发：状态机硬校验 → 网关 → 过渡态；reboot 走 8s 定时器回 IDLE</li>
 *   <li>离线巡检：超时无心跳置 OFFLINE（不删记录）</li>
 *   <li>所有迁移写 dock_state_log（度量与审计数据源）</li>
 * </ul>
 */
@Service
public class DockService {

    private static final Logger log = LoggerFactory.getLogger(DockService.class);

    /** reboot 后回 IDLE 的固定延时（spec R2）。 */
    static final long REBOOT_MS = 8000;

    private final DockRepository docks;
    private final DockStateLogRepository stateLog;
    private final DockScheduleRepository schedules;
    private final DockRunLogRepository runLogs;
    private final DockStateMachine machine;
    private final DockGateway gateway;
    private final DockProperties props;

    /**
     * 设备注册表（可选：纯单测直接构造时为 null，归属校验跳过；生产由 Spring 注入）。
     * 用于校验「机巢绑定的 droneSysid」与「飞机归属租户」一致（PR3b-1 安全底座）。
     * 包级可见：测试可直接注入。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.aerofleet.cloud.gateway.DeviceRegistry deviceRegistry;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dock-reboot-timer");
        t.setDaemon(true);
        return t;
    });

    public DockService(DockRepository docks, DockStateLogRepository stateLog,
                       DockScheduleRepository schedules, DockRunLogRepository runLogs,
                       DockStateMachine machine, DockGateway gateway, DockProperties props) {
        this.docks = docks;
        this.stateLog = stateLog;
        this.schedules = schedules;
        this.runLogs = runLogs;
        this.machine = machine;
        this.gateway = gateway;
        this.props = props;
    }

    // ------------------------------------------------------------------
    // 注册与查询
    // ------------------------------------------------------------------

    @Transactional
    public DockEntity register(String name, String model, String sn,
                               Double lat, Double lon, Integer droneSysid, String tenantId) {
        if (docks.findBySn(sn).isPresent()) {
            throw new IllegalStateException("dock sn already registered: " + sn);
        }
        // 归属校验（PR3b-1）：不允许把别家租户的飞机绑到本机巢
        Integer owner = validateDroneBinding(droneSysid, tenantId);
        DockEntity d = new DockEntity();
        d.name = name;
        d.model = model;
        d.sn = sn;
        d.lat = lat;
        d.lon = lon;
        d.droneSysid = droneSysid;
        // 未归属机巢绑定已归属飞机时，采纳飞机归属（避免"机巢未归属"成为跨租户缺口）
        d.tenantId = tenantId == null && owner != null ? String.valueOf(owner) : tenantId;
        d.tempWarnC = props.getTempWarnC();
        d.tempCritC = props.getTempCritC();
        return docks.save(d);
    }

    /**
     * 校验机巢绑定的 droneSysid 归属（PR3b-1）。
     * <p>
     * 规则（fail-closed）：设备必须已注册（未知 sysid 拒绝——不能预绑一个"未来会出现
     * 的 sysid"去蹭别家飞机）；机巢指定租户时，飞机必须已归属同一租户。
     *
     * @return 飞机的归属租户（null=未归属）；无 registry（纯单测）时返回 null 跳过校验
     * @throws IllegalArgumentException 未知设备 / 归属不匹配（Controller 映射 400）
     */
    private Integer validateDroneBinding(Integer droneSysid, String tenantId) {
        if (droneSysid == null || deviceRegistry == null) {
            return null;
        }
        if (!deviceRegistry.isKnownDevice(droneSysid)) {
            throw new IllegalArgumentException("drone sysid " + droneSysid
                    + " is not a known device; bind the dock after the drone has joined");
        }
        Integer owner = deviceRegistry.tenantOf(droneSysid);
        if (tenantId != null) {
            if (owner == null) {
                throw new IllegalArgumentException("drone sysid " + droneSysid
                        + " has no tenant; cannot bind it to tenant " + tenantId);
            }
            if (!tenantId.equals(String.valueOf(owner))) {
                throw new IllegalArgumentException("drone sysid " + droneSysid
                        + " belongs to tenant " + owner + ", not " + tenantId);
            }
        }
        return owner;
    }

    /**
     * OSD 上报的托管机归属校验（PR3b-1）：不匹配/未知时忽略该字段、保留旧值。
     * <p>
     * 未归属机巢收到已归属飞机上报时采纳飞机归属（一次性），之后任何跨租户上报都被拒绝。
     */
    private boolean ingestDroneBindingAllowed(DockEntity dock, int dockedDrone) {
        if (deviceRegistry == null) {
            return true; // 纯单测/未接线：保持旧行为
        }
        if (!deviceRegistry.isKnownDevice(dockedDrone)) {
            log.warn("dock {} OSD reports unknown drone sysid={}; ignore binding",
                    dock.sn, dockedDrone);
            return false;
        }
        Integer owner = deviceRegistry.tenantOf(dockedDrone);
        if (owner == null) {
            // 已知但未归属：与机巢归属无法互证，忽略绑定（不采纳、不猜测）
            log.warn("dock {} OSD reports unassigned drone sysid={}; ignore binding",
                    dock.sn, dockedDrone);
            return false;
        }
        String ownerTenant = String.valueOf(owner);
        if (dock.tenantId == null) {
            // 未归属机巢：OSD 是低可信输入，禁止借上报"认领"租户
            log.warn("dock {} unassigned, OSD reports tenant-{} drone sysid={}; "
                            + "ignore binding (assign tenant via admin API first)",
                    dock.sn, ownerTenant, dockedDrone);
            return false;
        }
        if (!dock.tenantId.equals(ownerTenant)) {
            log.warn("dock {} (tenant {}) OSD reports drone sysid={} owned by tenant {}; ignore binding",
                    dock.sn, dock.tenantId, dockedDrone, ownerTenant);
            return false;
        }
        return true;
    }

    /**
     * 全部机巢（全局管理员/无租户上下文视角）。
     * <p>
     * 带租户上下文的调用方请用 {@link #listVisible()}——直接返回全表会让任一租户
     * 的 OBSERVER 看到别人的机巢与位置。
     */
    public List<DockEntity> list() {
        return listVisible(null);
    }

    /** HTTP 列表端点：统一 limit（缺省 200、上限 2000）。 */
    public List<DockEntity> list(Integer limit) {
        return listVisible(limit);
    }

    /**
     * 按当前请求的租户域过滤后的机巢列表。
     * <p>
     * 口径与 {@code AlarmEventStore.isVisibleTo()} / {@code DeviceRegistry.isVisibleTo()}
     * 一致：有效租户为 null = 全局管理员（含 dev-mode）看全部；否则只看本租户；
     * {@code tenantId} 为 null 的「未归属」机巢对任何具体租户都不可见。
     */
    public List<DockEntity> listVisible() {
        return listVisible(null);
    }

    /** 按租户域过滤并限制条数（HTTP 列表端点用）。 */
    public List<DockEntity> listVisible(Integer limit) {
        Pageable page = PageRequest.of(0, ListLimits.clamp(limit));
        String scope = scopeOf(TenantContext.getEffectiveTenantId());
        if (scope == null) {
            return docks.findAll(page).getContent();
        }
        return docks.findByTenantIdOrderById(scope, page);
    }

    /**
     * 租户域（{@link TenantContext} 的 Integer）→ dock 表里的 tenantId 串。
     * <p>
     * null（全局管理员）映射为 null = 不过滤；{@link TenantContext#NO_ACCESS} 映射为
     * 哨兵串（DB 里不可能有这种值，效果=什么都看不到，而不是当成全局管理员）。
     */
    private static String scopeOf(Integer effectiveTenantId) {
        if (effectiveTenantId == null) {
            return null;
        }
        if (TenantContext.NO_ACCESS.equals(effectiveTenantId)) {
            return "\u0000no-access";
        }
        return String.valueOf(effectiveTenantId);
    }

    /**
     * 管理员显式改机巢归属（PR3b-1）：OSD 不得认领、register 后也无其它改口，
     * 未归属机巢的绑定/纠错只能走这里。
     * <p>
     * 约束：已绑定飞机时，新租户必须与飞机归属一致（null=解绑——解绑后调度执行前
     * 校验会因 dock 租户≠飞机归属而拒绝，不会误飞）。
     *
     * @throws IllegalArgumentException 机巢不可见/不存在；或与飞机归属不一致
     */
    @Transactional
    public DockEntity assignTenant(Long id, String tenantId) {
        DockEntity d = get(id);
        if (tenantId != null && d.droneSysid != null && deviceRegistry != null) {
            if (!deviceRegistry.isKnownDevice(d.droneSysid)) {
                throw new IllegalArgumentException("bound drone sysid " + d.droneSysid
                        + " is not a known device");
            }
            Integer owner = deviceRegistry.tenantOf(d.droneSysid);
            if (owner == null || !tenantId.equals(String.valueOf(owner))) {
                throw new IllegalArgumentException("bound drone sysid " + d.droneSysid
                        + " belongs to tenant " + owner + ", not " + tenantId);
            }
        }
        d.tenantId = tenantId;
        DockEntity saved = docks.save(d);
        log.info("dock {} tenant assigned to {}", d.sn, tenantId);
        return saved;
    }

    /**
     * 按 SN 取机巢（带租户可见性校验）。不可见与不存在同样应答「unknown」，
     * 不制造跨租户探测面（OSD 写入口使用）。
     *
     * @throws IllegalArgumentException 不存在或对当前租户不可见
     */
    public DockEntity getVisibleBySn(String sn) {
        DockEntity d = docks.findBySn(sn)
                .orElseThrow(() -> new IllegalArgumentException("unknown dock sn " + sn));
        if (!isVisibleTo(d, TenantContext.getEffectiveTenantId())) {
            throw new IllegalArgumentException("unknown dock sn " + sn);
        }
        return d;
    }

    /**
     * 按 ID 取机巢；租户域不可见时一律视为"不存在"（不泄露存在性）。
     *
     * @throws IllegalArgumentException 不存在或无权访问
     */
    public DockEntity get(Long id) {
        DockEntity d = docks.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("unknown dock " + id));
        if (!isVisibleTo(d, TenantContext.getEffectiveTenantId())) {
            throw new IllegalArgumentException("unknown dock " + id);
        }
        return d;
    }

    /** 机巢租户可见性判定（口径见 {@link #listVisible()}）。 */
    private static boolean isVisibleTo(DockEntity dock, Integer effectiveTenantId) {
        if (dock == null) {
            return false;
        }
        String scope = scopeOf(effectiveTenantId);
        return scope == null || scope.equals(dock.tenantId);
    }

    public List<DockStateLogEntity> recentLog(Long dockId, int limit) {
        // 先过可见性：越权 dockId 与不存在的 dockId 同样应答，不制造探测面
        get(dockId);
        // limit<=0 表示"全部"：语义与旧行为一致（机巢状态流水通常远小于此，
        // 真到上限时调用方该传 limit）。
        if (limit <= 0) {
            return stateLog.findByDockIdOrderByTsDesc(dockId);
        }
        // LIMIT 下推数据库：不再全量取回再 subList（机巢秒级变更，表可达几十万行）
        return stateLog.findByDockIdOrderByTsDesc(dockId,
                org.springframework.data.domain.PageRequest.of(0, limit));
    }

    // ------------------------------------------------------------------
    // OSD 摄取（机巢 → 云）
    // ------------------------------------------------------------------

    /**
     * 处理一条机巢 OSD。
     *
     * @param sn          机巢 SN
     * @param reported    机巢自报稳态（可空 = 不请求迁移）
     * @param temperature 温度（可空）
     * @param batteryPct  备电电量（可空）
     * @param dockedDrone 托管机 sysid（可空）
     */
    @Transactional
    public DockEntity ingestOsd(String sn, DockState reported, Double temperature,
                                Integer batteryPct, Integer dockedDrone) {
        DockEntity d = docks.findBySn(sn)
                .orElseThrow(() -> new IllegalArgumentException("unknown dock sn " + sn));
        d.lastHeartbeatMs = System.currentTimeMillis();
        if (temperature != null) {
            d.temperatureC = temperature;
        }
        if (batteryPct != null) {
            d.batteryPct = batteryPct;
        }
        if (dockedDrone != null) {
            // 归属校验（PR3b-1）：OSD 报来的托管机若不属于本机巢租户，忽略该字段并 WARN。
            // MQTT 线程路径：不抛异常（否则一条脏帧会打断整个 OSD 消费），保留旧值。
            if (ingestDroneBindingAllowed(d, dockedDrone)) {
                d.droneSysid = dockedDrone;
            }
        }

        // 温度裁决优先于状态迁移：临界温度直接置 FAULT（spec R2）
        if (d.temperatureC != null) {
            if (d.temperatureC >= d.tempCritC && d.state != DockState.FAULT) {
                transition(d, DockState.FAULT,
                        String.format("temperature %.1fC >= critical %.1fC", d.temperatureC, d.tempCritC));
            } else if (d.temperatureC >= d.tempWarnC && d.state != DockState.FAULT) {
                log.warn("dock {} temperature excursion: {}C >= warn {}C (state={})",
                        d.sn, String.format("%.1f", d.temperatureC), d.tempWarnC, d.state);
                // 温度告警事件留痕（度量 tempExcursions 的数据源）——不迁移状态
                stateLog.save(logEntry(d, d.state, d.state,
                        String.format("temp-warning: %.1fC", d.temperatureC)));
            }
        }

        // 上下线：首次心跳 OFFLINE → 机巢自报稳态（缺省 IDLE）
        if (d.state == DockState.OFFLINE) {
            transition(d, reported != null ? reported : DockState.IDLE, "osd heartbeat (online)");
        } else if (reported != null && machine.canFollowOsd(d.state, reported)) {
            // 过渡态由机巢推进到稳态（OPENING→OPEN 等）；FAULT 不被 OSD 覆盖
            transition(d, reported, "osd state follow");
        }

        d.updatedAtMs = System.currentTimeMillis();
        return docks.save(d);
    }

    // ------------------------------------------------------------------
    // 命令下发（云 → 机巢）
    // ------------------------------------------------------------------

    /**
     * 下发动作命令：状态机裁决 → 网关 → 记录过渡态。
     * 非法迁移抛 {@link IllegalDockTransitionException}（控制器 409）；
     * 通道失败抛 {@link DockGateway.DockGatewayException}（控制器 504）。
     */
    @Transactional
    public Map<String, Object> sendCommand(Long dockId, DockCommand command) {
        DockEntity d = get(dockId);
        if (d.rebootUntilMs > System.currentTimeMillis()) {
            throw new IllegalDockTransitionException(d.state, command);
        }
        DockState target = machine.apply(d.state, command);
        if (target != null) {
            // 先记过渡态再发命令：通道失败时状态由使能层回滚（见 catch）
            DockState before = d.state;
            transition(d, target, "command " + command.method());
            try {
                DockGateway.DockReply reply = gateway.sendCommand(d.sn, command, Map.of());
                if (!reply.ok()) {
                    transition(d, before, "command " + command.method() + " rejected by dock: result=" + reply.result());
                    throw new DockGateway.DockGatewayException(
                            "dock rejected command: result=" + reply.result() + " " +
                                    (reply.message() == null ? "" : reply.message()));
                }
                d.updatedAtMs = System.currentTimeMillis();
                docks.save(d);
                return Map.of("dockId", d.id, "sn", d.sn, "method", command.method(),
                        "state", d.state.name(), "transport", gateway.transportName(),
                        "tid", reply.tid());
            } catch (DockGateway.DockGatewayException e) {
                // 通道不可达：回滚过渡态，如实向上抛（不留下卡死的 OPENING）；
                // 过渡原因会进状态记录——只留自建短句，底层异常文本进日志（#250 口径）
                log.warn("dock {} command {} transport failed", d.id, command.method(), e);
                transition(d, before, "command " + command.method() + " transport failed");
                d.updatedAtMs = System.currentTimeMillis();
                docks.save(d);
                throw e;
            }
        }
        // REBOOT：转发给机巢（真机重启），本地登记 8s 后回 IDLE 并清 FAULT。
        // 转发失败如实抛（504），不假装已重启。
        gateway.sendCommand(d.sn, command, Map.of());
        scheduleReboot(d);
        d.updatedAtMs = System.currentTimeMillis();
        docks.save(d);
        return Map.of("dockId", d.id, "sn", d.sn, "method", command.method(),
                "state", d.state.name(), "rebootUntilMs", d.rebootUntilMs);
    }

    private void scheduleReboot(DockEntity d) {
        d.rebootUntilMs = System.currentTimeMillis() + REBOOT_MS;
        final Long dockId = d.id;
        timer.schedule(() -> {
            try {
                DockEntity fresh = docks.findById(dockId).orElse(null);
                if (fresh == null) {
                    return;
                }
                fresh.rebootUntilMs = 0;
                if (fresh.state == DockState.FAULT || fresh.state == DockState.MAINTENANCE) {
                    DockState before = fresh.state;
                    fresh.state = DockState.IDLE;
                    stateLog.save(logEntry(fresh, before, DockState.IDLE, "reboot completed"));
                }
                fresh.updatedAtMs = System.currentTimeMillis();
                docks.save(fresh);
                log.info("dock {} reboot completed, state={}", fresh.sn, fresh.state);
            } catch (Exception e) {
                log.warn("dock reboot timer failed: {}", e.getMessage());
            }
        }, REBOOT_MS, TimeUnit.MILLISECONDS);
    }

    // ------------------------------------------------------------------
    // 定时任务管理（spec R4）
    // ------------------------------------------------------------------

    /** 创建定时任务；cron 语法错误立即拒绝（不让坏任务进库静默不触发）。 */
    @Transactional
    public DockScheduleEntity createSchedule(Long dockId, String name, String cronExpr,
                                             String waypointsJson, boolean enabled) {
        return createSchedule(dockId, name, cronExpr, waypointsJson, null, enabled);
    }

    /**
     * 创建定时任务（可带巡检模板）。
     * <p>
     * {@code inspectionTemplateId} 非空时，本轮无人值守任务会创建巡检任务并按模板规划航线；
     * 为空则保持旧行为（只飞 {@code waypoints}，不产出巡检报告）。
     */
    @Transactional
    public DockScheduleEntity createSchedule(Long dockId, String name, String cronExpr,
                                             String waypointsJson, String inspectionTemplateId,
                                             boolean enabled) {
        get(dockId); // 404 语义
        if (cronExpr == null || !CronExpression.isValidExpression(cronExpr)) {
            throw new IllegalArgumentException("invalid cron expression: " + cronExpr);
        }
        DockScheduleEntity s = new DockScheduleEntity();
        s.dockId = dockId;
        s.name = name;
        s.cronExpr = cronExpr;
        s.waypoints = waypointsJson;
        s.inspectionTemplateId = inspectionTemplateId == null || inspectionTemplateId.isBlank()
                ? null : inspectionTemplateId;
        s.enabled = enabled;
        // 首次触发点由调度器 poll 时登记（不在创建时计算，避免与调度器时钟口径分叉）
        return schedules.save(s);
    }

    public List<DockScheduleEntity> listSchedules(Long dockId) {
        get(dockId);
        return schedules.findByDockIdOrderById(dockId);
    }

    /** 机巢运行记录（无人值守架次，含 inspectionTaskId 关联）查询。 */
    public List<DockRunLogEntity> listRuns(Long dockId) {
        get(dockId); // 404 语义
        return runLogs.findByDockIdOrderByStartedAtDesc(dockId);
    }

    @Transactional
    public DockScheduleEntity setScheduleEnabled(Long dockId, Long scheduleId, boolean enabled) {
        DockScheduleEntity s = schedules.findById(scheduleId)
                .filter(x -> java.util.Objects.equals(x.dockId, dockId))
                .orElseThrow(() -> new IllegalArgumentException("unknown schedule " + scheduleId));
        s.enabled = enabled;
        if (!enabled) {
            s.nextDueMs = null; // 重新启用时重算触发点
        }
        return schedules.save(s);
    }

    @Transactional
    public void deleteSchedule(Long dockId, Long scheduleId) {
        DockScheduleEntity s = schedules.findById(scheduleId)
                .filter(x -> java.util.Objects.equals(x.dockId, dockId))
                .orElseThrow(() -> new IllegalArgumentException("unknown schedule " + scheduleId));
        schedules.delete(s);
    }

    // ------------------------------------------------------------------
    // 离线巡检
    // ------------------------------------------------------------------

    /** 超过 offlineAfterPeriods × heartbeatPeriodMs 无心跳 → OFFLINE（不删记录）。 */
    @Scheduled(fixedDelayString = "${aerofleet.dock.heartbeat-period-ms:5000}")
    @Transactional
    public void offlineSweep() {
        long cutoff = System.currentTimeMillis()
                - props.getOfflineAfterPeriods() * props.getHeartbeatPeriodMs();
        for (DockEntity d : docks.findAll()) {
            if (d.state != DockState.OFFLINE && d.lastHeartbeatMs > 0 && d.lastHeartbeatMs < cutoff) {
                transition(d, DockState.OFFLINE,
                        "heartbeat timeout (" + props.getOfflineAfterPeriods() + " periods)");
                d.updatedAtMs = System.currentTimeMillis();
                docks.save(d);
            }
        }
    }

    // ------------------------------------------------------------------

    /** 状态迁移统一出口：写日志 + 更新状态。非法迁移由调用方先经状态机裁决。 */
    void transition(DockEntity d, DockState to, String reason) {
        if (to == null || to == d.state) {
            return;
        }
        DockState from = d.state;
        d.state = to;
        d.updatedAtMs = System.currentTimeMillis();
        stateLog.save(logEntry(d, from, to, reason));
        log.info("dock {} state {} -> {} ({})", d.sn, from, to, reason);
    }

    private DockStateLogEntity logEntry(DockEntity d, DockState from, DockState to, String reason) {
        DockStateLogEntity e = new DockStateLogEntity();
        e.dockId = d.id;
        e.fromState = from;
        e.toState = to;
        e.reason = reason;
        e.ts = System.currentTimeMillis();
        return e;
    }
}
