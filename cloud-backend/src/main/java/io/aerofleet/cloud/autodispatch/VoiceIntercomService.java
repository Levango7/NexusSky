package io.aerofleet.cloud.autodispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 语音对讲管理服务（P0-1 安防报警→无人机自动出警闭环）。
 * <p>
 * 当前**没有真实音频/TTS 下行通道**，因此服务整体 fail-closed：
 * 对讲启停与广播都返回 {@code UNSUPPORTED}，不伪造 ACTIVE/SENT 状态，也不写入“已发送”广播历史。
 * 后续若接入真实音频设备/协议，应替换这里的实现并保留调用方契约。
 * <p>
 * <b>线程安全</b>：使用 {@link ConcurrentHashMap} 维护每架无人机的语音对讲状态。
 *
 * @see VoiceIntercomController
 */
@Service
public class VoiceIntercomService {

    private static final Logger log = LoggerFactory.getLogger(VoiceIntercomService.class);

    /** 默认广播音量（0-100）。 */
    public static final int DEFAULT_VOLUME = 70;
    /** 最大广播音量。 */
    public static final int MAX_VOLUME = 100;
    /** 最大广播文本长度。 */
    public static final int MAX_TEXT_LENGTH = 500;
    /**
     * 广播历史最多保留条数。
     * <p>
     * 广播端点对 OPERATOR 开放，历史只增不减会让单例 Bean 的内存随运行时长无界增长
     * （每条最多 {@value #MAX_TEXT_LENGTH} 字符文本）。与
     * {@code DecisionMonitorService} / {@code EdgeCoordinationService} /
     * {@code SituationOverlayService} 保持同一口径：1000 条后从最旧淘汰。
     */
    static final int MAX_HISTORY = 1000;

    /** sysid → 语音对讲状态。 */
    private final Map<Integer, IntercomState> intercomStates = new ConcurrentHashMap<>();
    /** 广播历史（仅保留最新 {@value #MAX_HISTORY} 条，最旧的先淘汰）。 */
    private final List<BroadcastRecord> broadcastHistory = new ArrayList<>();

    /** 语音对讲状态枚举。 */
    public enum IntercomStatus {
        /** 对讲中。 */
        ACTIVE,
        /** 未对讲。 */
        INACTIVE,
        /** 当前未实现真实音频下行，任何启停请求都不得报成功。 */
        UNSUPPORTED
    }

    /**
     * 启动双向语音对讲。
     * <p>
     * 当前未实现真实音频下行，保持 {@link IntercomStatus#UNSUPPORTED}，不伪造启动时间。
     *
     * @param sysid 无人机 systemId
     * @return 启动后的对讲状态
     */
    public IntercomState startIntercom(int sysid) {
        log.warn("intercom start rejected: sysid={} reason=voice downlink not implemented", sysid);
        return getStatus(sysid);
    }

    /**
     * 停止语音对讲。
     * <p>
     * 当前未实现真实音频下行，保持 {@link IntercomStatus#UNSUPPORTED}，不伪造停止时间。
     *
     * @param sysid 无人机 systemId
     * @return 停止后的对讲状态
     */
    public IntercomState stopIntercom(int sysid) {
        log.warn("intercom stop rejected: sysid={} reason=voice downlink not implemented", sysid);
        return getStatus(sysid);
    }

    /**
     * 获取语音对讲状态。
     * <p>
     * 当前所有无人机都返回 {@link IntercomStatus#UNSUPPORTED} 状态。
     *
     * @param sysid 无人机 systemId
     * @return 对讲状态
     */
    public IntercomState getStatus(int sysid) {
        return intercomStates.computeIfAbsent(sysid,
                id -> new IntercomState(id, IntercomStatus.UNSUPPORTED));
    }

    /**
     * 广播喊话：将文本转为语音指令发送给无人机。
     * <p>
     * 流程：
     * <ol>
     *   <li>校验文本非空且长度 ≤ {@link #MAX_TEXT_LENGTH}</li>
     *   <li>校验音量在 [0, {@link #MAX_VOLUME}] 范围</li>
     *   <li>生成 TTS 语音指令（模拟）</li>
     *   <li>记录广播历史</li>
     * </ol>
     *
     * @param sysid  无人机 systemId
     * @param text   广播文本
     * @param volume 音量（0-100，<=0 时使用默认值）
     * @return 广播结果
     */
    public BroadcastResult broadcast(int sysid, String text, int volume) {
        if (text == null || text.isBlank()) {
            log.warn("broadcast text empty: sysid={}", sysid);
            return new BroadcastResult(sysid, "FAILED", "text must not be empty", 0);
        }
        if (text.length() > MAX_TEXT_LENGTH) {
            log.warn("broadcast text too long: sysid={} length={}", sysid, text.length());
            return new BroadcastResult(sysid, "FAILED",
                    "text length exceeds " + MAX_TEXT_LENGTH, 0);
        }
        int effectiveVolume = volume > 0 ? Math.min(volume, MAX_VOLUME) : DEFAULT_VOLUME;

        // 没有真实 TTS/音频下行：绝不写“已发送”历史、绝不返回 SENT。
        log.warn("broadcast unsupported: sysid={} reason=voice downlink not implemented", sysid);
        return new BroadcastResult(sysid, "UNSUPPORTED",
                "voice downlink is not implemented; no audio was sent", effectiveVolume);
    }

    /**
     * 获取广播历史。
     *
     * @param sysid 无人机 systemId（<=0 表示全部）
     * @param limit 最多返回条数（<=0 表示不限制）
     * @return 广播历史列表
     */
    public List<BroadcastRecord> getBroadcastHistory(int sysid, int limit) {
        List<BroadcastRecord> snapshot;
        synchronized (broadcastHistory) {
            snapshot = new ArrayList<>(broadcastHistory);
        }
        List<BroadcastRecord> filtered = new ArrayList<>();
        for (BroadcastRecord r : snapshot) {
            if (sysid > 0 && r.sysid != sysid) {
                continue;
            }
            filtered.add(r);
        }
        if (limit > 0 && filtered.size() > limit) {
            return new ArrayList<>(filtered.subList(filtered.size() - limit, filtered.size()));
        }
        return filtered;
    }

    /** 当前活跃对讲数量。 */
    public int activeCount() {
        int count = 0;
        for (IntercomState state : intercomStates.values()) {
            if (state.status == IntercomStatus.ACTIVE) {
                count++;
            }
        }
        return count;
    }

    /**
     * 语音对讲状态值对象。
     */
    public static final class IntercomState {
        /** 无人机 systemId。 */
        public final int sysid;
        /** 对讲状态。 */
        public volatile IntercomStatus status;
        /** 启动时间戳（毫秒）。 */
        public volatile long startTimeMs;
        /** 停止时间戳（毫秒）。 */
        public volatile long stopTimeMs;

        public IntercomState(int sysid, IntercomStatus status) {
            this.sysid = sysid;
            this.status = status;
            this.startTimeMs = 0L;
            this.stopTimeMs = 0L;
        }

        public int getSysid() {
            return sysid;
        }

        public IntercomStatus getStatus() {
            return status;
        }

        public long getStartTimeMs() {
            return startTimeMs;
        }

        public long getStopTimeMs() {
            return stopTimeMs;
        }

        @Override
        public String toString() {
            return "IntercomState{sysid=" + sysid + ", status=" + status + '}';
        }
    }

    /**
     * 广播结果。
     */
    public static final class BroadcastResult {
        /** 无人机 systemId。 */
        public final int sysid;
        /** 状态（UNSUPPORTED/FAILED；当前实现不会产生 SENT）。 */
        public final String status;
        /** 消息。 */
        public final String message;
        /** 实际使用的音量。 */
        public final int volume;

        public BroadcastResult(int sysid, String status, String message, int volume) {
            this.sysid = sysid;
            this.status = status;
            this.message = message;
            this.volume = volume;
        }

        public int getSysid() {
            return sysid;
        }

        public String getStatus() {
            return status;
        }

        public String getMessage() {
            return message;
        }

        public int getVolume() {
            return volume;
        }
    }

    /**
     * 广播历史记录。
     */
    public static final class BroadcastRecord {
        /** 无人机 systemId。 */
        public final int sysid;
        /** 广播文本。 */
        public final String text;
        /** 音量。 */
        public final int volume;
        /** TTS 指令。 */
        public final String ttsInstruction;
        /** 时间戳（毫秒）。 */
        public final long timestampMs;

        public BroadcastRecord(int sysid, String text, int volume,
                               String ttsInstruction, long timestampMs) {
            this.sysid = sysid;
            this.text = text;
            this.volume = volume;
            this.ttsInstruction = ttsInstruction;
            this.timestampMs = timestampMs;
        }

        public int getSysid() {
            return sysid;
        }

        public String getText() {
            return text;
        }

        public int getVolume() {
            return volume;
        }

        public String getTtsInstruction() {
            return ttsInstruction;
        }

        public long getTimestampMs() {
            return timestampMs;
        }
    }
}
