package io.aerofleet.cloud.edge;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.security.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;

import static io.aerofleet.cloud.api.exception.ApiExceptionHandler.BadRequestException;

/** M12 边缘协同 REST API */
@RestController
@RequestMapping("/api/v1/edge")
@RequireRole(Role.OBSERVER)
public class EdgeCoordinationController {
    private final EdgeCoordinationService service;

    @Autowired(required = false)
    private DeviceRegistry deviceRegistry;

    public EdgeCoordinationController(EdgeCoordinationService service) { this.service = service; }

    @PostMapping("/results")
    @RequireRole(Role.OPERATOR)
    public Map<String, Object> submitResult(@RequestBody Map<String, Object> body) {
        Object sysidRaw = body.get("sysid");
        if (!(sysidRaw instanceof Number sysidNum)) {
            throw new BadRequestException("field 'sysid' is required and must be numeric");
        }
        int sysid = sysidNum.intValue();
        requireVisible(sysid);
        service.submitResult(sysid, asText(body.get("taskId")), asText(body.get("type")), body);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "OK");
        return resp;
    }

    @GetMapping("/tasks")
    public Map<Integer, List<Map<String, Object>>> allTasks() {
        Map<Integer, List<Map<String, Object>>> all = service.getAllResults();
        if (TenantContext.isGlobalScope()) {
            return all;
        }
        Map<Integer, List<Map<String, Object>>> visible = new LinkedHashMap<>();
        for (Map.Entry<Integer, List<Map<String, Object>>> e : all.entrySet()) {
            if (isVisibleToCurrentScope(e.getKey())) {
                visible.put(e.getKey(), e.getValue());
            }
        }
        return visible;
    }

    @GetMapping("/fusion/{sysid}")
    public List<Map<String, Object>> fusionData(@PathVariable int sysid) {
        requireVisible(sysid);
        return service.getResults(sysid);
    }

    /**
     * edge results 是按键 sysid 存的内存表，服务本身没有租户维度。请求层以设备注册表的
     * 租户可见性为唯一真值：租户只能读写自己可见设备的边缘结果；全局管理员保持原样。
     */
    private boolean isVisibleToCurrentScope(int sysid) {
        if (TenantContext.isGlobalScope()) {
            return true;
        }
        return deviceRegistry != null && deviceRegistry.get(sysid) != null;
    }

    private void requireVisible(int sysid) {
        if (!isVisibleToCurrentScope(sysid)) {
            throw new NotFoundException("unknown drone sysid " + sysid);
        }
    }

    /** 宽容字符串转换：缺失返回 null（服务层容忍），非字符串类型取其文本形式而非抛 500。 */
    private static String asText(Object v) {
        return v == null ? null : String.valueOf(v);
    }
}
