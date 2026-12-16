package io.aerofleet.cloud.dock;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link DockRegisterRequest} 的 JSR-303 约束，以及 REST 入口确实带了 {@code @Valid}。
 * <p>
 * 机巢注册此前收裸 Map：缺字段/类型错会一路写进实体或静默变 null，
 * 最后在 DB 非空约束处炸成 500。这里同时钉两件事：
 * <ol>
 *   <li>约束本身良构（空串、越界经纬度、非正 sysid、超长字段都拒绝）；</li>
 *   <li>{@code DockController#register} 的参数上确实有 {@code @Valid}——
 *       否则注解写得再对也不会执行。</li>
 * </ol>
 */
@DisplayName("DockRegisterRequest JSR-303 约束 + 入口 @Valid")
class DockRegisterRequestValidationTest {

    private static Validator validator;

    @BeforeAll
    static void setUpValidator() {
        validator = Validation.buildDefaultValidatorFactory().getValidator();
    }

    private static Set<ConstraintViolation<DockRegisterRequest>> violations(
            DockRegisterRequest req) {
        return validator.validate(req);
    }

    @Test
    @DisplayName("最小合法请求（name+sn，其余可空）零违规")
    void minimalRequestIsValid() {
        assertThat(violations(new DockRegisterRequest(
                "A区机巢", "DOCK-001", null, null, null, null))).isEmpty();
    }

    @Test
    @DisplayName("name/sn 为空串即拒绝")
    void blankNameOrSnRejected() {
        assertThat(violations(new DockRegisterRequest(
                " ", "DOCK-001", null, null, null, null)))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("name");
        assertThat(violations(new DockRegisterRequest(
                "A区机巢", "", null, null, null, null)))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("sn");
    }

    @Test
    @DisplayName("经纬度越界与非正 sysid 拒绝")
    void rangeAndPositiveChecks() {
        DockRegisterRequest req = new DockRegisterRequest(
                "A区机巢", "DOCK-001", "M3D", 91.0, -181.0, 0);
        assertThat(violations(req))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactlyInAnyOrder("lat", "lon", "droneSysid");
    }

    @Test
    @DisplayName("超长字段拒绝（防止把超长串写进无长度约束的列）")
    void oversizedFieldsRejected() {
        String tooLong = "x".repeat(65);
        assertThat(violations(new DockRegisterRequest(
                tooLong, tooLong, tooLong, null, null, null)))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactlyInAnyOrder("name", "sn", "model");
    }

    @Test
    @DisplayName("DockController#register 的参数带 @Valid（注解真会执行）")
    void controllerRegisterIsAnnotatedValid() throws NoSuchMethodException {
        Method register = DockController.class.getMethod(
                "register", DockRegisterRequest.class);
        Parameter body = register.getParameters()[0];
        assertThat(body.isAnnotationPresent(jakarta.validation.Valid.class))
                .as("没有 @Valid，DTO 上的约束不会执行")
                .isTrue();
    }
}
