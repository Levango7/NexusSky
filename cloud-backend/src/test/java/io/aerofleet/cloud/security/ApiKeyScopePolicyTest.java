package io.aerofleet.cloud.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ApiKeyScopes：scopes 是 role 之上的能力限制")
class ApiKeyScopePolicyTest {

    @Test
    @DisplayName("空 scope 与 * 保留历史 role-only 语义；[] 也能解析")
    void legacyScopesStayRoleOnly() {
        assertThat(ApiKeyScopes.allows(null, "POST", "/api/v1/drones/1/commands")).isTrue();
        assertThat(ApiKeyScopes.allows("[]", "POST", "/api/v1/drones/1/commands")).isTrue();
        assertThat(ApiKeyScopes.allows("*", "POST", "/api/v1/drones/1/commands")).isTrue();
        assertThat(ApiKeyScopes.parse("[\"read\", \"write\"]")).containsExactly("read", "write");
    }

    @Test
    @DisplayName("ingest 只覆盖四条摄取腿的 POST，不能调一般 OPERATOR 端点")
    void ingestAllowsOnlyIngestionRoutes() {
        assertThat(ApiKeyScopes.allows("[ingest]", "POST", "/api/v1/alarms/events")).isTrue();
        assertThat(ApiKeyScopes.allows("[ingest]", "POST", "/api/v1/edge/results")).isTrue();
        assertThat(ApiKeyScopes.allows("[ingest]", "POST", "/api/v1/loRa/alarm")).isTrue();
        assertThat(ApiKeyScopes.allows("[ingest]", "POST", "/api/v1/offline-alarm/batch-upload")).isTrue();
        assertThat(ApiKeyScopes.allows("[ingest]", "POST", "/api/v1/offline-alarm/flush")).isTrue();
        // 路径归一化：摄取腿的尾部斜杠必须被剥掉，否则 ingest 会被一条等价路径挡死
        assertThat(ApiKeyScopes.allows("[ingest]", "POST", "/api/v1/alarms/events/")).isTrue();
        assertThat(ApiKeyScopes.allows("[ingest]", "GET", "/api/v1/alarms/events")).isFalse();
        assertThat(ApiKeyScopes.allows("[ingest]", "POST", "/api/v1/drones/1/commands")).isFalse();
    }

    @Test
    @DisplayName("read/write 只能覆盖各自 HTTP 方法；未知 scope fail-closed")
    void readWriteAndUnknownScope() {
        assertThat(ApiKeyScopes.allows("[read]", "GET", "/api/v1/drones")).isTrue();
        assertThat(ApiKeyScopes.allows("[read]", "POST", "/api/v1/drones/1/commands")).isFalse();
        assertThat(ApiKeyScopes.allows("[write]", "POST", "/api/v1/drones/1/commands")).isTrue();
        assertThat(ApiKeyScopes.allows("[write]", "GET", "/api/v1/drones")).isFalse();
        assertThat(ApiKeyScopes.allows("[ingest, telemetry:write]", "POST", "/api/v1/alarms/events")).isFalse();
    }

    @Test
    @DisplayName("drone:/mission: scope 按路径前缀限定")
    void resourceScopes() {
        assertThat(ApiKeyScopes.allows("[drone:read]", "GET", "/api/v1/drones/1/telemetry")).isTrue();
        assertThat(ApiKeyScopes.allows("[drone:read]", "POST", "/api/v1/drones/1/commands")).isFalse();
        assertThat(ApiKeyScopes.allows("[drone:write]", "POST", "/api/v1/drones/1/commands")).isTrue();
        assertThat(ApiKeyScopes.allows("[mission:write]", "POST", "/api/v1/drones/1/mission")).isTrue();
        assertThat(ApiKeyScopes.allows("[mission:write]", "POST", "/api/v1/drones/1/commands")).isFalse();
    }
}
