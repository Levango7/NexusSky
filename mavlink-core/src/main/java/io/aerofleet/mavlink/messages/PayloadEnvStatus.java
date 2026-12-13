package io.aerofleet.mavlink.messages;

import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.PayloadCodec;

import java.nio.ByteBuffer;

/**
 * PAYLOAD_ENV_STATUS (msgId=30065, LEN=10) —— NexusSky 自定义扩展消息（私有区 30064+ 增长段）。
 *
 * <p>遥感载荷<b>设备自身</b>的环境读数（设备温度 / 湿度 / 风阻），与
 * {@code EnvironmentStatus}(30002) 的外界 ambient 气象区分。由 drone-sim 1Hz
 * 周期下传（与 {@link PayloadStatus} 同节奏）。
 *
 * <p>字段布局（小端）：
 * <pre>
 * 偏移  字段             类型     单位/精度
 * 0    deviceTempC     int16   0.01℃（×100）
 * 2    deviceHumidity  uint8   %
 * 3    windResistance  uint16  0.01N（×100）
 * 5    payloadType     uint8   载荷类型枚举（0=热成像/1=多光谱/2=激光雷达/3=RGB）
 * 6    reserved        uint8[4] 保留（0）
 * </pre>
 * CRC_EXTRA = 79，由 scripts/mavlink-crc-extra-gen.py 按官方 message_checksum
 * 算法对消息名+字段签名计算（非人工序数）。
 */
public final class PayloadEnvStatus extends MavlinkMessage {

    public static final int ID = 30065;
    public static final int LEN = 10;

    /** CRC_EXTRA = 79，由 scripts/mavlink-crc-extra-gen.py 按字段签名重算（非人工序数）。 */
    public static final int CRC_EXTRA = 79;

    public final int deviceTempC;        // 0.01℃（×100）
    public final int deviceHumidity;     // %
    public final int windResistance;     // 0.01N（×100）
    public final int payloadType;        // 载荷类型枚举

    public PayloadEnvStatus(int deviceTempC, int deviceHumidity,
                            int windResistance, int payloadType) {
        this.deviceTempC = deviceTempC;
        this.deviceHumidity = deviceHumidity;
        this.windResistance = windResistance;
        this.payloadType = payloadType;
    }

    @Override
    public int messageId() {
        return ID;
    }

    @Override
    public byte[] encode() {
        byte[] buf = PayloadCodec.alloc(LEN);
        PayloadCodec.putI16(buf, 0, deviceTempC);
        PayloadCodec.putU8(buf, 2, deviceHumidity);
        PayloadCodec.putU16(buf, 3, windResistance);
        PayloadCodec.putU8(buf, 5, payloadType);
        PayloadCodec.putU8(buf, 6, 0);
        PayloadCodec.putU8(buf, 7, 0);
        PayloadCodec.putU8(buf, 8, 0);
        PayloadCodec.putU8(buf, 9, 0);
        return buf;
    }

    /**
     * 从帧解码；payload 短于所需字段时容忍解码（缺失字段填默认值 0，与 {@link PayloadStatus} 一致）。
     */
    public static PayloadEnvStatus decode(MavlinkFrame f) {
        ByteBuffer b = le(f.getPayload());
        int len = f.getPayloadLength();
        return new PayloadEnvStatus(
                len > 1 ? PayloadCodec.i16(b, 0) : 0,
                len > 2 ? PayloadCodec.u8(b, 2) : 0,
                len > 4 ? PayloadCodec.u16(b, 3) : 0,
                len > 5 ? PayloadCodec.u8(b, 5) : 0);
    }
}
