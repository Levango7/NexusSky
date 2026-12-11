package io.aerofleet.cloud.health;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDate;

/**
 * 无人机状态历史台账实体（V48）：按租户 × 日的机队健康状态
 * 采样聚合快照。
 *
 * <p>由 {@link DroneStatusLedgerService} 定时采样
 * {@link HealthMonitorService} 的机队最新评分、逐日逐租户内存累加
 * 后，每日 03:20 对前一自然日做幂等 upsert 落库。覆盖健康监控仅
 * 内存缓存最新值与有界历史、重启即失的缺口，供无人机状态维度
 * （良好/不良/无法工作）的账单级历史与计费读取。
 *
 * <p>avg_score 为当日采样均值；grade_a/b/c/d/f 为当日各等级采样数；
 * status_healthy/warning/critical 为当日采样按三分法
 * （良好 ≥80 / 不良 60-79 / 无法工作 &lt;60）计数；
 * dominant_grade 为当日出现最多的等级；status_label 为日均分
 * 映射的状态分级（良好/不良/无法工作）。
 */
@Entity
@Table(name = "drone_status_daily")
public class DroneStatusLedgerEntity {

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

    @Column(name = "avg_score", nullable = false)
    private double avgScore;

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

    @Column(name = "status_healthy", nullable = false)
    private int statusHealthy;

    @Column(name = "status_warning", nullable = false)
    private int statusWarning;

    @Column(name = "status_critical", nullable = false)
    private int statusCritical;

    @Column(name = "dominant_grade", nullable = false)
    private String dominantGrade;

    @Column(name = "status_label", nullable = false)
    private String statusLabel;

    @Column(name = "computed_at", nullable = false)
    private long computedAt;

    protected DroneStatusLedgerEntity() {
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

    public double getAvgScore() {
        return avgScore;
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

    public int getStatusHealthy() {
        return statusHealthy;
    }

    public int getStatusWarning() {
        return statusWarning;
    }

    public int getStatusCritical() {
        return statusCritical;
    }

    public String getDominantGrade() {
        return dominantGrade;
    }

    public String getStatusLabel() {
        return statusLabel;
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

    public void setAvgScore(double avgScore) {
        this.avgScore = avgScore;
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

    public void setStatusHealthy(int statusHealthy) {
        this.statusHealthy = statusHealthy;
    }

    public void setStatusWarning(int statusWarning) {
        this.statusWarning = statusWarning;
    }

    public void setStatusCritical(int statusCritical) {
        this.statusCritical = statusCritical;
    }

    public void setDominantGrade(String dominantGrade) {
        this.dominantGrade = dominantGrade;
    }

    public void setStatusLabel(String statusLabel) {
        this.statusLabel = statusLabel;
    }

    public void setComputedAt(long computedAt) {
        this.computedAt = computedAt;
    }
}
