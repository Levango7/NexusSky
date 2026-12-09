package io.aerofleet.cloud.defect;

import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.core.env.Environment;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 缺陷租户隔离回归。
 *
 * <h2>被钉住的缺陷</h2>
 *
 * 修复前：{@code defects} 表有 {@code tenant_id} 列，但
 * <ul>
 *   <li>写侧恒写 null（{@code DefectController} 与 {@code CaptureService} 都传 null）；</li>
 *   <li>读侧<b>完全不过滤</b>——{@code DefectService.list} 走裸
 *       {@code findByStatusInOrderByCreatedAtDesc} / {@code findAll}，
 *       {@code get(id)} 也不判可见性。</li>
 * </ul>
 * 后果：{@code GET /api/v1/defects}（{@code @RequireRole(OBSERVER)}）让任一租户的
 * 操作员读到<b>全部租户</b>的缺陷（含坐标与备注）；{@code GET /api/v1/defects/{id}}
 * 可按 id 逐条探测。
 *
 * <h2>本类证明的不变式</h2>
 *
 * 具体租户只看本租户（未归属的缺陷对其不可见）；越权与"不存在"同一应答；
 * 全局管理员看全部；{@code NO_ACCESS} 什么都看不到；自动晋升的<b>去重不跨租户</b>。
 */
@DisplayName("缺陷租户隔离：列表/详情/裁决/去重按租户过滤")
class DefectTenantIsolationTest {

    private DefectRepository defects;
    private DefectService svc;

    @BeforeEach
    void setUp() {
        defects = mock(DefectRepository.class);
        Environment env = mock(Environment.class);
        when(env.getProperty("aerofleet.defect.auto-promote-confidence", Double.class, 0.6))
                .thenReturn(0.6);
        svc = new DefectService(defects, env);
        when(defects.save(any(DefectEntity.class))).thenAnswer(inv -> {
            DefectEntity d = inv.getArgument(0);
            if (d.id == null) {
                d.id = 1L;
            }
            return d;
        });
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private DefectEntity defect(long id, String tenantId) {
        DefectEntity d = new DefectEntity();
        d.id = id;
        d.tenantId = tenantId;
        d.kind = "CRACK";
        d.status = "OPEN";
        d.lat = 22.59;
        d.lon = 113.93;
        return d;
    }

    // ------------------------------------------------------------------
    // 列表
    // ------------------------------------------------------------------

    @Test
    @DisplayName("列表：租户会话只走带 tenantId 的查询（不再走裸 findAll）")
    void listUsesTenantScopedQuery() {
        DefectEntity mine = defect(1, "42");
        when(defects.findByTenantIdOrderByCreatedAtDesc("42")).thenReturn(List.of(mine));

        TenantContext.setTenantId(42);
        List<DefectEntity> out = svc.list(null);

        assertThat(out).containsExactly(mine);
        verify(defects, never()).findAll(any(org.springframework.data.domain.Sort.class));
        verify(defects, never()).findByStatusInOrderByCreatedAtDesc(anyList());
    }

    @Test
    @DisplayName("列表（带状态）：租户 + 状态双条件")
    void listWithStatusUsesTenantScopedQuery() {
        when(defects.findByTenantIdAndStatusInOrderByCreatedAtDesc("42", List.of("OPEN")))
                .thenReturn(List.of(defect(1, "42")));

        TenantContext.setTenantId(42);
        assertThat(svc.list("OPEN")).hasSize(1);
    }

    @Test
    @DisplayName("全局管理员看全部（含未归属）")
    void globalAdminSeesAll() {
        when(defects.findAll(any(org.springframework.data.domain.Sort.class)))
                .thenReturn(List.of(defect(1, "42"), defect(2, null)));

        TenantContext.setTenantId(null);
        assertThat(svc.list(null)).hasSize(2);
    }

    @Test
    @DisplayName("NO_ACCESS 会话什么都看不到（不能当成全局管理员）")
    void noAccessSeesNothing() {
        TenantContext.setTenantId(TenantContext.NO_ACCESS);
        assertThat(svc.list(null)).isEmpty();
        assertThat(svc.list("OPEN")).isEmpty();
    }

    @Test
    @DisplayName("按杆塔号列缺陷同样按租户过滤")
    void listByTowerNoIsTenantScoped() {
        when(defects.findByTenantIdAndTowerNoAndStatusInOrderByCreatedAtDesc(
                "42", "T-012", DefectService.DISPATCHABLE)).thenReturn(List.of(defect(1, "42")));

        TenantContext.setTenantId(42);
        assertThat(svc.listByTowerNo("T-012", null)).hasSize(1);
    }

    // ------------------------------------------------------------------
    // 详情与裁决
    // ------------------------------------------------------------------

    @Test
    @DisplayName("越权取缺陷：与\"不存在\"同一应答（不制造 ID 探测面）")
    void getForeignDefectBehavesLikeNotFound() {
        when(defects.findById(9L)).thenReturn(Optional.of(defect(9, "43")));

        TenantContext.setTenantId(42);
        assertThatThrownBy(() -> svc.get(9L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown defect 9");
    }

    @Test
    @DisplayName("本租户缺陷正常可取")
    void getOwnDefectAllowed() {
        DefectEntity mine = defect(9, "42");
        when(defects.findById(9L)).thenReturn(Optional.of(mine));

        TenantContext.setTenantId(42);
        assertThat(svc.get(9L)).isSameAs(mine);
    }

    @Test
    @DisplayName("越权裁决状态：同样按\"不存在\"拒绝（不能改别人的缺陷）")
    void setStatusOnForeignDefectRejected() {
        when(defects.findById(9L)).thenReturn(Optional.of(defect(9, "43")));

        TenantContext.setTenantId(42);
        assertThatThrownBy(() -> svc.setStatus(9L, "CONFIRMED", "越权"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown defect 9");
        verify(defects, never()).save(any(DefectEntity.class));
    }

    // ------------------------------------------------------------------
    // 写入归属
    // ------------------------------------------------------------------

    @Test
    @DisplayName("人工立案写入当前租户归属")
    void createManualStampsTenant() {
        TenantContext.setTenantId(42);

        DefectEntity d = svc.createManual("CRACK", 22.59, 113.93, 0.9, "巡检发现", "42");

        assertThat(d.tenantId).isEqualTo("42");
    }

    // ------------------------------------------------------------------
    // 自动晋升去重
    // ------------------------------------------------------------------

    @Test
    @DisplayName("自动晋升去重不跨租户：A 租户的观测不会折叠到 B 租户的缺陷上")
    void autoPromoteDedupDoesNotCrossTenant() {
        // 43 租户自己的集合是空的；42 租户的缺陷对它不可见
        when(defects.findByTenantIdAndStatusInOrderByCreatedAtDesc(
                eq("43"), anyList())).thenReturn(List.of());
        when(defects.findByTenantIdIsNullAndStatusInOrderByCreatedAtDesc(anyList()))
                .thenReturn(List.of());

        svc.onCapture(1, 9, List.of(Map.of(
                "kind", "CRACK", "confidence", 0.9, "lat", 22.59, "lon", 113.93)), "43");

        ArgumentCaptor<DefectEntity> captor = ArgumentCaptor.forClass(DefectEntity.class);
        verify(defects).save(captor.capture());
        assertThat(captor.getValue().tenantId)
                .as("新立的缺陷必须归属观测方租户，而不是落到别人头上")
                .isEqualTo("43");
    }
}
