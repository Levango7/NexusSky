package io.aerofleet.cloud.telemetry;

import io.aerofleet.cloud.gateway.MavlinkMessageEvent;
import io.aerofleet.mavlink.messages.CommandAck;
import io.aerofleet.mavlink.messages.MissionAckMsg;
import io.aerofleet.mavlink.messages.MissionCountMsg;
import io.aerofleet.mavlink.messages.MissionItemInt;
import io.aerofleet.mavlink.messages.MissionRequest;
import io.aerofleet.mavlink.messages.MissionRequestInt;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;

/**
 * Short-lived correlation of outgoing MAVLink requests with their responses
 * (COMMAND_ACK / MISSION_REQUEST_INT / MISSION_ACK). Entries are keyed by
 * message id + discriminator + <b>target sysid</b>, so concurrent command and
 * mission exchanges with several drones never overwrite or cross-complete
 * each other's futures. Entries are completed by the receive thread and
 * expired by the callers (timeout futures bound any leak).
 *
 * <h2>同一 key 下允许多个等待者（FIFO 队列语义）</h2>
 *
 * <p>此前每个 key 只放<b>一个</b>等待者，后注册的直接覆盖先注册的
 * （{@code pendings.put(...)} 是覆盖式）。后果：同一架机上并发发起两条
 * <b>相同命令</b>（key=(COMMAND_ACK, cmd, sysid)）或并发发起<b>两次任务上传</b>
 * （key=(MISSION_REQUEST_INT, 0, sysid)）时，先发的那条等待者被顶掉且永不完成，
 * 调用方只能等到超时——表现为"第一条必然超时"，而这不是链路问题，是本地
 * 等待者登记表把别人挤掉了。
 *
 * <p>现在每个 key 挂一个 <b>FIFO 队列</b>：注册只追加不覆盖，响应按注册先后
 * 逐个满足（一个响应只消费一个等待者）。"后注册顶掉先注册"这个失效模式从
 * 结构上消失。
 *
 * <p><b>但队列只是止血，不等于允许并发。</b>MAVLink 的 mission transfer 是
 * <b>单机单会话</b>协议：飞控侧只有一个任务槽，两条上传会话交错的条目会把
 * 飞控里的任务写花。因此 {@code DroneCommandService} 另外用每机一把闸门把
 * 同机的任务上传串行化——两处缺一不可：闸门保证协议正确，队列保证登记表
 * 不会在任何其它路径上再出现"顶掉"。
 */
@Component
public class PendingAcks {

    /** Matcher value for "any system id" (legacy / single-drone callers). */
    public static final int ANY_SYSID = 0;

    /**
     * One pending item: a future plus a filter over (response, fromSysid).
     * The source system id comes from the MAVLink frame header - responses
     * from drone A must never complete a waiter armed for drone B.
     *
     * <p>本对象自带 monitor：{@code offer} 里"匹配 + 从队列移除"在它自己的锁里
     * 原子完成，于是同一个等待者不会被两个响应重复消费，而一个等待者的锁也
     * 不会挡住别的等待者（否则并发 offer 会互相丢响应）。
     *
     * <p>另外它兼任"已满足"标记：{@code expectMissionRequest} 的等待者同时挂在
     * MISSION_REQUEST 与 MISSION_REQUEST_INT 两个 key 下，被其中一个响应满足后，
     * 另一个 key 下的同一对象也必须视为已满足。
     */
    public static final class Pending<T> {
        public final CompletableFuture<T> future = new CompletableFuture<>();
        private volatile BiPredicate<Object, Integer> matcher;

        public Pending(BiPredicate<Object, Integer> matcher) {
            this.matcher = matcher;
        }

        /**
         * 延后设置匹配器。
         *
         * <p>存在的原因只有一个：{@code expectMissionRequest} 需要把<b>同一个</b>
         * Pending 注册到两个 msgId key 下（MISSION_REQUEST 与 MISSION_REQUEST_INT
         * 是同一份语义的两个变体），而它的匹配器要引用 Pending 自身。用构造器
         * 传匹配器就绕不开"引用尚未构造完成的对象"。
         */
        public void setMatcher(BiPredicate<Object, Integer> matcher) {
            this.matcher = matcher;
        }

        boolean matches(Object response, int fromSysid) {
            return matcher.test(response, fromSysid);
        }
    }

    /** Correlation key: message id + caller discriminator + target sysid. */
    public record Key(int messageId, int discriminator, int sysid) {
    }

    /** 每个 key 一个 FIFO 队列：同 key 的多个等待者共存，按注册先后被响应。 */
    private final Map<Key, List<Pending<?>>> pendings = new ConcurrentHashMap<>();

    /** Register an expectation; remove it via {@link #remove}. */
    public <T> CompletableFuture<T> put(int messageId, int discriminator, int sysid,
                                        BiPredicate<Object, Integer> matcher) {
        Pending<T> p = new Pending<>(matcher);
        register(p, messageId, discriminator, sysid);
        return p.future;
    }

    /** 把一个等待者挂到某个 key 上（追加，不覆盖）。 */
    private void register(Pending<?> p, int messageId, int discriminator, int sysid) {
        pendings.computeIfAbsent(new Key(messageId, discriminator, sysid),
                        k -> new CopyOnWriteArrayList<>())
                .add(p);
    }

    /**
     * Feed a decoded response (with the responding system id taken from the
     * frame header) to any waiter whose matcher accepts it. Returns true when
     * at least one waiter consumed the response.
     *
     * <p>同一个 key 下有多个等待者时，<b>按注册先后</b>消费（一个响应只满足
     * 一个等待者）——这是"先来先得"，也是 MAVLink 请求/应答的天然语义：飞控为
     * 一次请求回一次应答，谁先注册谁先拿。
     */
    public boolean offer(int messageId, Object response, int fromSysid) {
        boolean matched = false;
        for (Map.Entry<Key, List<Pending<?>>> e : pendings.entrySet()) {
            if (e.getKey().messageId() != messageId) {
                continue;
            }
            boolean consumedHere = false;
            for (Pending<?> p : e.getValue()) {
                // 匹配与移除在**这条等待者自己的锁**里原子完成：
                //  · 同一个等待者不会被两个响应重复消费（第二个响应进来时它已被移除）；
                //  · 一个等待者的锁不会挡住别的等待者（不会因为"别人正在试"而丢响应）。
                // 锁粒度是单个 Pending，不是整张表。
                synchronized (p) {
                    if (p.future.isDone()) {
                        continue;                   // 已完成的等待者不得再"吃掉"新响应
                    }
                    if (!p.matches(response, fromSysid)) {
                        continue;
                    }
                    e.getValue().remove(p);
                    @SuppressWarnings("unchecked")
                    CompletableFuture<Object> f = (CompletableFuture<Object>) p.future;
                    f.complete(response);
                    // 同一 Pending 可能挂在多个 key 下（expectMissionRequest 同时挂
                    // MISSION_REQUEST / MISSION_REQUEST_INT）。只从命中的 key 移除会在
                    // 另一个 key 下留下一个已完成的"影子等待者"：它永不再被消费，
                    // 却一直占着表项（泄漏），且每来一个响应都要遍历它。
                    removeEverywhere(p);
                    consumedHere = true;
                    matched = true;
                }
                if (consumedHere) {
                    break;                          // 一个响应只消费一个等待者
                }
            }
        }
        return matched;
    }

    /**
     * Drop the oldest live expectation under the key and fail its future.
     *
     * <p>"最老的那个"而不是"随便一个"：调用方超时清理时不能误伤同一 key 下
     * 更晚注册的等待者（那是别人的会话）。
     */
    public void remove(int messageId, int discriminator, int sysid, Throwable cause) {
        Key key = new Key(messageId, discriminator, sysid);
        List<Pending<?>> list = pendings.get(key);
        if (list == null) {
            return;
        }
        for (Pending<?> p : list) {
            if (p.future.isDone()) {
                continue;                       // 已满足的等待者不必再清理
            }
            if (list.remove(p)) {
                removeEverywhere(p);
                p.future.completeExceptionally(cause);
                break;
            }
        }
        if (list.isEmpty()) {
            pendings.remove(key, list);
        }
    }

    /**
     * 把一个等待者从<b>所有</b> key 下摘掉。
     *
     * <p>必要性：{@code expectMissionRequest} 的等待者同时挂在 MISSION_REQUEST 与
     * MISSION_REQUEST_INT 两个 key 下，只清一个 key 会留下半个"影子等待者"。
     */
    private void removeEverywhere(Pending<?> p) {
        for (Map.Entry<Key, List<Pending<?>>> e : pendings.entrySet()) {
            if (e.getValue().remove(p) && e.getValue().isEmpty()) {
                pendings.remove(e.getKey(), e.getValue());
            }
        }
    }

    /** 当前登记的等待者总数（不是 key 数）。 */
    public int size() {
        int n = 0;
        for (List<Pending<?>> list : pendings.values()) {
            n += list.size();
        }
        return n;
    }

    /**
     * 精确撤掉一个等待者（按 future 身份），此后不再给它分配任何响应。
     *
     * <p><b>为什么必须有它</b>：任务上传在收到 MISSION_ACK 结束前，会为下一个
     * seq 再挂一个请求等待者（"始终保持恰好一个 outstanding"）。上传结束的那一刻，
     * 这个最后挂上的等待者<b>永远不会</b>被响应满足——它就留在表里。
     * 下一次给同一架机上任务时，飞控的第一个 MISSION_REQUEST 会被这个"僵尸等待者"
     * 吃掉：新的上传会话拿不到 seq 0，于是<b>第一条航点永远发不出去</b>
     * （只发了 seq 1 之后的条目）。这不是链路问题，是本地登记表没清场。
     *
     * <p>按 future 身份精确撤，避免误伤同一 key 下别人的等待者。
     *
     * @return 是否确实撤掉了一个等待者
     */
    public boolean discard(CompletableFuture<?> future) {
        boolean removed = false;
        for (Map.Entry<Key, List<Pending<?>>> e : pendings.entrySet()) {
            for (Pending<?> p : e.getValue()) {
                if (p.future == future && e.getValue().remove(p)) {
                    removed = true;
                }
            }
            if (e.getValue().isEmpty()) {
                // 空 key 不清理会随"上传结束残留等待者"不断累积 map 条目
                pendings.remove(e.getKey(), e.getValue());
            }
        }
        if (removed) {
            future.completeExceptionally(new java.util.concurrent.CancellationException(
                    "waiter discarded"));
        }
        return removed;
    }

    // =====================================================================
    // @EventListener：监听 MavlinkMessageEvent 自动完成 pending futures
    // =====================================================================

    /**
     * COMMAND_ACK (msgId 77)：完成等待中的命令确认 future。
     */
    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.CommandAck).ID")
    public void onCommandAck(MavlinkMessageEvent event) {
        offer(CommandAck.ID, event.getMessage(), event.getSysid());
    }

    /**
     * MISSION_REQUEST_INT (msgId 51)：完成等待中的任务请求 future。
     */
    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.MissionRequestInt).ID")
    public void onMissionRequestInt(MavlinkMessageEvent event) {
        offer(MissionRequestInt.ID, event.getMessage(), event.getSysid());
    }

    /**
     * MISSION_REQUEST (msgId 40)：完成等待中的任务请求 future。
     */
    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.MissionRequest).ID")
    public void onMissionRequest(MavlinkMessageEvent event) {
        offer(MissionRequest.ID, event.getMessage(), event.getSysid());
    }

    /**
     * MISSION_ACK (msgId 47)：完成等待中的任务确认 future。
     */
    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.MissionAckMsg).ID")
    public void onMissionAck(MavlinkMessageEvent event) {
        offer(MissionAckMsg.ID, event.getMessage(), event.getSysid());
    }

    /**
     * MISSION_COUNT (msgId 44)：完成等待中的任务计数 future（任务下载方向）。
     */
    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.MissionCountMsg).ID")
    public void onMissionCount(MavlinkMessageEvent event) {
        offer(MissionCountMsg.ID, event.getMessage(), event.getSysid());
    }

    /**
     * MISSION_ITEM_INT (msgId 73)：完成等待中的任务条目 future（任务下载方向）。
     */
    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.MissionItemInt).ID")
    public void onMissionItemInt(MavlinkMessageEvent event) {
        offer(MissionItemInt.ID, event.getMessage(), event.getSysid());
    }

    // ---- typed helpers for the response kinds we correlate ----

    /**
     * Command-ack waiter for one drone: completes only on an ACK of the same
     * MAV_CMD from that system id.
     */
    public CompletableFuture<CommandAck> expectCommandAck(int command, int sysid) {
        return put(CommandAck.ID, command, sysid,
                (o, src) -> o instanceof CommandAck a && a.command == command
                        && (sysid == ANY_SYSID || src == sysid));
    }

    /**
     * Mission pull request waiter for one drone. PX4 may answer with either
     * MISSION_REQUEST (40) or MISSION_REQUEST_INT (51); both are registered
     * under BOTH message ids so a waiter never misses whichever variant the
     * autopilot uses. The future resolves to the requested sequence (Integer).
     *
     * <p>两个 key 下挂的是<b>同一个</b> Pending 对象——它只会被满足一次
     * （认领位保证），不会出现"一个响应把两个 key 都消费掉、下一个请求等不到人"
     * 的情况。
     */
    public CompletableFuture<Integer> expectMissionRequest(int sysid) {
        Pending<Integer> p = new Pending<>((o, src) -> false);
        p.setMatcher((o, src) -> {
            if (sysid != ANY_SYSID && src != sysid) {
                return false;
            }
            if (o instanceof MissionRequestInt ri) {
                p.future.complete(ri.seq);
                return true;
            }
            if (o instanceof MissionRequest r) {
                p.future.complete(r.seq);
                return true;
            }
            return false;
        });
        register(p, MissionRequestInt.ID, 0, sysid);
        register(p, MissionRequest.ID, 0, sysid);
        return p.future;
    }

    /** Remove any registered mission-request waiters (both variants). */
    public void removeMissionRequest(int sysid, Throwable cause) {
        remove(MissionRequestInt.ID, 0, sysid, cause);
        remove(MissionRequest.ID, 0, sysid, cause);
    }

    /** Mission final-ack waiter for one drone. */
    public CompletableFuture<MissionAckMsg> expectMissionAck(int sysid) {
        return put(MissionAckMsg.ID, 0, sysid,
                (o, src) -> o instanceof MissionAckMsg
                        && (sysid == ANY_SYSID || src == sysid));
    }

    /** Mission-download: wait for the drone's MISSION_COUNT (one sysid). */
    public CompletableFuture<io.aerofleet.mavlink.messages.MissionCountMsg> expectMissionCount(int sysid) {
        return put(io.aerofleet.mavlink.messages.MissionCountMsg.ID, 0, sysid,
                (o, src) -> o instanceof io.aerofleet.mavlink.messages.MissionCountMsg
                        && (sysid == ANY_SYSID || src == sysid));
    }

    /** Mission-download: wait for stored item #seq (one sysid). */
    public CompletableFuture<MissionItemInt> expectMissionItem(int sysid, int seq) {
        return put(MissionItemInt.ID, seq, sysid,
                (o, src) -> o instanceof MissionItemInt it
                        && it.seq == seq
                        && (sysid == ANY_SYSID || src == sysid));
    }
}
