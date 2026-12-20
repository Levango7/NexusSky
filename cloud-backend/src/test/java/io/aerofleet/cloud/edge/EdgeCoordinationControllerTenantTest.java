package io.aerofleet.cloud.edge;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("EdgeCoordinationController 租户隔离：边缘结果只能按设备归属访问")
class EdgeCoordinationControllerTenantTest {

    private EdgeCoordinationService service;
    private EdgeCoordinationController controller;

    @BeforeEach
    void setUp() {
        service = new EdgeCoordinationService();
        controller = new EdgeCoordinationController(service);
        DeviceRegistry registry = new DeviceRegistry();
        registry.provision(1, 7);
        registry.provision(2, 8);
        ReflectionTestUtils.setField(controller, "deviceRegistry", registry);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("租户只能看到自己设备的 edge 结果（all/fusion），不能读别家")
    void tenantOnlySeesOwnEdgeResults() {
        service.submitResult(1, "t1", "detection", Map.of("confidence", 0.9));
        service.submitResult(2, "t2", "detection", Map.of("confidence", 0.1));
        TenantContext.setTenantId(7);

        assertThat(controller.allTasks()).containsOnlyKeys(1);
        assertThat(controller.fusionData(1)).hasSize(1);
        assertThatThrownBy(() -> controller.fusionData(2))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("租户不能向别家设备提交 edge result；本租户设备可提交")
    void tenantCannotSubmitToForeignDevice() {
        TenantContext.setTenantId(7);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sysid", 2);
        body.put("taskId", "t2");
        body.put("type", "detection");

        assertThatThrownBy(() -> controller.submitResult(body))
                .isInstanceOf(NotFoundException.class);
        assertThat(service.getResults(2)).isEmpty();

        body.put("sysid", 1);
        assertThat(controller.submitResult(body).get("status")).isEqualTo("OK");
        assertThat(service.getResults(1)).hasSize(1);
    }
}
