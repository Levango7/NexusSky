package io.aerofleet.cloud.commadapt;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDate;

/**
 * 连接质量历史台账实体（V47）：按租户 × 日的连接质量采样聚合快照。
 *
 * <p>由 {@link LinkQualityLedgerService} 定时采样 {@link LinkQualityMonitor}
 * 的最新机队质量、逐日逐租户内存累加后，每日 03:15 对前一自然日做幂等
 * upsert 落库。覆盖监控器仅内存存最新值、重启即失的缺口，供连接质量
 * 维度的账单级历史与计费读取。
 *
 * <p>avg_* 为当日采样均值；grade_a/b/c/d/f 为当日各等级采样数；
 * dominant_best_link 为当日出现最多的最优链路类型；quality_label 为
 * 日均分映射的连接质量分级（良好/不稳定/断联）。
 */
@Entity
@Table(name = "link_quality_daily")
public class LinkQualityLedgerEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Integer tenantId;

    @Column(name = "period_day", nullable = false)
    private LocalDate periodDay;

    @Column(name = "sample_count", nullable = false)
    private int sampleCount;

    @Column(name = "avg_score", nullable = false)
    private double avgScore;

    @Column(name = "avg_rssi_dbm", nullable = false)
    private double avgRssiDbm;

    @Column(name = "avg_latency_ms", nullable = false)
    private double avgLatencyMs;

    @Column(name = "avg_packet_loss_pct", nullable = false)
    private double avgPacketLossPct;

    @Column(name = "avg_jitter_ms", nullable = false)
    private double avgJitterMs;

    @Column(name = "avg_bandwidth_kbps", nullable = false)
    private double avgBandwidthKbps;

    @Column(name = "grade_a", nullable = false)
    private int gradeA;

    @Column(name = "grade_b", nullable = false)
    private int gradeB;

    @Column(name = "grade_c", nullable = false)
    private int gradeC;

    @Column(name = "grade_d", nullable = false)
    private int gradeD;

    @Column(name = "grade_f", nullable = false)
    private int gradeF;

    @Column(name = "dominant_best_link", nullable = false)
    private String dominantBestLink;

    @Column(name = "quality_label", nullable = false)
    private String qualityLabel;

    @Column(name = "computed_at", nullable = false)
    private long computedAt;

    protected LinkQualityLedgerEntity() {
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

    public double getAvgScore() {
        return avgScore;
    }

    public double getAvgRssiDbm() {
        return avgRssiDbm;
    }

    public double getAvgLatencyMs() {
        return avgLatencyMs;
    }

    public double getAvgPacketLossPct() {
        return avgPacketLossPct;
    }

    public double getAvgJitterMs() {
        return avgJitterMs;
    }

    public double getAvgBandwidthKbps() {
        return avgBandwidthKbps;
    }

    public int getGradeA() {
        return gradeA;
    }

    public int getGradeB() {
        return gradeB;
    }

    public int getGradeC() {
        return gradeC;
    }

    public int getGradeD() {
        return gradeD;
    }

    public int getGradeF() {
        return gradeF;
    }

    public String getDominantBestLink() {
        return dominantBestLink;
    }

    public String getQualityLabel() {
        return qualityLabel;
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

    public void setAvgScore(double avgScore) {
        this.avgScore = avgScore;
    }

    public void setAvgRssiDbm(double avgRssiDbm) {
        this.avgRssiDbm = avgRssiDbm;
    }

    public void setAvgLatencyMs(double avgLatencyMs) {
        this.avgLatencyMs = avgLatencyMs;
    }

    public void setAvgPacketLossPct(double avgPacketLossPct) {
        this.avgPacketLossPct = avgPacketLossPct;
    }

    public void setAvgJitterMs(double avgJitterMs) {
        this.avgJitterMs = avgJitterMs;
    }

    public void setAvgBandwidthKbps(double avgBandwidthKbps) {
        this.avgBandwidthKbps = avgBandwidthKbps;
    }

    public void setGradeA(int gradeA) {
        this.gradeA = gradeA;
    }

    public void setGradeB(int gradeB) {
        this.gradeB = gradeB;
    }

    public void setGradeC(int gradeC) {
        this.gradeC = gradeC;
    }

    public void setGradeD(int gradeD) {
        this.gradeD = gradeD;
    }

    public void setGradeF(int gradeF) {
        this.gradeF = gradeF;
    }

    public void setDominantBestLink(String dominantBestLink) {
        this.dominantBestLink = dominantBestLink;
    }

    public void setQualityLabel(String qualityLabel) {
        this.qualityLabel = qualityLabel;
    }

    public void setComputedAt(long computedAt) {
        this.computedAt = computedAt;
    }
}
