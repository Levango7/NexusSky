package io.aerofleet.sdk.emergency;

import io.aerofleet.sdk.ApiResponse;
import io.aerofleet.sdk.NexusSkyClient;
import io.aerofleet.sdk.SdkException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 应急任务编排 API 封装（M9 应急组网指挥），提供编排计划启动、中止、
 * 进度/覆盖查询、重规划、优先级调整与场景预设等操作。
 * <p>
 * 通过 {@link NexusSkyClient#emergency()} 获取实例。
 * <p>
 * 编排计划按五阶段推进：灾情测绘 → 覆盖规划 → 组网部署 → 持续服务 → 自愈。
 */
public class EmergencyOrchApi {

    private final NexusSkyClient client;

    /**
     * 构造 EmergencyOrchApi 实例。
     *
     * @param client NexusSky 客户端
     */
    public EmergencyOrchApi(NexusSkyClient client) {
        this.client = client;
    }

    /**
     * 启动编排计划（自定义参数模式，需提供全部参数）。
     *
     * @param scenarioType 场景类型：0=地震 / 1=泥石流 / 2=火灾 / 3=自定义
     * @param centerLat    灾区中心纬度（<b>1E7 度</b>，如 45° → 450000000）
     * @param centerLon    灾区中心经度（<b>1E7 度</b>，如 -73° → -730000000）
     * @param radius       覆盖半径（米）
     * @param droneIds     参与无人机 sysid 列表
     * @return 启动结果（planId/status）
     * @throws SdkException 如果请求失败
     */
    public ApiResponse start(int scenarioType, int centerLat, int centerLon,
                             int radius, List<Integer> droneIds) throws SdkException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scenarioType", scenarioType);
        body.put("centerLat", centerLat);
        body.put("centerLon", centerLon);
        body.put("radius", radius);
        body.put("droneIds", droneIds);
        return client.post("/emergency/orch/start", body);
    }

    /**
     * 中止编排计划。
     *
     * @param planId 计划 ID
     * @return 中止结果；计划不存在时抛 404
     * @throws SdkException 如果请求失败或计划不存在（404）
     */
    public ApiResponse abort(long planId) throws SdkException {
        return client.post("/emergency/orch/" + planId + "/abort", null);
    }

    /**
     * 查询编排计划状态。
     *
     * @param planId 计划 ID
     * @return 计划状态；计划不存在时抛 404
     * @throws SdkException 如果请求失败或计划不存在（404）
     */
    public ApiResponse getPlan(long planId) throws SdkException {
        return client.get("/emergency/orch/" + planId);
    }

    /**
     * 查询阶段进度。
     *
     * @param planId 计划 ID
     * @return 五阶段进度；计划不存在时抛 404
     * @throws SdkException 如果请求失败或计划不存在（404）
     */
    public ApiResponse progress(long planId) throws SdkException {
        return client.get("/emergency/orch/" + planId + "/progress");
    }

    /**
     * 查询覆盖信息。
     *
     * @param planId 计划 ID
     * @return 覆盖统计；计划不存在时抛 404
     * @throws SdkException 如果请求失败或计划不存在（404）
     */
    public ApiResponse coverage(long planId) throws SdkException {
        return client.get("/emergency/orch/" + planId + "/coverage");
    }

    /**
     * 重规划：基于原计划生成新计划。
     *
     * @param planId 原计划 ID
     * @param reason 重规划原因
     * @return 新计划 ID；原计划不存在时抛 404
     * @throws SdkException 如果请求失败或计划不存在（404）
     */
    public ApiResponse replan(long planId, String reason) throws SdkException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reason", reason);
        return client.post("/emergency/orch/" + planId + "/replan", body);
    }

    /**
     * 调整计划内任务优先级。
     * <p>
     * 优先级口径（与后端 priorityQueueName 一致）：1=搜救（最高）/ 2=指挥 /
     * 3=测绘 / 4=常规。提升到更高优先级时后端会抢占一个低优先级任务。
     *
     * @param planId   计划 ID
     * @param taskId   任务 ID
     * @param priority 新优先级：1~4（1 最高）
     * @param reason   调整原因
     * @return 调整结果（taskId/oldPriority/newPriority/preemptedTaskId）；计划不存在时抛 404
     * @throws SdkException 如果优先级越界、请求失败或计划不存在（404）
     */
    public ApiResponse adjustPriority(long planId, long taskId, int priority, String reason)
            throws SdkException {
        if (priority < 1 || priority > 4) {
            throw new SdkException("priority must be in [1, 4] (1=search-rescue highest), got: "
                    + priority);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("taskId", taskId);
        body.put("priority", priority);
        body.put("reason", reason);
        return client.post("/emergency/orch/" + planId + "/priority", body);
    }

    /**
     * 查询优先级队列。
     *
     * @param planId 计划 ID
     * @return 优先级队列；计划不存在时抛 404
     * @throws SdkException 如果请求失败或计划不存在（404）
     */
    public ApiResponse priorityQueue(long planId) throws SdkException {
        return client.get("/emergency/orch/" + planId + "/priority/queue");
    }

    /**
     * 查询场景预设列表。
     *
     * @return 场景预设（type/名称/默认参数）
     * @throws SdkException 如果请求失败
     */
    public ApiResponse scenarios() throws SdkException {
        return client.get("/emergency/scenarios");
    }

    /**
     * 加载预设场景并启动（缺失参数用预设默认值填充）。
     *
     * @param type      场景类型：0=地震 / 1=泥石流 / 2=火灾 / 3=自定义
     * @param centerLat 灾区中心纬度（<b>1E7 度</b>）
     * @param centerLon 灾区中心经度（<b>1E7 度</b>）
     * @param radius    覆盖半径（米，0 表示用预设值）
     * @param droneIds  参与无人机 sysid 列表
     * @return 启动结果；场景类型不存在时抛 404
     * @throws SdkException 如果请求失败或场景不存在（404）
     */
    public ApiResponse startScenario(int type, int centerLat, int centerLon,
                                     int radius, List<Integer> droneIds) throws SdkException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("centerLat", centerLat);
        body.put("centerLon", centerLon);
        body.put("radius", radius);
        body.put("droneIds", droneIds);
        return client.post("/emergency/scenarios/" + type + "/start", body);
    }
}
