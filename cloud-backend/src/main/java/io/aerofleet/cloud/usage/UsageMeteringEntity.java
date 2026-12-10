package io.aerofleet.cloud.usage;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDate;

/**
 * 持久化计量台账实体（V46）：按租户 × 日的用量快照。
 *
 * <p>由 {@link UsageMeteringService} 定时批聚合落库（每日对前一自然日
 * 做幂等 upsert），覆盖 E6 运营报表 31 天内存窗口之外的历史，供账单级
 * 审计与计费读取。
 */
@Entity
@Table(name = "usage_metering")
public class UsageMeteringEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Integer tenantId;

    @Column(name = "period_day", nullable = false)
    private LocalDate periodDay;

    @Column(name = "sorties", nullable = false)
    private int sorties;

    @Column(name = "flight_seconds", nullable = false)
    private long flightSeconds;

    @Column(name = "distance_m", nullable = false)
    private double distanceM;

    @Column(name = "battery_used_pct", nullable = false)
    private int batteryUsedPct;

    @Column(name = "defects", nullable = false)
    private int defects;

    @Column(name = "computed_at", nullable = false)
    private long computedAt;

    protected UsageMeteringEntity() {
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

    public int getSorties() {
        return sorties;
    }

    public long getFlightSeconds() {
        return flightSeconds;
    }

    public double getDistanceM() {
        return distanceM;
    }

    public int getBatteryUsedPct() {
        return batteryUsedPct;
    }

    public int getDefects() {
        return defects;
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

    public void setSorties(int sorties) {
        this.sorties = sorties;
    }

    public void setFlightSeconds(long flightSeconds) {
        this.flightSeconds = flightSeconds;
    }

    public void setDistanceM(double distanceM) {
        this.distanceM = distanceM;
    }

    public void setBatteryUsedPct(int batteryUsedPct) {
        this.batteryUsedPct = batteryUsedPct;
    }

    public void setDefects(int defects) {
        this.defects = defects;
    }

    public void setComputedAt(long computedAt) {
        this.computedAt = computedAt;
    }
}
