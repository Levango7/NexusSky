package io.aerofleet.cloud.twin;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.flightlog.FlightLogService;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

@DisplayName("TwinController 租户隔离：孪生状态与预测只返回本租户可见设备")
class TwinControllerTenantTest {

    private DigitalTwinService twinService;
    private TwinController controller;
    private ApplicationEventPublisher publisher;

    @BeforeEach
    void setUp() {
        twinService = new DigitalTwinService();
        twinService.syncTwin(1, 30.0, 120.0, 50.0, 90.0, 10.0, 80.0);
        twinService.syncTwin(2, 31.0, 121.0, 50.0, 0.0, 0.0, 50.0);
        publisher = mock(ApplicationEventPublisher.class);
        controller = new TwinController(
                twinService, new PredictionService(mock(FlightLogService.class)),
                new TwinComparisonService(), publisher);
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
    @DisplayName("租户只能看到自己的孪生态，外租户 sysid 的预测不计算也不发事件")
    void tenantOnlySeesOwnTwinAndPredictions() {
        TenantContext.setTenantId(7);

        assertThat(controller.allStates()).extracting(t -> t.sysid).containsExactly(1);
        assertThat(controller.droneState(1)).isNotNull();
        assertThat(controller.droneState(2)).isNull();
        assertThat(controller.predict(2, 10, false).trajectoryPoints).isEmpty();
        assertThat(controller.predict(2, 10, true).trajectoryPoints).isEmpty();
        verifyNoInteractions(publisher);
        assertThat(controller.predict(1, 10, false).trajectoryPoints).isNotEmpty();
    }
}
