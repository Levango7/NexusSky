package io.aerofleet.cloud.api;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springdoc.webmvc.api.OpenApiWebMvcResource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;

/**
 * OpenAPI Spec 导出端点。
 * <p>
 * 提供经过认证的 OpenAPI spec 导出，供客户生成 SDK 或集成工具链。
 * 与 SpringDoc 内置的 {@code /v3/api-docs} 不同，此端点：
 * <ul>
 *   <li>需要 JWT 或 API Key 认证（防止未授权 spec 泄露）</li>
 *   <li>提供 JSON 和 YAML 两种格式</li>
 *   <li>仅在 {@code springdoc.api-docs.enabled=true} 时可导出（prod 默认开、staging 默认关，
 *       关闭时返回 503——不是“不受开关影响”）</li>
 * </ul>
 * <p>
 * 端点：
 * <ul>
 *   <li>GET /api/v1/openapi/json — 导出 OpenAPI JSON</li>
 *   <li>GET /api/v1/openapi/yaml — 导出 OpenAPI YAML</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/openapi")
@RequireRole(Role.OBSERVER)
public class OpenApiExportController {

    private static final Logger log = LoggerFactory.getLogger(OpenApiExportController.class);

    /**
     * 真正负责“把 HandlerMapping 变成 spec”的构建器。
     * <p>
     * 不能直接调 {@code OpenAPIService.build(Locale)}：它只返回模板 + 已缓存的映射，
     * 在请求上下文之外 mappingsMap 是空的——实测导出结果 paths=0。必须走
     * {@link OpenApiWebMvcResource}，它会遍历当前 HandlerMapping 并填充 paths。
     */
    @Autowired(required = false)
    private OpenApiWebMvcResource openApiWebMvcResource;

    /**
     * 导出 OpenAPI JSON spec。
     * <p>
     * GET /api/v1/openapi/json → application/json
     * <p>
     * 需要认证（JWT Bearer Token 或 X-API-Key Header）。
     *
     * @return OpenAPI JSON 字符串
     */
    @GetMapping(value = "/json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> exportJson(HttpServletRequest request) throws Exception {
        if (openApiWebMvcResource == null) {
            log.warn("OpenApiWebMvcResource 不可用（springdoc.api-docs.enabled=false）");
            return ResponseEntity.status(503).body("OpenAPI spec 导出未启用");
        }
        byte[] json = openApiWebMvcResource.openapiJson(
                request, "/v3/api-docs", Locale.getDefault());
        log.debug("OpenAPI JSON spec 导出成功");
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(new String(json, StandardCharsets.UTF_8));
    }

    /**
     * 导出 OpenAPI YAML spec。
     * <p>
     * GET /api/v1/openapi/yaml → application/yaml
     * <p>
     * 需要认证（JWT Bearer Token 或 X-API-Key Header）。
     *
     * @return OpenAPI YAML 字符串
     */
    @GetMapping(value = "/yaml", produces = "application/yaml")
    public ResponseEntity<String> exportYaml(HttpServletRequest request) throws Exception {
        if (openApiWebMvcResource == null) {
            log.warn("OpenApiWebMvcResource 不可用（springdoc.api-docs.enabled=false）");
            return ResponseEntity.status(503).body("OpenAPI spec 导出未启用");
        }
        byte[] yaml = openApiWebMvcResource.openapiYaml(
                request, "/v3/api-docs", Locale.getDefault());
        log.debug("OpenAPI YAML spec 导出成功");
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/yaml"))
                .body(new String(yaml, StandardCharsets.UTF_8));
    }
}