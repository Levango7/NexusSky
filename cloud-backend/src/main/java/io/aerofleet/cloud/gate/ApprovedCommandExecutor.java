package io.aerofleet.cloud.gate;

import io.aerofleet.cloud.mission.common.DroneCommandService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 已批准自动命令的执行器（2026-12-01，审批工作流）。
 * <p>
 * 当前只执行 {@code ARM_START_MISSION}（无人值守/自动起飞）：
 * 申请单创建时任务已通过围栏预检的 {@code uploadMission} 上传，批准后执行
 * {@code arm + startMission}。执行仍走 {@link DroneCommandService}——ARM 的围栏预检
 * 在命令内部生效，不存在绕过。
 * <p>
 * <b>不在本批支持的动作</b>：自动避障的 {@code DO_REPOSITION}——现有调用点尚未计算
 * 目标坐标（p5/p6 占位 0），且 ArduPilot 需先切 GUIDED。给它建可批准申请单等于
 * 允许执行一条参数不完整的重定位命令，故 {@link #supports} 返回 false（保持硬拒绝），
 * 待 PR3b 补齐目标坐标计算与模式切换后再纳入。
 */
@Component
public class ApprovedCommandExecutor {

    private static final Logger log = LoggerFactory.getLogger(ApprovedCommandExecutor.class);

    /** 可批准执行的动作集合（与执行分支严格一一对应）。 */
    private static final Set<String> SUPPORTED_ACTIONS = Set.of("ARM_START_MISSION");

    private final DroneCommandService commands;

    public ApprovedCommandExecutor(DroneCommandService commands) {
        this.commands = commands;
    }

    /** 该动作是否有可审批的执行实现。 */
    public boolean supports(String action) {
        return action != null && SUPPORTED_ACTIONS.contains(action);
    }

    /**
     * 执行已批准命令。
     *
     * @param request 已批准申请单
     * @return 执行详情（入审计）
     * @throws Exception 命令被拒/未获 ACK 时抛出（申请单标记 FAILED，不假成功）
     */
    public String execute(ApprovalRequest request) {
        String action = request.getAction();
        if (!supports(action)) {
            throw new IllegalArgumentException("无执行实现的动作：" + action);
        }
        int sysid = request.getSysid();
        int armResult = commands.arm(sysid);
        if (armResult != 0) {
            throw new IllegalStateException("arm 未获接受（MAV_RESULT=" + armResult + "）");
        }
        int startResult = commands.startMission(sysid);
        if (startResult != 0) {
            throw new IllegalStateException("startMission 未获接受（MAV_RESULT=" + startResult + "）");
        }
        log.info("已批准自动命令执行成功：approval={} sysid={} action={}",
                request.getId(), sysid, action);
        return "arm+startMission accepted (sysid=" + sysid + ")";
    }
}
