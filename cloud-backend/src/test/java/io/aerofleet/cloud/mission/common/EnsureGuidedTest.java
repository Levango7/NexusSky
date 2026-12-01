package io.aerofleet.cloud.mission.common;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.gateway.UdpGateway;
import io.aerofleet.cloud.telemetry.PendingAcks;
import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.enums.MavEnums;
import io.aerofleet.mavlink.messages.CommandAck;
import io.aerofleet.mavlink.messages.CommandLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * ensureGuided（PR3b-1）：DO_REPOSITION 前确保目标处于 GUIDED。
 * <p>
 * 语义：ArduPilot 非 GUIDED → 发 DO_SET_MODE(custom=1, guided=4)；
 * PX4/未知固件 no-op；已 GUIDED no-op；切模式被拒/超时 → false（调用方不得下发位置命令）。
 */
class EnsureGuidedTest {

    private final List<MavlinkFrame> sent = new CopyOnWriteArrayList<>();
    private PendingAcks pendings;
    private DeviceRegistry registry;
    private DroneCommandService svc;

    /** DO_SET_MODE 的 ACK 结果（默认接受；拒绝场景改写它）。 */
    private volatile int setModeAckResult = MavEnums.MAV_RESULT_ACCEPTED;

    @BeforeEach
    void setUp() throws Exception {
        UdpGateway gateway = mock(UdpGateway.class);
        doAnswer(inv -> {
            MavlinkFrame frame = inv.getArgument(1);
            sent.add(frame);
            if (frame.getMessageId() == CommandLong.ID) {
                CommandLong cmd = CommandLong.decode(frame);
                int result = cmd.command == MavEnums.MAV_CMD_DO_SET_MODE
                        ? setModeAckResult : MavEnums.MAV_RESULT_ACCEPTED;
                pendings.offer(CommandAck.ID, new CommandAck(cmd.command, result, 0, 0, 0, 0), 1);
            }
            return null;
        }).when(gateway).send(anyInt(), any(MavlinkFrame.class));

        pendings = new PendingAcks();
        registry = new DeviceRegistry();
        svc = new DroneCommandService(gateway, pendings, registry, 1);
    }

    private List<CommandLong> commands() {
        return sent.stream()
                .filter(f -> f.getMessageId() == CommandLong.ID)
                .map(CommandLong::decode)
                .toList();
    }

    private DroneSnapshot drone(int autopilot, String mode) {
        DroneSnapshot s = registry.registerIfAbsent(1);
        s.autopilot = autopilot;
        s.mode = mode;
        s.online = true;
        return s;
    }

    @Test
    @DisplayName("ArduPilot + AUTO：发 DO_SET_MODE(custom=1, guided=4)，返回 true")
    void arduPilotAuto_switchesToGuided() {
        drone(MavEnums.MAV_AUTOPILOT_ARDUPILOTMEGA, "AUTO");

        assertThat(svc.ensureGuided(1)).isTrue();

        List<CommandLong> cmds = commands();
        assertThat(cmds).hasSize(1);
        assertThat(cmds.get(0).command).isEqualTo(MavEnums.MAV_CMD_DO_SET_MODE);
        assertThat(cmds.get(0).param1).isEqualTo(1f);   // MAV_MODE_FLAG_CUSTOM_MODE_ENABLED
        assertThat(cmds.get(0).param2).isEqualTo(4f);   // ArduPilot GUIDED custom mode
    }

    @Test
    @DisplayName("ArduPilot + 已 GUIDED：不发任何命令，返回 true")
    void arduPilotAlreadyGuided_noCommand() {
        drone(MavEnums.MAV_AUTOPILOT_ARDUPILOTMEGA, "GUIDED");

        assertThat(svc.ensureGuided(1)).isTrue();
        assertThat(commands()).isEmpty();
    }

    @Test
    @DisplayName("PX4：不切模式（no-op）返回 true，不发命令")
    void px4_noOp() {
        drone(MavEnums.MAV_AUTOPILOT_PX4, "POSCTL");

        assertThat(svc.ensureGuided(1)).isTrue();
        assertThat(commands()).isEmpty();
    }

    @Test
    @DisplayName("切 GUIDED 被拒（ACK DENIED）：返回 false")
    void setModeRejected_returnsFalse() {
        drone(MavEnums.MAV_AUTOPILOT_ARDUPILOTMEGA, "AUTO");
        setModeAckResult = MavEnums.MAV_RESULT_DENIED;

        assertThat(svc.ensureGuided(1)).isFalse();
    }

    @Test
    @DisplayName("ArduPilot + RTL：拒绝切模式（避免中止返航），不发命令")
    void arduPilotRtlRefused() {
        drone(MavEnums.MAV_AUTOPILOT_ARDUPILOTMEGA, "RTL");

        assertThat(svc.ensureGuided(1)).isFalse();
        assertThat(commands()).isEmpty();
    }

    @Test
    @DisplayName("ArduPilot + LAND：拒绝切模式（避免中止降落），不发命令")
    void arduPilotLandRefused() {
        drone(MavEnums.MAV_AUTOPILOT_ARDUPILOTMEGA, "LAND");

        assertThat(svc.ensureGuided(1)).isFalse();
        assertThat(commands()).isEmpty();
    }

    @Test
    @DisplayName("未知设备：返回 false（不得下发位置命令）")
    void unknownDevice_returnsFalse() {
        assertThat(svc.ensureGuided(99)).isFalse();
    }

    @Test
    @DisplayName("注册但无快照（不可见）：返回 false")
    void invisibleSnapshot_returnsFalse() {
        // 不注册任何设备：resolveTarget 会拒绝 → false
        assertThat(svc.ensureGuided(1)).isFalse();
        assertThat(commands()).isEmpty();
    }
}
