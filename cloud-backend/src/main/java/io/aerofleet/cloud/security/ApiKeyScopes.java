package io.aerofleet.cloud.security;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * API Key {@code scopes} 的能力限制（2026-12-20）。
 *
 * <p>在本次修复之前，scopes 只随 {@link ApiKeyContext} 透传，不参与授权。现在它的含义是
 * <b>在 role 允许之上的进一步限制</b>，不是能力放大器：
 * <ul>
 *   <li>{@code []}、空白或 {@code *}：不附加限制（兼容历史 key，仍然受 role + 租户/设备可见性约束）；</li>
 *   <li>{@code read}：GET/HEAD/OPTIONS；{@code write}：非只读 HTTP 方法；</li>
 *   <li>{@code drone:read} / {@code drones:read}：GET 且路径以 /api/v1/drones 或 /api/v1/devices 开头；</li>
 *   <li>{@code drone:write} / {@code drones:write}：非只读且路径同上；</li>
 *   <li>{@code mission:write}：非只读且路径是 /api/v1/drones/.../mission；</li>
 *   <li>{@code ingest}：允许的四条摄取腿路径（与 {@code DeviceIngestKeyBootstrapRunner} 文档一致）。</li>
 * </ul>
 * 出现未知 scope（例如历史 free-form 值）时整把 key 拒绝，避免"写了个看起来能用的 scope
 * 其实什么都能做"的假能力。新 key 由 {@code ApiKeyController} 在签发时拒绝未知 scope。
 */
public final class ApiKeyScopes {

    private static final Set<String> KNOWN = Set.of(
            "*", "ingest", "read", "write",
            "drone:read", "drones:read", "drone:write", "drones:write", "mission:write");

    private static final Set<String> INGEST_PATHS = Set.of(
            "/api/v1/edge/results",
            "/api/v1/lora/alarm",
            "/api/v1/offline-alarm/batch-upload",
            "/api/v1/offline-alarm/flush",
            "/api/v1/alarms/events");

    private ApiKeyScopes() {
    }

    public static boolean isKnown(String scope) {
        return scope != null && KNOWN.contains(scope.trim().toLowerCase(Locale.ROOT));
    }

    /** 解析 List.toString() 或 JSON 数组风格的 scope 字符串（去括号/引号/空白）。 */
    public static Set<String> parse(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null) {
            return out;
        }
        String s = raw.trim();
        if (s.isEmpty() || s.equals("[]")) {
            return out;
        }
        for (String part : s.replace("[", "").replace("]", "").split(",")) {
            String token = part.trim().replace("\"", "").replace("'", "")
                    .trim().toLowerCase(Locale.ROOT);
            if (!token.isEmpty()) {
                out.add(token);
            }
        }
        return out;
    }

    /**
     * 当前 scope 是否允许此请求。rawScopes 为空/[]/{*} 时为 role-only 旧语义，返回 true。
     */
    public static boolean allows(String rawScopes, String method, String path) {
        Set<String> tokens = parse(rawScopes);
        if (tokens.isEmpty() || tokens.contains("*")) {
            return true;
        }
        for (String token : tokens) {
            if (!KNOWN.contains(token)) {
                return false; // fail-closed：任一未知 scope 都表明这个 token 列表不可理解
            }
        }

        String m = method == null ? "" : method.toUpperCase(Locale.ROOT);
        boolean read = m.equals("GET") || m.equals("HEAD") || m.equals("OPTIONS");
        String p = normalizePath(path);
        for (String token : tokens) {
            switch (token) {
                case "read" -> {
                    if (read) return true;
                }
                case "write" -> {
                    if (!read) return true;
                }
                case "drone:read", "drones:read" -> {
                    if (read && (p.startsWith("/api/v1/drones") || p.startsWith("/api/v1/devices"))) return true;
                }
                case "drone:write", "drones:write" -> {
                    if (!read && (p.startsWith("/api/v1/drones") || p.startsWith("/api/v1/devices"))) return true;
                }
                case "mission:write" -> {
                    if (!read && p.startsWith("/api/v1/drones/") && p.contains("/mission")) return true;
                }
                case "ingest" -> {
                    if (m.equals("POST") && INGEST_PATHS.contains(p)) return true;
                }
                default -> {
                    // 已在上面校验未知 token；不可达。
                }
            }
        }
        return false;
    }

    private static String normalizePath(String path) {
        if (path == null) return "";
        String p = path;
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p.toLowerCase(Locale.ROOT);
    }
}
