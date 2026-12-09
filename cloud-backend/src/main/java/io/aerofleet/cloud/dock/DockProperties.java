package io.aerofleet.cloud.dock;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * F2 机巢管控配置（aerofleet.dock.*）。
 * <p>
 * transport 默认 sim（HTTP 回环到机巢模拟器），与 C1 的 NoopReportSink 同型：
 * 缺省即工作，MQTT 属生产阶段显式开启。
 */
@Component
@ConfigurationProperties(prefix = "aerofleet.dock")
public class DockProperties {

    /** 传输实现：sim（默认）| mqtt（生产 seam，需 Broker，见 README 边界）。 */
    private String transport = "sim";

    /** sim 模式机巢模拟器基址（dock-sim 的 HTTP 端口）。 */
    private String simBaseUrl = "http://127.0.0.1:18081";

    /**
     * sim 模式按 SN 的基址覆盖（多机巢回环）：命中的 SN 命令发到各自模拟器，
     * 与 MQTT 传输按 thing/product/{sn}/services 寻址同义；未命中回落 simBaseUrl。
     */
    private Map<String, String> simBaseUrls = new LinkedHashMap<>();

    /** mqtt 模式 Broker 地址（tcp://host:1883 或 ssl://…）。transport=mqtt 时必填（空缺启动 fail-fast）。 */
    private String mqttBrokerUrl = "";
    /** mqtt 凭据（可空；EMQX 等 Broker 常要求）。 */
    private String mqttUsername = "";
    private String mqttPassword = "";
    /** 私有 CA（PEM，可多证书）；空=用 JVM 默认 truststore。 */
    private String mqttCaCertPath = "";
    /** 双向 TLS 客户端证书（PEM）与未加密 PKCS#8 私钥；两者必须同时给。 */
    private String mqttClientCertPath = "";
    private String mqttClientKeyPath = "";

    /** 命令超时（ms）：超时记 WARN 并返回 504，不自动置 FAULT。 */
    private int commandTimeoutMs = 5000;

    /** 心跳周期与离线判定：超过 periods × heartbeatPeriodMs 无 OSD 判 OFFLINE。 */
    private long heartbeatPeriodMs = 5000;
    private int offlineAfterPeriods = 3;

    /** 温度阈值缺省（单巢可覆盖）：≥warn 记温度告警，≥crit 置 FAULT。 */
    private double tempWarnC = 55;
    private double tempCritC = 70;

    /** 单次无人值守任务的飞行超时（min），超时判 FAILED 并尝试关门。 */
    private int unattendedFlightTimeoutMin = 30;

    /** 日结度量重算回溯天数（幂等重算窗口）。 */
    private int metricsRollupDays = 7;

    /**
     * MQTT 凭据一致性：Paho 只在 username 非空时才设置 password。
     * 只给 password 不给 username 会静默降级为匿名连接——若 broker 允许匿名，
     * 运维会误以为凭据已生效。transport=mqtt 时直接拒启。
     *
     * <p>Helm 在模板阶段也有同名门禁；这里是 Compose / 裸 jar 部署的兜底。
     */
    @PostConstruct
    void validateMqttCredentials() {
        if (!"mqtt".equalsIgnoreCase(transport)) return;
        if (mqttPassword != null && !mqttPassword.isBlank()
                && (mqttUsername == null || mqttUsername.isBlank())) {
            throw new IllegalStateException(
                    "aerofleet.dock.mqtt-password requires a non-blank aerofleet.dock.mqtt-username"
                            + "（Paho 会静默忽略没有 username 的 password）");
        }
        boolean tls = hasText(mqttCaCertPath) || hasText(mqttClientCertPath) || hasText(mqttClientKeyPath);
        if (tls && (mqttBrokerUrl == null || !mqttBrokerUrl.toLowerCase().startsWith("ssl://"))) {
            throw new IllegalStateException(
                    "MQTT TLS certificate paths require aerofleet.dock.mqtt-broker-url=ssl://..."
                            + "（tcp:// 下证书不会生效，不能静默忽略）");
        }
        if (hasText(mqttClientCertPath) != hasText(mqttClientKeyPath)) {
            throw new IllegalStateException(
                    "aerofleet.dock.mqtt-client-cert-path 与 mqtt-client-key-path 必须同时配置");
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public String getTransport() { return transport; }
    public void setTransport(String transport) { this.transport = transport; }
    public String getSimBaseUrl() { return simBaseUrl; }
    public void setSimBaseUrl(String simBaseUrl) { this.simBaseUrl = simBaseUrl; }
    public Map<String, String> getSimBaseUrls() { return simBaseUrls; }
    public void setSimBaseUrls(Map<String, String> simBaseUrls) { this.simBaseUrls = simBaseUrls; }
    public String getMqttBrokerUrl() { return mqttBrokerUrl; }
    public void setMqttBrokerUrl(String mqttBrokerUrl) { this.mqttBrokerUrl = mqttBrokerUrl; }
    public String getMqttUsername() { return mqttUsername; }
    public void setMqttUsername(String mqttUsername) { this.mqttUsername = mqttUsername; }
    public String getMqttPassword() { return mqttPassword; }
    public void setMqttPassword(String mqttPassword) { this.mqttPassword = mqttPassword; }
    public String getMqttCaCertPath() { return mqttCaCertPath; }
    public void setMqttCaCertPath(String v) { this.mqttCaCertPath = v; }
    public String getMqttClientCertPath() { return mqttClientCertPath; }
    public void setMqttClientCertPath(String v) { this.mqttClientCertPath = v; }
    public String getMqttClientKeyPath() { return mqttClientKeyPath; }
    public void setMqttClientKeyPath(String v) { this.mqttClientKeyPath = v; }
    public int getCommandTimeoutMs() { return commandTimeoutMs; }
    public void setCommandTimeoutMs(int commandTimeoutMs) { this.commandTimeoutMs = commandTimeoutMs; }
    public long getHeartbeatPeriodMs() { return heartbeatPeriodMs; }
    public void setHeartbeatPeriodMs(long heartbeatPeriodMs) { this.heartbeatPeriodMs = heartbeatPeriodMs; }
    public int getOfflineAfterPeriods() { return offlineAfterPeriods; }
    public void setOfflineAfterPeriods(int offlineAfterPeriods) { this.offlineAfterPeriods = offlineAfterPeriods; }
    public double getTempWarnC() { return tempWarnC; }
    public void setTempWarnC(double tempWarnC) { this.tempWarnC = tempWarnC; }
    public double getTempCritC() { return tempCritC; }
    public void setTempCritC(double tempCritC) { this.tempCritC = tempCritC; }
    public int getUnattendedFlightTimeoutMin() { return unattendedFlightTimeoutMin; }
    public void setUnattendedFlightTimeoutMin(int v) { this.unattendedFlightTimeoutMin = v; }
    public int getMetricsRollupDays() { return metricsRollupDays; }
    public void setMetricsRollupDays(int metricsRollupDays) { this.metricsRollupDays = metricsRollupDays; }
}
