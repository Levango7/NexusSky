package io.aerofleet.cloud.gate;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.BadRequestException;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ApprovalController REST 端点单测（2026-12-01，审批工作流）。
 * <p>
 * 直接实例化 Controller + Service（无 MockMvc）；JwtDecoder 用空实现
 * （测试无 Authorization 头 → 操作人降级为 "api-key-client"）。
 * 覆盖：列表/查询、批准 200、重复决策 409、未知 404、非法状态 400、租户过滤。
 */
@DisplayName("ApprovalController 审批 REST 端点")
class ApprovalControllerTest {

    /** 桩执行器（不触达飞控）。 */
    private static final class FakeExecutor extends ApprovedCommandExecutor {
        ApprovalControllerTest owner;

        FakeExecutor() {
            super(null);
        }

        @Override
        public boolean supports(String action) {
            return "ARM_START_MISSION".equals(action);
        }

        @Override
        public String execute(ApprovalRequest request) {
            return "accepted";
        }
    }

    private ApprovalService service;
    private ApprovalController controller;

    @BeforeEach
    void setUp() {
        service = new ApprovalService(new FakeExecutor(), 300, 100, 3600);
        controller = new ApprovalController(service, token -> null);
    }

    private static Map<String, Object> body(String reason) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("reason", reason);
        return b;
    }

    @Test
    @DisplayName("列表：返回 approvals + pending 计数")
    void listReturnsRequests() {
        service.submit(9, "ARM_START_MISSION", "s", Map.of(), 7);
        Integer previous = TenantContext.getTenantId();
        TenantContext.setTenantId(7);
        try {
            ResponseEntity<Map<String, Object>> response = controller.list("PENDING");
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            List<?> approvals = (List<?>) response.getBody().get("approvals");
            assertThat(approvals).hasSize(1);
            assertThat(response.getBody().get("pending")).isEqualTo(1);
        } finally {
            TenantContext.setTenantId(previous);
        }
    }

    @Test
    @DisplayName("查询：未知申请单 404")
    void getUnknownReturns404() {
        ResponseEntity<Map<String, Object>> response = controller.get(999);
        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("批准：200，executed=true；重复批准 409")
    void approveThenConflict() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", Map.of(), null);

        ResponseEntity<Map<String, Object>> first =
                controller.approve(request.getId(), body("ok"), new MockHttpServletRequest());
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(first.getBody().get("status")).isEqualTo("APPROVED");
        assertThat(first.getBody().get("executed")).isEqualTo(true);

        ResponseEntity<Map<String, Object>> second =
                controller.approve(request.getId(), body("again"), new MockHttpServletRequest());
        assertThat(second.getStatusCode().value()).isEqualTo(409);
    }

    @Test
    @DisplayName("拒绝：200，状态 REJECTED")
    void rejectReturnsOk() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", Map.of(), null);
        ResponseEntity<Map<String, Object>> response =
                controller.reject(request.getId(), body("unsafe"), new MockHttpServletRequest());
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().get("status")).isEqualTo("REJECTED");
    }

    @Test
    @DisplayName("非法 status 参数：400（BadRequestException）")
    void invalidStatusRejected() {
        assertThatThrownBy(() -> controller.list("NOT_A_STATUS"))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    @DisplayName("租户：非本租户申请单查询返回 404（不泄露存在性）")
    void tenantIsolation() {
        ApprovalRequest other = service.submit(9, "ARM_START_MISSION", "s", Map.of(), 8);
        Integer previous = TenantContext.getTenantId();
        TenantContext.setTenantId(7);
        try {
            assertThat(controller.get(other.getId()).getStatusCode().value()).isEqualTo(404);
            assertThat(controller.list(null).getBody().get("approvals"))
                    .isEqualTo(List.of());
        } finally {
            TenantContext.setTenantId(previous);
        }
    }
}
