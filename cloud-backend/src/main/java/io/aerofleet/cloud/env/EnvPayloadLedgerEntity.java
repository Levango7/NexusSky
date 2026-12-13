package io.aerofleet.cloud.env;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDate;

/**
 * 遥感设备环境源历史台账实体（V50）：按租户 × 日的机队
 * 遥感载荷设备环境采样聚合快照。
 *
 * <p>由 {@link EnvPayloadLedgerService} 定时采样
 * {@link io.aerofleet.cloud.gateway.DeviceRegistry} 中各无人机
 * 的载荷设备环境快照、逐日逐租户内存累加后，每日 03:35 对前一自然日
 * 做幂等 upsert 落库。覆盖遥感设备环境读数仅内存快照、重启即失的
 * 缺口，供遥感设备温湿度/风阻维度的账单级历史与计费读取。
 *
 * <p>avg/max_device_temp_c 为设备温度均值/峰值 ℃；avg_humidity 为
 * 设备湿度均值 %；avg/max_wind_resistance 为风阻均值/峰值 N；
 * dominant_payload_type 为当日出现最多的载荷类型名。
 */
@Entity
@Table(name = "env_payload_daily")
public class EnvPayloadLedgerEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Integer tenantId;

    @Column(name = "period_day", nullable = false)
    private LocalDate periodDay;

    @Column(name = "sample_count", nullable = false)
    private int sampleCount;

    @Column(name = "drone_count", nullable = false)
    private int droneCount;

    @Column(name = "avg_device_temp_c", nullable = false)
    private double avgDeviceTempC;

    @Column(name = "max_device_temp_c", nullable = false)
    private double maxDeviceTempC;

    @Column(name = "avg_humidity", nullable = false)
    private double avgHumidity;

    @Column(name = "avg_wind_resistance", nullable = false)
    private double avgWindResistance;

    @Column(name = "max_wind_resistance", nullable = false)
    private double maxWindResistance;

    @Column(name = "dominant_payload_type", nullable = false)
    private String dominantPayloadType;

    @Column(name = "computed_at", nullable = false)
    private long computedAt;

    protected EnvPayloadLedgerEntity() {
        // JPA 用
    }

    public Long getId() {
        return id;
    }

    public Integer getTenantId() {
        return tenantId;
    }

    public LocalDate getPeriodDay() {
        return periodDay;
    }

    public int getSampleCount() {
        return sampleCount;
    }

    public int getDroneCount() {
        return droneCount;
    }

    public double getAvgDeviceTempC() {
        return avgDeviceTempC;
    }

    public double getMaxDeviceTempC() {
        return maxDeviceTempC;
    }

    public double getAvgHumidity() {
        return avgHumidity;
    }

    public double getAvgWindResistance() {
        return avgWindResistance;
    }

    public double getMaxWindResistance() {
        return maxWindResistance;
    }

    public String getDominantPayloadType() {
        return dominantPayloadType;
    }

    public long getComputedAt() {
        return computedAt;
    }

    public void setTenantId(Integer tenantId) {
        this.tenantId = tenantId;
    }

    public void setPeriodDay(LocalDate periodDay) {
        this.periodDay = periodDay;
    }

    public void setSampleCount(int sampleCount) {
        this.sampleCount = sampleCount;
    }

    public void setDroneCount(int droneCount) {
        this.droneCount = droneCount;
    }

    public void setAvgDeviceTempC(double avgDeviceTempC) {
        this.avgDeviceTempC = avgDeviceTempC;
    }

    public void setMaxDeviceTempC(double maxDeviceTempC) {
        this.maxDeviceTempC = maxDeviceTempC;
    }

    public void setAvgHumidity(double avgHumidity) {
        this.avgHumidity = avgHumidity;
    }

    public void setAvgWindResistance(double avgWindResistance) {
        this.avgWindResistance = avgWindResistance;
    }

    public void setMaxWindResistance(double maxWindResistance) {
        this.maxWindResistance = maxWindResistance;
    }

    public void setDominantPayloadType(String dominantPayloadType) {
        this.dominantPayloadType = dominantPayloadType;
    }

    public void setComputedAt(long computedAt) {
        this.computedAt = computedAt;
    }
}
