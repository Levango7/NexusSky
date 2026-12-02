package io.aerofleet.orch;

/**
 * 机队执行端口（M9 编排引擎 ↔ 宿主执行通道，PR3b-3）。
 * <p>
 * 背景：编排引擎是计划器——它决定「谁去哪里、挂什么载荷」，但<b>不得直接持有
 * 飞控命令通道</b>。宿主（cloud-backend）实现本端口，负责：
 * <ul>
 *   <li><b>仅空中机</b>：离线/未解锁/在地面的成员拒绝部署请求（返回 false）；</li>
 *   <li><b>逐机人工审批</b>（用户决策 1A）：位置变更进入审批队列，批准后由
 *       {@code ApprovedCommandDispatcher} 异步执行；逃生阀
 *       {@code require-approval=false} 时才直接下发；</li>
 *   <li><b>载荷配置仅记录</b>：{@link #recordPayload} 的 cell/relay/txPower
 *       不产生任何飞控命令（真链路是后续 PR）。</li>
 * </ul>
 * 引擎对本端口的返回值只做台账记录（accepted/requested 计数），不因单机拒绝而
 * 让整个阶段失败——拒绝/排队是正常控制面结果，不是编排异常。
 * <p>
 * 实现约定：
 * <ul>
 *   <li>可能在 HTTP 线程（startOrchestration 同步执行阶段 0–2）调用，必须快速返回；</li>
 *   <li>不得抛出受检异常；单机异常由实现自行隔离并返回 false；</li>
 *   <li>线程安全。</li>
 * </ul>
 */
public interface FleetCommandSink {

    /**
     * 请求把一架飞机部署到目标点（DO_REPOSITION）。
     *
     * @param droneId   目标飞机 ID
     * @param targetLat 目标纬度（度）
     * @param targetLon 目标经度（度）
     * @param targetAlt 目标相对高度（m）
     * @param missionRef 任务引用（如 {@code orch-plan:12}；用于审批申请单溯源，可空）
     * @return true=已受理（已下发或已进入审批队列）；false=拒绝（离线/未解锁/在地面/审批队列满）
     */
    boolean reposition(int droneId, double targetLat, double targetLon, double targetAlt,
                       String missionRef);

    /**
     * 记录基站/中继/发射功率配置。<b>仅台账记录，绝不产生飞控命令。</b>
     *
     * @param droneId   目标飞机 ID
     * @param cellType  基站类型（0=无, 1=LTE, 2=WiFi, 3=LoRa）
     * @param relayRole 中继角色（0=无, 1=mesh, 2=HAPS, 3=LEO）
     * @param txPower   发射功率（dBm）
     * @param missionRef 任务引用（可空）
     */
    void recordPayload(int droneId, int cellType, int relayRole, int txPower,
                       String missionRef);
}
