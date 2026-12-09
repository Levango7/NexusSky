package io.aerofleet.cloud.mission.common;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.gateway.UdpGateway;
import io.aerofleet.cloud.telemetry.PendingAcks;
import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.enums.MavEnums;
import io.aerofleet.mavlink.messages.MissionAckMsg;
import io.aerofleet.mavlink.messages.MissionCountMsg;
import io.aerofleet.mavlink.messages.MissionItemInt;
import io.aerofleet.mavlink.messages.MissionRequestInt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * 同机并发任务上传的回归。
 *
 * <h2>被钉住的缺陷</h2>
 *
 * 修复前，同一架飞控上并发发起两次任务上传时：
 * <ol>
 *   <li>第二次的 {@code expectMissionRequest} 会把第一次的等待者<b>覆盖</b>掉
 *       （{@code PendingAcks} 的 {@code put} 是覆盖式），第一次的 future 永远不会被完成，
 *       只能等到 10s 超时 ⇒ "第一次必然报 timeout waiting for MISSION_REQUEST"；</li>
 *   <li>更糟的是两条会话会同时往飞控的任务槽里写——MAVLink 的 mission transfer 是
 *       <b>单机单会话</b>协议，交错的条目会把飞控里的任务写花。</li>
 * </ol>
 *
 * <h2>本类证明的不变式</h2>
 *
 * 同一架机的任务上传被<b>串行化</b>：两条会话都成功，且飞控看到的条目序列是
 * "第一会话的 0,1 → 第二会话的 0,1"（不交错、不重复 seq）。
 */
@DisplayName("同机并发任务上传：串行化，先发的不再假超时，飞控侧条目不交错")
class MissionUploadConcurrencyTest {

    private final List<MavlinkFrame> sent = new CopyOnWriteArrayList<>();
    private final AtomicInteger servedCounts = new AtomicInteger();
    private final ExecutorService executor = Executors.newCachedThreadPool();

    private PendingAcks pendings;
    private DeviceRegistry registry;
    private DroneCommandService svc;
    private volatile boolean droneRunning = true;

    @BeforeEach
    void setUp() throws Exception {
        UdpGateway gateway = mock(UdpGateway.class);
        doAnswer(inv -> {
            sent.add(inv.getArgument(1));
            return null;
        }).when(gateway).send(anyInt(), any(MavlinkFrame.class));
        pendings = new PendingAcks();
        registry = new DeviceRegistry();
        svc = new DroneCommandService(gateway, pendings, registry, 1);

        DroneSnapshot s = registry.registerIfAbsent(1);
        s.autopilot = MavEnums.MAV_AUTOPILOT_PX4;
        s.online = true;

        executor.submit(this::serveDrone);
    }

    @AfterEach
    void tearDown() {
        droneRunning = false;
        executor.shutdownNow();
    }

    @Test
    @DisplayName("两条并发上传到同一架机：都成功，且飞控侧条目按会话顺序不交错")
    void concurrentUploadsToSameDroneAreSerialized() throws Exception {
        List<MissionItemInt> items = svc.toMissionItems(List.of(
                new MissionItemRequest("takeoff", -35.363262, 149.165237, 20.0, 0),
                new MissionItemRequest("rtl", 0, 0, 0, 0)), 1);

        Future<MissionUploadResult> a = executor.submit(() -> svc.uploadMission(1, items));
        Future<MissionUploadResult> b = executor.submit(() -> svc.uploadMission(1, items));

        MissionUploadResult ra = a.get(20, TimeUnit.SECONDS);
        MissionUploadResult rb = b.get(20, TimeUnit.SECONDS);

        assertThat(ra.status())
                .as("第一条上传不得因等待者被顶掉而假超时（error=%s）", ra.error())
                .isEqualTo("ok");
        assertThat(rb.status())
                .as("第二条上传同样要成功（error=%s）", rb.error())
                .isEqualTo("ok");
        assertThat(ra.uploaded()).isEqualTo(2);
        assertThat(rb.uploaded()).isEqualTo(2);

        // 飞控侧看到的条目序列：会话一的 0,1，然后会话二的 0,1。
        // 若两条会话交错，会看到重复 seq（飞控里同一个 seq 被写两次）；
        // 若上一次上传的"僵尸等待者"偷走了本次的第一个请求，会看到 seq 0 缺失。
        List<Integer> seqs = capturedItemSeqs();
        assertThat(seqs).hasSizeGreaterThanOrEqualTo(4);
        assertThat(seqs.subList(0, 4))
                .as("两条会话的条目不得交错：seq 序列应为 0,1,0,1，实际 %s", seqs)
                .containsExactly(0, 1, 0, 1);
    }

    // ------------------------------------------------------------------
    // 假飞控：看到 MISSION_COUNT 就逐 seq 请求，最后回 MISSION_ACK
    // ------------------------------------------------------------------

    private void serveDrone() {
        try {
            while (droneRunning && !Thread.currentThread().isInterrupted()) {
                List<MavlinkFrame> counts = framesOf(MissionCountMsg.ID);
                while (servedCounts.get() < counts.size()) {
                    MissionCountMsg c = MissionCountMsg.decode(counts.get(servedCounts.getAndIncrement()));
                    for (int seq = 0; seq < c.count; seq++) {
                        while (!pendings.offer(MissionRequestInt.ID,
                                new MissionRequestInt(seq, 255, 190, 0), 1)) {
                            Thread.sleep(2);
                        }
                    }
                    while (!pendings.offer(MissionAckMsg.ID,
                            new MissionAckMsg(255, 190, MavEnums.MAV_MISSION_ACCEPTED, 0, 0), 1)) {
                        Thread.sleep(2);
                    }
                }
                Thread.sleep(2);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private List<MavlinkFrame> framesOf(int messageId) {
        return sent.stream().filter(f -> f.getMessageId() == messageId).toList();
    }

    private List<Integer> capturedItemSeqs() {
        await().atMost(Duration.ofSeconds(5)).until(() -> capturedItems().size() >= 4);
        // 保持**发送顺序**——排序会把两条会话的条目混在一起，看不出交错
        return capturedItems().stream().map(it -> it.seq).toList();
    }

    private List<MissionItemInt> capturedItems() {
        return framesOf(MissionItemInt.ID).stream()
                .map(MissionItemInt::decode)
                .toList();
    }
}
