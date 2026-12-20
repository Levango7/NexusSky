package io.aerofleet.cloud.route;

import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 行业航线模板 REST（F3 + P1-8 缺陷复检）：四类模板生成，输出可直接下发到
 * POST /api/v1/drones/{sysid}/mission 的航点列表。
 * <p>
 * 生成是纯计算（无副作用），OPERATOR 可用；参数问题 400 + 字段名。
 */
@RestController
@RequestMapping("/api/v1/route-templates")
public class RouteTemplateController {

    private final DefectRecheckRouteService defectRecheck;

    public RouteTemplateController(DefectRecheckRouteService defectRecheck) {
        this.defectRecheck = defectRecheck;
    }

    @PostMapping("/generate")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> generate(
            @Valid @RequestBody RouteTemplateRequests.Generate req) {
        String type = req.type();
        try {
            RouteGenerator.Result r = switch (type) {
                case "tower" -> RouteGenerator.tower(
                        towersOf(req.towers()),
                        defaultValue(req.altM(), 60),
                        defaultValue(req.orbitRadiusM(), 25),
                        req.orbitPoints() == null ? 4 : req.orbitPoints(),
                        defaultValue(req.hoverSec(), 5));
                case "solar" -> RouteGenerator.solar(
                        polyOf(req.polygon(), "polygon"),
                        defaultValue(req.altM(), 60),
                        defaultValue(req.lineSpacingM(), 30),
                        defaultValue(req.directionDeg(), 0));
                case "pipeline" -> RouteGenerator.pipeline(
                        polyOf(req.line(), "line"),
                        defaultValue(req.altM(), 60),
                        defaultValue(req.stepM(), 50));
                case "shoreline" -> RouteGenerator.shoreline(
                        polyOf(req.polygon(), "polygon"),
                        defaultValue(req.altM(), 60),
                        defaultValue(req.stepM(), 50),
                        defaultValue(req.offsetM(), 0));
                default -> throw new IllegalArgumentException(
                        "unknown type: " + type + " (tower|solar|pipeline|shoreline)");
            };
            return ResponseEntity.ok(view(r));
        } catch (IllegalArgumentException e) {
            return bad(e.getMessage());
        }
    }

    /**
     * 缺陷复检航线（P1-8："按杆塔号 + 缺陷复检"）：为未消缺缺陷生成 tower 复检航线。
     * <p>
     * 入参：{towerNos?: string[], workOrderId?: number, altM?, orbitRadiusM?,
     * orbitPoints?, hoverSec?}——至少给一个。返回与 tower 模板同构的航点视图，
     * 外加 sourceDefectIds / unlinkedDefectIds / towers 摘要（哪个塔欠着哪几笔）。
     */
    @PostMapping("/defect-recheck")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> defectRecheck(
            @Valid @RequestBody RouteTemplateRequests.DefectRecheck req) {
        try {
            Map<String, Object> out = defectRecheck.generate(
                    normalizeTowerNos(req.towerNos()), req.workOrderId(),
                    req.altM(), req.orbitRadiusM(),
                    req.orbitPoints(),
                    req.hoverSec());
            return ResponseEntity.ok(out);
        } catch (IllegalArgumentException e) {
            return bad(e.getMessage());
        }
    }

    // ------------------------------------------------------------------

    static Map<String, Object> view(RouteGenerator.Result r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", r.type());
        out.put("waypointCount", r.waypoints().size());
        out.put("estKm", r.estKm());
        out.put("altM", r.altM());
        out.put("waypoints", r.waypoints().stream().map(RouteTemplateController::pointView).toList());
        out.put("legs", r.legs().stream().map(leg -> Map.of(
                "towerNo", leg.towerNo(),
                "waypoints", leg.waypoints().stream()
                        .map(RouteTemplateController::pointView).toList())).toList());
        return out;
    }

    private static Map<String, Object> pointView(RouteGenerator.Point p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cmd", p.cmd());
        m.put("lat", p.lat());
        m.put("lon", p.lon());
        m.put("alt", p.alt());
        m.put("holdTime", p.holdTime());
        return m;
    }

    private static List<RouteGenerator.Tower> towersOf(List<RouteTemplateRequests.Tower> towers) {
        if (towers == null || towers.isEmpty()) {
            throw new IllegalArgumentException("invalid route template parameter: towers (non-empty array)");
        }
        List<RouteGenerator.Tower> out = new ArrayList<>();
        for (RouteTemplateRequests.Tower t : towers) {
            if (t == null) {
                throw new IllegalArgumentException("invalid route template parameter: towers[] must be objects");
            }
            out.add(new RouteGenerator.Tower(t.towerNo(), t.lat(), t.lon()));
        }
        return out;
    }

    /** 坐标数组：[[lat,lon],...]；polygon/line 共用（点名用于报错）。 */
    private static double[][] polyOf(List<List<Double>> pairs, String field) {
        if (pairs == null || pairs.size() < 2) {
            throw new IllegalArgumentException(
                    "invalid route template parameter: " + field + " (non-empty array)");
        }
        double[][] out = new double[pairs.size()][];
        for (int i = 0; i < pairs.size(); i++) {
            List<Double> p = pairs.get(i);
            if (p == null || p.size() < 2 || p.get(0) == null || p.get(1) == null) {
                throw new IllegalArgumentException(
                        "invalid route template parameter: " + field + "[] must be [lat,lon] pairs");
            }
            out[i] = new double[]{p.get(0), p.get(1)};
        }
        return out;
    }

    private static double defaultValue(Double value, double dflt) {
        return value == null ? dflt : value;
    }

    /** 数组入参：去除两端空白、跳过空串；null 透传（由服务按「未提供」处理）。 */
    private static List<String> normalizeTowerNos(List<String> raw) {
        if (raw == null) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (String s : raw) {
            String trimmed = s == null ? null : s.trim();
            if (trimmed != null && !trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static ResponseEntity<Map<String, Object>> bad(String message) {
        return ResponseEntity.badRequest().body(Map.of("status", "error", "result", message));
    }
}