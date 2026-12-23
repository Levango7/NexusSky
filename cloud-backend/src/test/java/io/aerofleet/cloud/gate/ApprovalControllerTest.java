package io.aerofleet.cloud.gate;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.BadRequestException;
import io.aerofleet.cloud.security.ApiKeyContext;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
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
 * 直接实例化 Controller + Service（无 MockMvc）；JwtDecoder 用空实现。
 * 身份：API Key 场景通过 ApiKeyContext.set 设置 keyId（审计可归属）；
 * 无任何可解析身份时批准被拒（401）。覆盖列表/查询、批准 200（仅标记 APPROVED）、
 * 重复决策 409、未知 404、非法状态 400、租户过滤。
 */
@DisplayName("ApprovalController 审批 REST 端点")
class ApprovalControllerTest {

    private ApprovalService service;
    private ApprovalController controller;

    @BeforeEach
    void setUp() {
        service = new ApprovalService(300, 100, 3600, 604800);
        controller = new ApprovalController(service, token -> null);
    }

    @AfterEach
    void tearDown() {
        ApiKeyContext.clear();
        TenantContext.setTenantId(null);
    }

    private static Map<String, Object> body(String reason) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("reason", reason);
        return b;
    }

    @Test
    @DisplayName("列表：返回 approvals + 可见范围内 pending 计数")
    void listReturnsRequests() {
        service.submit(9, "ARM_START_MISSION", "s", Map.of(), 7);
        TenantContext.setTenantId(7);
        ResponseEntity<Map<String, Object>> response = controller.list("PENDING");
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        List<?> approvals = (List<?>) response.getBody().get("approvals");
        assertThat(approvals).hasSize(1);
        assertThat(response.getBody().get("pending")).isEqualTo(1);
    }

    @Test
    @DisplayName("查询：未知申请单 404")
    void getUnknownReturns404() {
        ResponseEntity<Map<String, Object>> response = controller.get(999);
        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("批准：无可解析身份 → 401（审批不接受匿名/不可归属操作人）")
    void approveWithoutIdentityIsRejected() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", Map.of(), null);
        ResponseEntity<Map<String, Object>> response =
                controller.approve(request.getId(), body("ok"), new MockHttpServletRequest());
        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.PENDING);
    }

    @Test
    @DisplayName("批准：API Key 身份 → 200 APPROVED（executed=false，等待调度周期执行）")
    void approveWithApiKeyMarksApproved() {
        ApiKeyContext.set("key-1", null, "[\"o\"]", "OPERATOR");
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", Map.of(), null);

        ResponseEntity<Map<String, Object>> first =
                controller.approve(request.getId(), body("ok"), new MockHttpServletRequest());
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(first.getBody().get("status")).isEqualTo("APPROVED");
        assertThat(first.getBody().get("executed")).isEqualTo(false);
        assertThat(first.getBody().get("decidedBy")).isEqualTo("apikey:key-1");

        ResponseEntity<Map<String, Object>> second =
                controller.approve(request.getId(), body("again"), new MockHttpServletRequest());
        assertThat(second.getStatusCode().value()).isEqualTo(409);
    }

    @Test
    @DisplayName("拒绝：API Key 身份 → 200 REJECTED")
    void rejectReturnsOk() {
        ApiKeyContext.set("key-2", null, "[\"o\"]", "OPERATOR");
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
        TenantContext.setTenantId(7);
        assertThat(controller.get(other.getId()).getStatusCode().value()).isEqualTo(404);
        assertThat(controller.list(null).getBody().get("approvals"))
                .isEqualTo(List.of());
    }

    @Test
    @DisplayName("落库失败：批准/拒绝返回 503，不假装 200")
    void persistFailureMapsTo503() {
        ApprovalService failing = new ApprovalService(300, 100, 3600, 604800);
        ApprovalTicketRepository repo = org.mockito.Mockito.mock(ApprovalTicketRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(failing, "ticketRepository", repo);
        ApprovalController failingController = new ApprovalController(failing, token -> null);

        ApprovalRequest request = failing.submit(9, "ARM_START_MISSION", "s", Map.of(), null);
        assertThat(request).isNotNull();
        org.mockito.Mockito.reset(repo);
        org.mockito.Mockito.when(repo.save(org.mockito.ArgumentMatchers.any(ApprovalTicketEntity.class)))
                .thenThrow(new RuntimeException("db down"));
        ApiKeyContext.set("key-1", null, "[\"o\"]", "OPERATOR");

        ResponseEntity<Map<String, Object>> approveResp =
                failingController.approve(request.getId(), body("ok"), new MockHttpServletRequest());
        ResponseEntity<Map<String, Object>> rejectResp =
                failingController.reject(request.getId(), body("no"), new MockHttpServletRequest());

        assertThat(approveResp.getStatusCode().value()).isEqualTo(503);
        assertThat(approveResp.getBody().get("error").toString()).contains("persisted");
        assertThat(rejectResp.getStatusCode().value()).isEqualTo(503);
    }
}
