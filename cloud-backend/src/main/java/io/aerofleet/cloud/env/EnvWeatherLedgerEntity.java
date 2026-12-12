package io.aerofleet.cloud.env;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDate;

/**
 * 环境气象条件历史台账实体（V49）：按租户 × 日的机队
 * 环境气象采样聚合快照。
 *
 * <p>由 {@link EnvWeatherLedgerService} 定时采样
 * {@link io.aerofleet.cloud.gateway.DeviceRegistry} 中各无人机
 * 的环境快照、逐日逐租户内存累加后，每日 03:25 对前一自然日
 * 做幂等 upsert 落库。覆盖环境气象仅内存快照、重启即失的
 * 缺口，供天气/雾霾/风沙等飞行条件维度的账单级历史与计费读取。
 *
 * <p>clear/cloudy/rain/snow/fog_count 为当日各天气码（0-4）
 * 采样数；dominant_weather 为当日出现最多的天气名；
 * avg_* 为当日采样均值。
 */
@Entity
@Table(name = "env_weather_daily")
public class EnvWeatherLedgerEntity {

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

    @Column(name = "clear_count", nullable = false)
    private int clearCount;

    @Column(name = "cloudy_count", nullable = false)
    private int cloudyCount;

    @Column(name = "rain_count", nullable = false)
    private int rainCount;

    @Column(name = "snow_count", nullable = false)
    private int snowCount;

    @Column(name = "fog_count", nullable = false)
    private int fogCount;

    @Column(name = "dominant_weather", nullable = false)
    private String dominantWeather;

    @Column(name = "avg_temperature", nullable = false)
    private double avgTemperature;

    @Column(name = "avg_humidity", nullable = false)
    private double avgHumidity;

    @Column(name = "avg_wind_speed", nullable = false)
    private double avgWindSpeed;

    @Column(name = "avg_wind_direction", nullable = false)
    private double avgWindDirection;

    @Column(name = "avg_gust", nullable = false)
    private double avgGust;

    @Column(name = "avg_visibility", nullable = false)
    private double avgVisibility;

    @Column(name = "avg_rain_rate", nullable = false)
    private double avgRainRate;

    @Column(name = "computed_at", nullable = false)
    private long computedAt;

    protected EnvWeatherLedgerEntity() {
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

    public int getClearCount() {
        return clearCount;
    }

    public int getCloudyCount() {
        return cloudyCount;
    }

    public int getRainCount() {
        return rainCount;
    }

    public int getSnowCount() {
        return snowCount;
    }

    public int getFogCount() {
        return fogCount;
    }

    public String getDominantWeather() {
        return dominantWeather;
    }

    public double getAvgTemperature() {
        return avgTemperature;
    }

    public double getAvgHumidity() {
        return avgHumidity;
    }

    public double getAvgWindSpeed() {
        return avgWindSpeed;
    }

    public double getAvgWindDirection() {
        return avgWindDirection;
    }

    public double getAvgGust() {
        return avgGust;
    }

    public double getAvgVisibility() {
        return avgVisibility;
    }

    public double getAvgRainRate() {
        return avgRainRate;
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

    public void setClearCount(int clearCount) {
        this.clearCount = clearCount;
    }

    public void setCloudyCount(int cloudyCount) {
        this.cloudyCount = cloudyCount;
    }

    public void setRainCount(int rainCount) {
        this.rainCount = rainCount;
    }

    public void setSnowCount(int snowCount) {
        this.snowCount = snowCount;
    }

    public void setFogCount(int fogCount) {
        this.fogCount = fogCount;
    }

    public void setDominantWeather(String dominantWeather) {
        this.dominantWeather = dominantWeather;
    }

    public void setAvgTemperature(double avgTemperature) {
        this.avgTemperature = avgTemperature;
    }

    public void setAvgHumidity(double avgHumidity) {
        this.avgHumidity = avgHumidity;
    }

    public void setAvgWindSpeed(double avgWindSpeed) {
        this.avgWindSpeed = avgWindSpeed;
    }

    public void setAvgWindDirection(double avgWindDirection) {
        this.avgWindDirection = avgWindDirection;
    }

    public void setAvgGust(double avgGust) {
        this.avgGust = avgGust;
    }

    public void setAvgVisibility(double avgVisibility) {
        this.avgVisibility = avgVisibility;
    }

    public void setAvgRainRate(double avgRainRate) {
        this.avgRainRate = avgRainRate;
    }

    public void setComputedAt(long computedAt) {
        this.computedAt = computedAt;
    }
}
