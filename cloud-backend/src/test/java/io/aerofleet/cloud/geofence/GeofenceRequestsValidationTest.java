package io.aerofleet.cloud.geofence;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GeofenceRequests} 约束契约：围栏名称/类型/几何字段/多边形点数。
 */
@DisplayName("GeofenceRequests JSR-303 约束")
class GeofenceRequestsValidationTest {

    private static Validator validator;

    @BeforeAll
    static void setUpValidator() {
        validator = Validation.buildDefaultValidatorFactory().getValidator();
    }

    private static Set<String> paths(Object req) {
        @SuppressWarnings({"unchecked", "rawtypes"})
        Set<ConstraintViolation<?>> violations = (Set) validator.validate(req);
        return violations.stream()
                .map(v -> v.getPropertyPath().toString())
                .collect(Collectors.toSet());
    }

    @Test
    @DisplayName("Zone：name/type 必填，id 可空（更新走路径 id）")
    void zoneRequiredFields() {
        assertThat(paths(new GeofenceRequests.Zone(
                null, " ", " ", null, null, null, null, null, null, null, null)))
                .containsExactlyInAnyOrder("name", "type");
        assertThat(paths(new GeofenceRequests.Zone(
                null, "base", "CIRCLE", 22.5, 113.9, 500.0, null, null, null, null, null)))
                .isEmpty();
    }

    @Test
    @DisplayName("Zone：几何字段范围与半径正值")
    void zoneGeometryChecks() {
        assertThat(paths(new GeofenceRequests.Zone(
                1, "base", "CIRCLE", 91.0, -181.0, 0.0, null, null, null, null, null)))
                .containsExactlyInAnyOrder("centerLat", "centerLon", "radiusM");
    }

    @Test
    @DisplayName("Zone：多边形至少 3 个点，点内 lat/lon 必填且范围合法")
    void zonePolygonChecks() {
        assertThat(paths(new GeofenceRequests.Zone(
                2, "area", "POLYGON", null, null, null,
                List.of(new GeofenceRequests.GeoPoint(22.0, 113.0),
                        new GeofenceRequests.GeoPoint(22.0, 114.0)),
                null, null, null, null)))
                .containsExactly("points");

        assertThat(paths(new GeofenceRequests.Zone(
                2, "area", "POLYGON", null, null, null,
                List.of(new GeofenceRequests.GeoPoint(null, 200.0),
                        new GeofenceRequests.GeoPoint(22.0, 114.0),
                        new GeofenceRequests.GeoPoint(23.0, 114.0)),
                null, null, null, null)))
                .anyMatch(p -> p.startsWith("points[0]"));
    }

    @Test
    @DisplayName("Zone：name 长度上限，action/fenceType 长度上限")
    void zoneSizeChecks() {
        assertThat(paths(new GeofenceRequests.Zone(
                1, "n".repeat(129), "CIRCLE", null, null, null, null,
                "a".repeat(33), null, "f".repeat(33), null)))
                .containsExactlyInAnyOrder("name", "action", "fenceType");
    }
}
