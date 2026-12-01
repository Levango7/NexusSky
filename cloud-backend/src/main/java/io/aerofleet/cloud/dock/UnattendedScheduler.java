package io.aerofleet.cloud.dock;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.gate.AutoCommandGate;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.inspection.InspectionTask;
import io.aerofleet.cloud.inspection.InspectionTaskService;
import io.aerofleet.cloud.inspection.Waypoint;
import io.aerofleet.cloud.mission.common.DroneCommandService;
import io.aerofleet.cloud.mission.common.MissionItemRequest;
import io.aerofleet.cloud.mission.common.MissionUploadResult;
import io.aerofleet.mavlink.messages.MissionItemInt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 无人值守定时任务（spec R4）。
 * <p>
 * 轮询 due 任务 → 前置门控（机巢状态/托管机/并发）→ 全链路编排：
 * 开门 → 等待 OPEN → arm → 上传任务 → MISSION_START → 监测落地（相对高度回 0）→ 关门。
 * 门控不满足记 {@code SKIPPED:reason} 并推进到下个周期，不堆积重试；
 * 同一机巢同时仅一个进行中任务（重复触发记 SKIPPED:busy）。
 * <p>
 * 飞控链路全部复用 {@link DroneCommandService}（不自建），完成判定用遥测
 * （曾起飞 corpus + 已落地）；超时按 {@code unattended-flight-timeout-min} 判 FAILED 并尝试关门。
 */
@Service
public class UnattendedScheduler {

    private static final Logger log = LoggerFactory.getLogger(UnattendedScheduler.class);

    private final DockScheduleRepository schedules;
    private final DockRunLogRepository runLogs;
    private final DockRepository docks;
    private final DockService dockService;
    private final InspectionTaskService inspectionTasks;
    private final DroneCommandService droneCmd;
    private final DeviceRegistry registry;
    private final DockProperties props;
    private final ObjectMapper mapper;
    /** 自动命令审批门：无人值守的 ARM/启动任务默认需人工确认（2026-11-30）。 */
    private final AutoCommandGate autoGate;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dock-unattended");
        t.setDaemon(true);
        return t;
    });

    public UnattendedScheduler(DockScheduleRepository schedules, DockRunLogRepository runLogs,
                               DockRepository docks, DockService dockService,
                               DroneCommandService droneCmd, DeviceRegistry registry,
                               DockProperties props, ObjectMapper mapper,
                               InspectionTaskService inspectionTasks, AutoCommandGate autoGate) {
        this.schedules = schedules;
        this.runLogs = runLogs;
        this.docks = docks;
        this.dockService = dockService;
        this.inspectionTasks = inspectionTasks;
        this.droneCmd = droneCmd;
        this.registry = registry;
        this.props = props;
        this.mapper = mapper;
        this.autoGate = autoGate;
    }

    // ------------------------------------------------------------------
    // 轮询
    // ------------------------------------------------------------------

    @Scheduled(fixedDelayString = "${aerofleet.dock.schedule-poll-ms:30000}", initialDelay = 15_000)
    public void poll() {
        try {
            for (DockScheduleEntity s : schedules.findByEnabledTrue()) {
                try {
                    if (due(s)) {
                        attempt(s);
                    }
                } catch (Exception e) {
                    log.warn("dock schedule {} dispatch failed: {}", s.id, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("dock schedule poll failed: {}", e.getMessage());
        }
    }

    boolean due(DockScheduleEntity s) {
        long now = System.currentTimeMillis();
        if (s.nextDueMs == null) {
            // 首见：只登记下个触发点，不立刻补跑（避免"刚建的每分钟任务"开机风暴）
            s.nextDueMs = next(s, now);
            schedules.save(s);
            return false;
        }
        return now >= s.nextDueMs;
    }

    long next(DockScheduleEntity s, long fromMs) {
        CronExpression cron = CronExpression.parse(s.cronExpr);
        ZonedDateTime from = java.time.Instant.ofEpochMilli(fromMs).atZone(java.time.ZoneId.systemDefault());
        ZonedDateTime nextAt = cron.next(from);
        if (nextAt == null) {
            throw new IllegalArgumentException("cron has no next fire time: " + s.cronExpr);
        }
        return nextAt.toInstant().toEpochMilli();
    }

    // ------------------------------------------------------------------
    // 门控与编排
    // ------------------------------------------------------------------

    void attempt(DockScheduleEntity s) {
        DockEntity dock = docks.findById(s.dockId).orElse(null);
        String skip = gate(dock, s);
        if (skip != null) {
            recordSkip(s, dock, skip);
            advance(s);
            return;
        }
        advance(s);
        final DockEntity target = dock;
        executor.submit(() -> execute(s, target));
    }

    /** 返回 null = 可执行；否则返回 SKIP 原因。 */
    String gate(DockEntity dock, DockScheduleEntity s) {
        if (dock == null) {
            return "dock-absent";
        }
        if (dock.state == DockState.OFFLINE) {
            return "dock-offline";
        }
        if (dock.state != DockState.IDLE && dock.state != DockState.CHARGING) {
            return "state:" + dock.state.name();
        }
        if (dock.droneSysid == null) {
            return "no-docked-drone";
        }
        // 托管机必须在线：否则会白开门、白等到飞行超时再 FAILED。
        // 与"机巢离线"同理——前置不满足就 SKIP，不要留下半执行的现场（门开着、飞机没动）。
        DroneSnapshot drone = registry.get(dock.droneSysid);
        if (drone == null || !drone.online) {
            return "drone-offline";
        }
        for (DockRunLogEntity r : runLogs.findByDockIdOrderByStartedAtDesc(dock.id)) {
            if ("RUNNING".equals(r.result)) {
                return "busy";
            }
        }
        return null;
    }

    private void recordSkip(DockScheduleEntity s, DockEntity dock, String reason) {
        DockRunLogEntity r = new DockRunLogEntity();
        r.scheduleId = s.id;
        r.dockId = s.dockId;
        r.result = "SKIPPED";
        r.reason = reason;
        r.finishedAt = r.startedAt;
        runLogs.save(r);
        s.lastResult = "SKIPPED:" + reason;
        s.lastRunAt = System.currentTimeMillis();
        schedules.save(s);
        log.info("dock schedule {} skipped: {}", s.id, reason);
    }

    /**
     * 前置校验失败（跨租户/已解锁等）：运行立即收口为 FAILED，不触碰现场。
     */
    private void failRun(DockRunLogEntity run, DockScheduleEntity s, String reason,
                         Long approvalId) {
        run.finishedAt = System.currentTimeMillis();
        run.result = "FAILED";
        run.reason = reason;
        runLogs.save(run);
        s.lastResult = "FAILED";
        schedules.save(s);
        if (approvalId != null) {
            autoGate.recordApprovalAttempt(approvalId, false, reason);
        }
        log.warn("unattended schedule refused: dock={} schedule={} reason={}",
                run.dockId, s.id, reason);
    }

    private void advance(DockScheduleEntity s) {
        s.lastRunAt = System.currentTimeMillis();
        s.nextDueMs = next(s, System.currentTimeMillis());
        schedules.save(s);
    }

    /** 全链路编排（异步执行；结果写 run log）。 */
    void execute(DockScheduleEntity s, DockEntity dock) {
        DockRunLogEntity run = new DockRunLogEntity();
        run.scheduleId = s.id;
        run.dockId = dock.id;
        run.result = "RUNNING";
        runLogs.save(run);

        int sysid = dock.droneSysid;
        long start = System.currentTimeMillis();
        boolean airborneSeen = false;
        String inspectionTaskId = null;
        Long consumedApprovalId = null;
        try {
            // 租户归属校验（安全审查 Critical）：调度线程无 TenantContext，registry.get 会
            // 按"全局管理员"可见；若 dock.droneSysid 被写成别家飞机，必须 fail-closed。
            Integer dockTenant = parseTenant(dock.tenantId);
            Integer droneOwner = registry.tenantOf(sysid);
            if (!java.util.Objects.equals(dockTenant, droneOwner)) {
                failRun(run, s, "TENANT_MISMATCH: dock.tenant=" + dockTenant
                        + " drone.tenant=" + droneOwner + "（拒绝跨租户调度）", null);
                return;
            }
            // 已解锁的飞机不得再次自动起飞（异步执行期间状态可能已变）
            DroneSnapshot pre = registry.get(sysid);
            if (pre != null && pre.armed) {
                failRun(run, s, "DRONE_ALREADY_ARMED: sysid=" + sysid, null);
                return;
            }
            // 审批门在**任何现场动作之前**（用户决策 1A；两次独立审查后的设计）：
            // QUEUED/DENIED 时不开门、不上传、不建巡检任务——机巢保持原状，无半执行现场；
            // 人工批准后由下一次调度周期按完整生命周期执行（批准=授权令牌，不是盲发命令）。
            java.util.Map<String, Object> gateParams = new java.util.LinkedHashMap<>();
            gateParams.put("dockId", dock.id);
            gateParams.put("scheduleId", s.id);
            AutoCommandGate.Decision decision = autoGate.decide(
                    sysid, "ARM_START_MISSION", "unattended-schedule", gateParams, dockTenant);
            if (!decision.isAllowed()) {
                run.finishedAt = System.currentTimeMillis();
                run.result = decision.verdict() == AutoCommandGate.Decision.Verdict.QUEUED
                        ? "BLOCKED_PENDING_APPROVAL"
                        : "BLOCKED_BY_APPROVAL_GATE";
                run.reason = "approval " + decision.verdict() + ": " + decision.reason()
                        + (decision.approvalId() != null
                        ? " approvalId=" + decision.approvalId() : "");
                runLogs.save(run);
                s.lastResult = run.result;
                schedules.save(s);
                log.warn("unattended schedule blocked by approval gate: dock={} schedule={} sysid={} "
                                + "verdict={} approvalId={} reason={}（未开门/未上传/未 arm）",
                        dock.sn, s.id, sysid, decision.verdict(), decision.approvalId(),
                        decision.reason());
                return;
            }
            // 已消费人工批准（approvalId 非空）或逃生阀关闭（null）：执行完整生命周期
            consumedApprovalId = decision.approvalId();

            dockService.sendCommand(dock.id, DockCommand.OPEN_DOOR);
            waitForState(dock.id, DockState.OPEN, 30_000);

            List<MissionItemRequest> requests;
            if (s.inspectionTemplateId != null && !s.inspectionTemplateId.isBlank()) {
                inspectionTaskId = createInspectionTask(s, dock, run);
                requests = missionFrom(inspectionTasks.getWaypoints(inspectionTaskId));
            } else {
                requests = missionFrom(s, dock);
            }
            List<MissionItemInt> items = droneCmd.toMissionItems(requests, sysid);
            MissionUploadResult upload = droneCmd.uploadMission(sysid, items);
            if (upload == null || !"ok".equals(upload.status())) {
                // 围栏拒绝/超时只返回 failure 不抛异常：必须显式检查，否则批准后
                // 会 arm 并启动机上旧任务/空任务（审查 Critical #1）。
                throw new IllegalStateException("mission upload failed: "
                        + (upload == null ? "null result" : upload.error()));
            }
            int armResult = droneCmd.arm(sysid);
            if (armResult != 0) {
                // 围栏 DENY 返回非零且不抛异常：必须显式检查（安全审查 Important）
                throw new IllegalStateException("arm rejected (MAV_RESULT=" + armResult + ")");
            }
            int startResult = droneCmd.startMission(sysid);
            if (startResult != 0) {
                // 已 armed 但任务启动被拒：best-effort 回滚 disarm，避免留下解锁飞机
                try {
                    droneCmd.disarm(sysid);
                } catch (Exception disarmErr) {
                    log.warn("start 失败后回滚 disarm 未成功 dock={} sysid={}: {}",
                            dock.sn, sysid, disarmErr.getMessage());
                }
                throw new IllegalStateException(
                        "startMission rejected (MAV_RESULT=" + startResult + ")");
            }
            if (consumedApprovalId != null) {
                autoGate.recordApprovalAttempt(consumedApprovalId, true,
                        "arm+startMission accepted (dock=" + dock.sn + ")");
            }
            log.info("unattended mission started dock={} schedule={} sysid={} inspectionTask={} "
                            + "approval={}",
                    dock.sn, s.id, sysid, inspectionTaskId, consumedApprovalId);

            long deadline = start + props.getUnattendedFlightTimeoutMin() * 60_000L;
            while (System.currentTimeMillis() < deadline) {
                DroneSnapshot snap = registry.get(sysid);
                boolean airborne = snap != null && snap.armed && snap.relativeAlt > 1.0;
                if (airborne) {
                    airborneSeen = true;
                } else if (airborneSeen) {
                    break; // 曾起飞且已落地 = 任务完成（RTL 后状态）
                }
                sleepQuietly(2_000);
            }
            boolean timedOut = System.currentTimeMillis() >= deadline;

            closeDoorQuietly(dock.id);

            run.finishedAt = System.currentTimeMillis();
            run.flightMinutes = (run.finishedAt - start) / 60_000.0;
            run.result = timedOut ? "FAILED" : "OK";
            run.reason = timedOut ? "flight timeout" : null;
            runLogs.save(run);
            s.lastResult = run.result;
            schedules.save(s);

            if (inspectionTaskId != null) {
                if (timedOut) {
                    inspectionTasks.failTask(inspectionTaskId, "flight timeout");
                } else {
                    inspectionTasks.completeFromRun(inspectionTaskId, run.flightMinutes,
                            0, 0, "相机未接入：本轮只记录飞行执行结果，未生成照片/视觉检测");
                }
            }
            log.info("unattended mission finished dock={} result={} flightMin={} inspectionTask={}",
                    dock.sn, run.result, String.format("%.2f", run.flightMinutes), inspectionTaskId);
        } catch (Exception e) {
            run.finishedAt = System.currentTimeMillis();
            run.result = "FAILED";
            run.reason = e.getMessage();
            runLogs.save(run);
            s.lastResult = "FAILED";
            schedules.save(s);
            if (inspectionTaskId != null) {
                inspectionTasks.failTask(inspectionTaskId, e.getMessage());
            }
            closeDoorQuietly(dock.id);
            if (consumedApprovalId != null) {
                // 已消费的批准对应一次执行尝试失败：申请单 FAILED，需重新批准后才能再自动执行
                autoGate.recordApprovalAttempt(consumedApprovalId, false, e.getMessage());
            }
            log.warn("unattended mission failed dock={}: {}", dock.sn, e.getMessage());
        }
    }

    /**
     * 为带巡检模板的定时任务创建巡检任务，并把 taskId 写进 run log。
     * 调用方须保证 {@code s.inspectionTemplateId} 非空（无模板时走旧 waypoints 路径）。
     */
    String createInspectionTask(DockScheduleEntity s, DockEntity dock, DockRunLogEntity run) {
        double[] start = startPoint(s, dock);
        InspectionTask task = inspectionTasks.createTask(
                s.inspectionTemplateId, dock.droneSysid, start[0], start[1], null);
        run.inspectionTaskId = task.id();
        runLogs.save(run);
        inspectionTasks.startTask(task.id());
        return task.id();
    }

    /** 起始点：优先机巢坐标，其次定时任务的首个航点。 */
    private double[] startPoint(DockScheduleEntity s, DockEntity dock) {
        if (dock.lat != null && dock.lon != null) {
            return new double[]{dock.lat, dock.lon};
        }
        double[][] wps;
        try {
            wps = parseWaypoints(s.waypoints);
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid schedule waypoints: " + e.getMessage());
        }
        if (wps.length == 0) {
            throw new IllegalArgumentException(
                    "schedule has no start point (dock lat/lon and waypoints both empty)");
        }
        return new double[]{wps[0][0], wps[0][1]};
    }

    /** 巡检航线 → 任务项：takeoff + waypoints + rtl。 */
    List<MissionItemRequest> missionFrom(List<Waypoint> wps) {
        if (wps == null || wps.isEmpty()) {
            throw new IllegalArgumentException("inspection route has no waypoints");
        }
        List<MissionItemRequest> requests = new ArrayList<>();
        Waypoint first = wps.get(0);
        double takeoffAlt = first.alt > 0 ? first.alt : 60;
        requests.add(new MissionItemRequest("takeoff", first.lat, first.lon, takeoffAlt, 0));
        for (Waypoint wp : wps) {
            requests.add(new MissionItemRequest("waypoint", wp.lat, wp.lon, wp.alt, 0));
        }
        Waypoint last = wps.get(wps.size() - 1);
        requests.add(new MissionItemRequest("rtl", last.lat, last.lon, 0, 0));
        return requests;
    }

    /** 航点 JSON → 任务项：takeoff + waypoints + rtl（复用 DroneCommandService 的构造）。 */
    List<MissionItemRequest> missionFrom(DockScheduleEntity s, DockEntity dock) throws Exception {
        double[][] wps = parseWaypoints(s.waypoints);
        if (wps.length == 0) {
            throw new IllegalArgumentException("schedule has no waypoints");
        }
        List<MissionItemRequest> requests = new ArrayList<>();
        double takeoffAlt = wps[0][2] > 0 ? wps[0][2] : 60;
        double lat = wps[0][0];
        double lon = wps[0][1];
        requests.add(new MissionItemRequest("takeoff", lat, lon, takeoffAlt, 0));
        for (double[] wp : wps) {
            requests.add(new MissionItemRequest("waypoint", wp[0], wp[1], wp[2], 0));
        }
        requests.add(new MissionItemRequest("rtl", wps[wps.length - 1][0], wps[wps.length - 1][1], 0, 0));
        return requests;
    }

    private double[][] parseWaypoints(String json) throws Exception {
        if (json == null || json.isBlank()) {
            return new double[0][];
        }
        List<List<Double>> raw = mapper.readValue(json, new TypeReference<>() {
        });
        double[][] out = new double[raw.size()][3];
        for (int i = 0; i < raw.size(); i++) {
            List<Double> p = raw.get(i);
            out[i][0] = p.get(0);
            out[i][1] = p.get(1);
            out[i][2] = p.size() > 2 ? p.get(2) : 60;
        }
        return out;
    }

    void waitForState(Long dockId, DockState want, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            DockEntity d = docks.findById(dockId).orElse(null);
            if (d != null && d.state == want) {
                return;
            }
            sleepQuietly(500);
        }
        throw new IllegalStateException("dock did not reach " + want + " in " + timeoutMs + "ms");
    }

    private void closeDoorQuietly(Long dockId) {
        try {
            DockEntity d = docks.findById(dockId).orElse(null);
            if (d != null && d.state == DockState.OPEN) {
                dockService.sendCommand(dockId, DockCommand.CLOSE_DOOR);
            }
        } catch (Exception e) {
            log.warn("close door failed dock={}: {}", dockId, e.getMessage());
        }
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 供测试注入更短的轮询间隔（生产固定 2s）。 */
    Duration monitorInterval() {
        return Duration.ofSeconds(2);
    }

    /**
     * dock 表的 tenantId（数字串）→ 审批申请单租户域。
     * null/空/非数字一律视为未归属（null）：审批列表里仅全局管理员可见，
     * 不会被误当成某个具体租户放行（fail-closed）。
     */
    private static Integer parseTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(tenantId.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
