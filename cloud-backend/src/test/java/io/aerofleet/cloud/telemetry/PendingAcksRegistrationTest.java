package io.aerofleet.cloud.telemetry;

import io.aerofleet.mavlink.enums.MavEnums;
import io.aerofleet.mavlink.messages.CommandAck;
import io.aerofleet.mavlink.messages.MissionRequestInt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PendingAcks} 的<b>注册不互顶</b>回归。
 *
 * <h2>被钉住的缺陷</h2>
 *
 * 修复前每个 key 只放一个等待者，后注册的直接覆盖先注册的
 * （{@code pendings.put(...)} 是覆盖式）。于是：
 * <ul>
 *   <li>同一架机上并发下发<b>两条相同命令</b>（key=(COMMAND_ACK, cmd, sysid)）→ 先发那条的
 *       future 永远不会被完成，只能等到超时；</li>
 *   <li>同一架机上并发发起<b>两次任务上传</b>（key=(MISSION_REQUEST_INT, 0, sysid)）→
 *       先发那次必然报 "timeout waiting for MISSION_REQUEST"，而这不是链路问题，
 *       是本地等待者登记表把别人挤掉了。</li>
 * </ul>
 *
 * <h2>本类证明的不变式</h2>
 *
 * 同 key 下多个等待者<b>共存</b>，且按注册先后（FIFO）被响应消费：
 * 先注册者先被满足，后注册者不会被丢弃；一个响应只消费一个等待者。
 */
@DisplayName("PendingAcks：同 key 多等待者 FIFO 共存，注册不再顶掉先注册者")
class PendingAcksRegistrationTest {

    private static CommandAck ack(int command) {
        return new CommandAck(command, MavEnums.MAV_RESULT_ACCEPTED, 0, 0, 0, 0);
    }

    @Test
    @DisplayName("同 key 注册第二条等待者：第一条不被顶掉（仍可被响应满足）")
    void secondRegistrationDoesNotDestroyFirst() {
        PendingAcks pendings = new PendingAcks();

        CompletableFuture<CommandAck> first = pendings.expectCommandAck(21, 1);
        CompletableFuture<CommandAck> second = pendings.expectCommandAck(21, 1);

        assertThat(pendings.size()).as("两个等待者都在").isEqualTo(2);

        assertThat(pendings.offer(CommandAck.ID, ack(21), 1)).isTrue();
        assertThat(first).as("先注册的先被满足").isCompleted();
        assertThat(second).as("后注册的还在排队").isNotCompleted();

        assertThat(pendings.offer(CommandAck.ID, ack(21), 1)).isTrue();
        assertThat(second).as("第二个响应满足后注册者").isCompleted();
        assertThat(pendings.size()).isZero();
    }

    @Test
    @DisplayName("同机并发任务上传：两次 expectMissionRequest 都活着，先到的响应归先注册者")
    void concurrentMissionRequestWaitersBothSurvive() throws Exception {
        PendingAcks pendings = new PendingAcks();

        CompletableFuture<Integer> first = pendings.expectMissionRequest(1);
        CompletableFuture<Integer> second = pendings.expectMissionRequest(1);

        assertThat(pendings.offer(MissionRequestInt.ID, new MissionRequestInt(0, 255, 190, 0), 1))
                .isTrue();
        assertThat(first.get(1, TimeUnit.SECONDS)).isZero();

        assertThat(second).as("后注册的任务请求等待者没有被顶掉").isNotCompleted();
        assertThat(pendings.offer(MissionRequestInt.ID, new MissionRequestInt(1, 255, 190, 0), 1))
                .isTrue();
        assertThat(second.get(1, TimeUnit.SECONDS)).isEqualTo(1);
    }

    @Test
    @DisplayName("已满足的等待者不再重复消费（一个响应不重复结算同一条）")
    void satisfiedWaiterIsNotConsumedTwice() throws Exception {
        PendingAcks pendings = new PendingAcks();

        CompletableFuture<Integer> only = pendings.expectMissionRequest(1);

        assertThat(pendings.offer(MissionRequestInt.ID, new MissionRequestInt(3, 255, 190, 0), 1))
                .isTrue();
        assertThat(only.get(1, TimeUnit.SECONDS)).isEqualTo(3);

        // 同一个 Pending 还挂在 MISSION_REQUEST(40) 那个 key 下——它已满足，
        // 再来一个 40 号响应不得重复结算。
        assertThat(pendings.offer(MissionRequestInt.ID, new MissionRequestInt(9, 255, 190, 0), 1))
                .as("没有第二个等待者时不应再匹配").isFalse();
    }

    @Test
    @DisplayName("超时清理只摘走最老的那条等待者，不误伤后来者")
    void removeTakesTheOldestOnly() {
        PendingAcks pendings = new PendingAcks();

        CompletableFuture<CommandAck> first = pendings.expectCommandAck(21, 1);
        CompletableFuture<CommandAck> second = pendings.expectCommandAck(21, 1);

        pendings.remove(CommandAck.ID, 21, 1, new RuntimeException("timeout"));

        assertThat(first).isCompletedExceptionally();
        assertThat(second).as("后注册者不受影响").isNotCompleted();
        assertThat(pendings.size()).isEqualTo(1);
    }
}
