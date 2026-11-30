package io.aerofleet.sdk.scheduling;

import io.aerofleet.sdk.ApiResponse;
import io.aerofleet.sdk.NexusSkyClient;
import io.aerofleet.sdk.SdkException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 集群调度 API 封装（M10 多机协同作业），提供任务提交、生命周期推进、
 * 冲突检测与 4D 空域预约等操作。
 * <p>
 * 通过 {@link NexusSkyClient#scheduling()} 获取实例。
 * <p>
 * 调度器按电池/负载/距离等评分自动选机，并跳过忙碌中的无人机；
 * 任务完成后归还无人机，后续任务可回填到该机。
 */
public class SchedulingApi {

    private final NexusSkyClient client;

    /**
     * 构造 SchedulingApi 实例。
     *
     * @param client NexusSky 客户端
     */
    public SchedulingApi(NexusSkyClient client) {
        this.client = client;
    }

    /**
     * 提交任务并触发自动分配（按评分选机 + 跳过忙碌机 + 幂等）。
     *
     * @param task 任务请求
     * @return 分配结果（taskId/assignedSysid/score/reason/success）
     * @throws SdkException 如果请求失败
     */
    public ApiResponse submit(Task task) throws SdkException {
        if (task == null) {
            throw new SdkException("task must not be null");
        }
        return client.post("/scheduling/tasks", task.toMap());
    }

    /**
     * 提交任务的便捷方法。
     *
     * @param taskId     任务 ID（1~64 字符）
     * @param taskType   任务类型：SURVEY / SPRAY / RELAY / RESCUE
     * @param priority   优先级 0~10（越高压越先）
     * @param targetLat  目标纬度 [-90, 90]
     * @param targetLon  目标经度 [-180, 180]
     * @param targetAlt  目标高度（米）
     * @return 分配结果
     * @throws SdkException 如果请求失败
     */
    public ApiResponse submit(String taskId, String taskType, int priority,
                              double targetLat, double targetLon, double targetAlt)
            throws SdkException {
        return submit(new Task(taskId, taskType, priority, targetLat, targetLon, targetAlt));
    }

    /**
     * 查询全部任务分配结果。
     *
     * @return 以 taskId 为键的分配结果映射
     * @throws SdkException 如果请求失败
     */
    public ApiResponse list() throws SdkException {
        return client.get("/scheduling/tasks");
    }

    /**
     * 取消任务（移除记录并发布 ABORTED 状态帧）。
     *
     * @param taskId 任务 ID
     * @return 取消结果
     * @throws SdkException 如果请求失败
     */
    public ApiResponse cancel(String taskId) throws SdkException {
        return client.delete("/scheduling/tasks/" + encodeSegment(taskId));
    }

    /**
     * 显式启动任务（标记执行中并发布 IN_PROGRESS 状态帧）。
     *
     * @param taskId 任务 ID
     * @return 启动结果
     * @throws SdkException 如果请求失败
     */
    public ApiResponse start(String taskId) throws SdkException {
        return client.post("/scheduling/tasks/" + encodeSegment(taskId) + "/start", null);
    }

    /**
     * 标记任务完成（归还无人机负载并发布 COMPLETED 状态帧）。
     *
     * @param taskId 任务 ID
     * @return 完成结果
     * @throws SdkException 如果请求失败
     */
    public ApiResponse complete(String taskId) throws SdkException {
        return client.post("/scheduling/tasks/" + encodeSegment(taskId) + "/complete", null);
    }

    /**
     * 标记任务执行失败（归还无人机负载并发布 FAILED 状态帧，记录保留可查）。
     *
     * @param taskId 任务 ID
     * @return 失败标记结果
     * @throws SdkException 如果请求失败
     */
    public ApiResponse fail(String taskId) throws SdkException {
        return client.post("/scheduling/tasks/" + encodeSegment(taskId) + "/fail", null);
    }

    /**
     * 失败重试：用原请求重新评分分配（可能换机）。
     *
     * @param taskId 任务 ID
     * @return 重试结果（含新分配的 sysid）
     * @throws SdkException 如果请求失败
     */
    public ApiResponse retry(String taskId) throws SdkException {
        return client.post("/scheduling/tasks/" + encodeSegment(taskId) + "/retry", null);
    }

    /**
     * 两机 4D 航迹冲突检测。
     *
     * @param first  第一架无人机的当前状态
     * @param second 第二架无人机的当前状态
     * @return 冲突检测结果（距离/到冲突时间/类型）
     * @throws SdkException 如果请求失败
     */
    public ApiResponse checkConflict(ConflictSample first, ConflictSample second)
            throws SdkException {
        if (first == null || second == null) {
            throw new SdkException("both conflict samples must not be null");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("lat1", first.getLat());
        body.put("lon1", first.getLon());
        body.put("alt1", first.getAlt());
        body.put("v1", first.getVelocity());
        body.put("h1", first.getHeading());
        body.put("lat2", second.getLat());
        body.put("lon2", second.getLon());
        body.put("alt2", second.getAlt());
        body.put("v2", second.getVelocity());
        body.put("h2", second.getHeading());
        return client.post("/scheduling/conflicts/check", body);
    }

    /**
     * 机队冲突扫描：对在线无人机两两检测并发布 ConflictAlert 帧。
     *
     * @return 冲突数量与冲突对列表
     * @throws SdkException 如果请求失败
     */
    public ApiResponse scanConflicts() throws SdkException {
        return client.post("/scheduling/conflicts/scan", null);
    }

    /**
     * 提交 4D 空域预约（时间-空间区块）。
     * <p>
     * 时间窗为 <b>epoch 毫秒</b>（与后端 Reservation4D 一致；相对秒会使重启后
     * 语义断裂，后端已明确升级为绝对毫秒）。
     * <p>
     * 冲突时后端返回 409，SDK 抛出 {@link SdkException}（statusCode=409，
     * 消息含后端拒绝详情）。
     *
     * @param reservation 预约参数
     * @return 预约结果（status=reserved 或拒绝详情）
     * @throws SdkException 如果请求失败或空域冲突（409）
     */
    public ApiResponse reserve(AirspaceReservation reservation) throws SdkException {
        if (reservation == null) {
            throw new SdkException("reservation must not be null");
        }
        return client.post("/scheduling/reservations", reservation.toMap());
    }

    /**
     * 查询当前 4D 空域预约快照。
     *
     * @return 预约数量与预约列表
     * @throws SdkException 如果请求失败
     */
    public ApiResponse reservations() throws SdkException {
        return client.get("/scheduling/reservations");
    }

    /**
     * 释放某无人机的全部空域预约。
     *
     * @param sysid 无人机系统 ID
     * @return 释放结果（released 数量）
     * @throws SdkException 如果请求失败
     */
    public ApiResponse releaseReservations(int sysid) throws SdkException {
        return client.delete("/scheduling/reservations/" + sysid);
    }

    /**
     * 查询调度器状态摘要。
     *
     * @return 任务总数与状态
     * @throws SdkException 如果请求失败
     */
    public ApiResponse status() throws SdkException {
        return client.get("/scheduling/status");
    }

    /**
     * 任务 ID 作为路径段时做百分号编码，防止含 {@code /}、空格等字符改变路由
     * 或被 URI.create 拒绝。
     */
    private static String encodeSegment(String taskId) {
        if (taskId == null || taskId.isEmpty()) {
            throw new SdkException("taskId must not be null or empty");
        }
        return URLEncoder.encode(taskId, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * 任务请求对象。字段约束与后端 DTO 一致。
     */
    public static class Task {
        private final String taskId;
        private final String taskType;
        private final int priority;
        private final double targetLat;
        private final double targetLon;
        private final double targetAlt;

        /**
         * 构造任务请求。
         *
         * @param taskId    任务 ID，长度 1~64
         * @param taskType  任务类型：SURVEY / SPRAY / RELAY / RESCUE
         * @param priority  优先级 0~10
         * @param targetLat 目标纬度 [-90, 90]
         * @param targetLon 目标经度 [-180, 180]
         * @param targetAlt 目标高度（米）
         * @throws IllegalArgumentException 如果字段超出后端约束
         */
        public Task(String taskId, String taskType, int priority,
                    double targetLat, double targetLon, double targetAlt) {
            if (taskId == null || taskId.trim().isEmpty() || taskId.length() > 64) {
                throw new IllegalArgumentException("taskId must be 1~64 non-blank chars, got: " + taskId);
            }
            if (!"SURVEY".equals(taskType) && !"SPRAY".equals(taskType)
                    && !"RELAY".equals(taskType) && !"RESCUE".equals(taskType)) {
                throw new IllegalArgumentException(
                        "taskType must be SURVEY/SPRAY/RELAY/RESCUE, got: " + taskType);
            }
            if (priority < 0 || priority > 10) {
                throw new IllegalArgumentException("priority must be in [0, 10], got: " + priority);
            }
            if (targetLat < -90 || targetLat > 90) {
                throw new IllegalArgumentException("targetLat must be in [-90, 90], got: " + targetLat);
            }
            if (targetLon < -180 || targetLon > 180) {
                throw new IllegalArgumentException("targetLon must be in [-180, 180], got: " + targetLon);
            }
            this.taskId = taskId;
            this.taskType = taskType;
            this.priority = priority;
            this.targetLat = targetLat;
            this.targetLon = targetLon;
            this.targetAlt = targetAlt;
        }

        private Map<String, Object> toMap() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("taskId", taskId);
            body.put("taskType", taskType);
            body.put("priority", priority);
            body.put("targetLat", targetLat);
            body.put("targetLon", targetLon);
            body.put("targetAlt", targetAlt);
            return body;
        }

        public String getTaskId() {
            return taskId;
        }

        public String getTaskType() {
            return taskType;
        }

        public int getPriority() {
            return priority;
        }

        public double getTargetLat() {
            return targetLat;
        }

        public double getTargetLon() {
            return targetLon;
        }

        public double getTargetAlt() {
            return targetAlt;
        }
    }

    /**
     * 冲突检测样本：一架无人机的当前运动状态。
     */
    public static class ConflictSample {
        private final double lat;
        private final double lon;
        private final double alt;
        private final double velocity;
        private final double heading;

        /**
         * 构造冲突检测样本。
         *
         * @param lat      纬度
         * @param lon      经度
         * @param alt      高度（米）
         * @param velocity 地速（米/秒）
         * @param heading  航向（度）
         */
        public ConflictSample(double lat, double lon, double alt, double velocity, double heading) {
            this.lat = lat;
            this.lon = lon;
            this.alt = alt;
            this.velocity = velocity;
            this.heading = heading;
        }

        public double getLat() {
            return lat;
        }

        public double getLon() {
            return lon;
        }

        public double getAlt() {
            return alt;
        }

        public double getVelocity() {
            return velocity;
        }

        public double getHeading() {
            return heading;
        }
    }

    /**
     * 4D 空域预约对象（时间-空间区块）。
     */
    public static class AirspaceReservation {
        private final int sysid;
        private final double lat;
        private final double lon;
        private final double alt;
        private final double startTime;
        private final double endTime;
        private final double radius;

        /**
         * 构造空域预约。
         *
         * @param sysid     无人机系统 ID
         * @param lat       区块中心纬度（度）
         * @param lon       区块中心经度（度）
         * @param alt       区块高度（米）
         * @param startTime 预约开始时间（<b>epoch 毫秒</b>）
         * @param endTime   预约结束时间（<b>epoch 毫秒</b>，必须 >= startTime）
         * @param radius    保护半径（米，必须 >= 0）
         */
        public AirspaceReservation(int sysid, double lat, double lon, double alt,
                                   double startTime, double endTime, double radius) {
            if (endTime < startTime) {
                throw new IllegalArgumentException(
                        "endTime must be >= startTime (epoch millis), got: "
                                + startTime + " ~ " + endTime);
            }
            if (radius < 0) {
                throw new IllegalArgumentException("radius must be non-negative, got: " + radius);
            }
            this.sysid = sysid;
            this.lat = lat;
            this.lon = lon;
            this.alt = alt;
            this.startTime = startTime;
            this.endTime = endTime;
            this.radius = radius;
        }

        private Map<String, Object> toMap() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("sysid", sysid);
            body.put("lat", lat);
            body.put("lon", lon);
            body.put("alt", alt);
            body.put("startTime", startTime);
            body.put("endTime", endTime);
            body.put("radius", radius);
            return body;
        }

        public int getSysid() {
            return sysid;
        }

        public double getLat() {
            return lat;
        }

        public double getLon() {
            return lon;
        }

        public double getAlt() {
            return alt;
        }

        public double getStartTime() {
            return startTime;
        }

        public double getEndTime() {
            return endTime;
        }

        public double getRadius() {
            return radius;
        }
    }
}
