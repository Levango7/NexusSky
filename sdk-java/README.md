# NexusSky Java SDK

NexusSky Java SDK 是 NexusSky 无人机智能飞控中间件的 Java 客户端 SDK，封装了无人机管理、遥测查询、飞行命令下发、航点任务上传、编队操作、飞行日志查询、集群调度（M10）与应急任务编排（M9）等核心 API，内部使用 JDK 11+ 内置 `HttpClient`，自动添加 `X-API-Key` 认证头。

## 安装

### Maven

首先在 `pom.xml` 中添加 JitPack 仓库：

```xml
<repositories>
    <repository>
        <id>jitpack.io</id>
        <url>https://jitpack.io</url>
    </repository>
</repositories>
```

然后添加依赖：

```xml
<dependency>
    <groupId>com.github.OriginNexusCore.NexusSky</groupId>
    <artifactId>nexussky-sdk-java</artifactId>
    <version>v1.0.3</version>
</dependency>
```

> **groupId 是 `com.github.OriginNexusCore.NexusSky`（三段点号），不是 `com.github.OriginNexusCore`。**
> 本仓是多模块工程，JitPack 对多模块仓库的坐标规则为
> `com.github.<用户>.<仓库>:<模块 artifactId>:<tag>`（依据 JitPack 官方文档
> "For a multi module project, the artifacts are published under
> `com.github.USER.REPO:MODULE:VERSION`"）。
> 写成两段（`com.github.OriginNexusCore:nexussky-sdk-java`）会解析失败。

### Gradle

在 `settings.gradle` 中添加 JitPack 仓库：

```groovy
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven { url 'https://jitpack.io' }
    }
}
```

然后添加依赖：

```groovy
implementation 'com.github.OriginNexusCore.NexusSky:nexussky-sdk-java:v1.0.3'
```

### 关于坐标与线上构建状态

- 本仓是多模块工程，根聚合模块 artifactId 为 `aerofleet-parent`（`packaging=pom`，不产出 jar），
  本 SDK 的实际模块 artifactId 为 `nexussky-sdk-java`（目录名 `sdk-java` —— **目录名与
  artifactId 不同**，JitPack 用的是 artifactId）。
- JitPack 对多模块仓库的坐标为 `com.github.<用户>.<仓库>:<模块 artifactId>:<tag>`，
  故写作 `com.github.OriginNexusCore.NexusSky:nexussky-sdk-java`。
- jitpack.io 为按需联网构建（tag `v1.0.2`/`v1.0.3` 已包含根目录 `jitpack.yml`，指定 JDK 17），
  但其线上构建结果无法在本仓库内验证。
- **版本兼容性说明**：
  - **`v1.0.4` 及以后**：产物字节码为 **Java 11**（major 55），与下方"环境要求"一致。
  - **`v1.0.2` / `v1.0.3`（已发布，有缺陷）**：这两个 tag 的 `sdk-java/pom.xml` 用
    `maven.compiler.source/target=11`，但根 pom 的 `maven.compiler.release=17` 会
    **压制** source/target，导致产物字节码实为 **Java 17**（major 61），与本 README
    声明的"Java 11+"**不符**。JDK 11 客户拉取这两个版本会遇 `UnsupportedClassVersionError`。
    **请改用 `v1.0.4`**，或走下方源码集成。
- 源码集成：仓库根目录执行 `mvn -pl sdk-java -am install`，
  然后依赖 `io.aerofleet:nexussky-sdk-java:0.1.0-SNAPSHOT`。

### 环境要求

**运行/集成**与**参与构建本 SDK**是两回事，要求不同：

| 场景 | JDK 要求 | 原因 |
|---|---|---|
| **使用本 SDK**（加依赖） | **Java 11+** | 产物字节码 major=55 |
| **构建本 SDK**（`mvn install`） | **Java 11+** | `release 11` 要求编译用 JDK ≥ 目标版本。实测：JDK 8 下报 `无效的目标发行版: 11` |

- 依赖：Jackson Databind 2.21.7（自动引入）

> **注**：JDK 8 无法构建本 SDK，因为 JDK 8 的 javac 不支持 `--release 11`。
> 这是编译器能力限制，非代码问题。若确有 JDK 8 客户，**不能只改 release 配置**——
> 本 SDK 使用 `java.net.http.HttpClient`（Java 11 转正的标准 API，
> 见 `NexusSkyClient.java:11`），降级需改写为 `HttpURLConnection` 等替代方案。

## 快速开始

### 1. 创建客户端

```java
import io.aerofleet.sdk.NexusSkyClient;

// 方式一：直接构造（默认强制 HTTPS）
NexusSkyClient client = new NexusSkyClient("https://cloud.example.com", "your-api-key");

// 方式二：Builder 模式
NexusSkyClient client = NexusSkyClient.builder()
        .baseUrl("https://cloud.example.com")
        .apiKey("your-api-key")
        .build();
```

### 2. 设备管理

```java
// 获取所有无人机列表
List<Map<String, Object>> drones = client.getDrones();

// 获取单个无人机详情
Map<String, Object> drone = client.getDrone(1);

// 获取遥测数据
Map<String, Object> telemetry = client.getTelemetry(1);
```

### 3. 任务上传

```java
import io.aerofleet.sdk.mission.MissionApi;
import io.aerofleet.sdk.mission.MissionApi.Waypoint;

// 通过 MissionApi 上传航点任务
MissionApi missions = client.missions();
List<Waypoint> waypoints = List.of(
        new Waypoint(39.9042, 116.4074, 50),
        new Waypoint(39.9050, 116.4080, 60),
        new Waypoint(39.9060, 116.4090, 40)
);
ApiResponse response = missions.upload(1, waypoints);
```

### 4. 飞行命令

```java
// 解锁无人机
client.sendCommand(1, "arm");

// 起飞（指定高度，单位：米）
client.sendCommand(1, "takeoff", 30);

// 返航
client.sendCommand(1, "rtl");

// 开始任务
client.sendCommand(1, "start_mission");
```

## Builder 模式

`NexusSkyClient` 支持 Builder 模式进行链式配置：

```java
NexusSkyClient client = NexusSkyClient.builder()
        .baseUrl("https://cloud.example.com")
        .apiKey("your-api-key")
        .allowInsecureHttp(false)  // 默认 false，强制 HTTPS
        .build();
```

| Builder 方法 | 说明 | 默认值 |
|---|---|---|
| `baseUrl(String)` | 后端服务基础地址 | 必填 |
| `apiKey(String)` | API 密钥，用于 `X-API-Key` 认证头 | 必填 |
| `allowInsecureHttp(boolean)` | 是否允许 HTTP（非 HTTPS） | `false` |

## 核心 API 参考

### NexusSkyClient

主入口类，提供直接 API 调用和 API 模块工厂方法。

#### 直接调用方法

| 方法 | 说明 | 返回类型 |
|---|---|---|
| `getDrones()` | 获取所有无人机列表 | `List<Map<String, Object>>` |
| `getDrone(int sysid)` | 获取单个无人机详情 | `Map<String, Object>` |
| `getTelemetry(int sysid)` | 获取无人机遥测数据 | `Map<String, Object>` |
| `sendCommand(int sysid, String command)` | 发送飞行命令 | `Map<String, Object>` |
| `sendCommand(int sysid, String command, double alt)` | 发送飞行命令（带高度参数） | `Map<String, Object>` |
| `getFormations()` | 获取所有编队列表 | `List<Map<String, Object>>` |
| `getFormation(int formationId)` | 查询单个编队状态 | `Map<String, Object>` |
| `createFormation(...)` | 创建编队 | `Map<String, Object>` |
| `commandFormation(int formationId, String type, double alt)` | 向编队下发命令 | `Map<String, Object>` |
| `transitionFormation(int formationId, String newShape, int steps)` | 队形平滑变换 | `Map<String, Object>` |
| `dissolveFormation(int formationId)` | 解散编队 | `Map<String, Object>` |

#### API 模块工厂方法

| 方法 | 返回类型 | 说明 |
|---|---|---|
| `drones()` | `DroneApi` | 无人机 API 模块 |
| `missions()` | `MissionApi` | 任务 API 模块 |
| `flightLogs()` | `FlightLogApi` | 飞行日志 API 模块 |
| `scheduling()` | `SchedulingApi` | 集群调度 API 模块（M10 多机协同作业） |
| `emergency()` | `EmergencyOrchApi` | 应急任务编排 API 模块（M9 应急组网指挥） |

### DroneApi

设备管理 API，通过 `client.drones()` 获取实例。

| 方法 | 说明 | 参数 |
|---|---|---|
| `list()` | 获取所有无人机列表 | - |
| `get(int sysid)` | 获取单个无人机详情 | `sysid`：无人机系统 ID |
| `telemetry(int sysid)` | 获取无人机遥测数据 | `sysid`：无人机系统 ID |
| `arm(int sysid)` | 解锁无人机 | `sysid`：无人机系统 ID |
| `takeoff(int sysid, double alt)` | 起飞命令 | `sysid`：无人机系统 ID，`alt`：目标高度（米） |
| `rtl(int sysid)` | 返航命令 | `sysid`：无人机系统 ID |
| `startMission(int sysid)` | 开始任务命令 | `sysid`：无人机系统 ID |

所有方法返回 `ApiResponse` 对象，可通过 `getDataAsMap()`、`getDataAsList()` 等方法获取数据。

### MissionApi

任务管理 API，通过 `client.missions()` 获取实例。

| 方法 | 说明 | 参数 |
|---|---|---|
| `upload(int sysid, List<Waypoint> waypoints)` | 上传航点任务 | `sysid`：无人机系统 ID，`waypoints`：航点列表 |
| `download(int sysid)` | 下载航点任务 | `sysid`：无人机系统 ID |
| `clear(int sysid)` | 清除航点任务 | `sysid`：无人机系统 ID |

#### Waypoint 类

`MissionApi.Waypoint` 是航点数据对象，包含纬度、经度、高度。

```java
Waypoint wp = new Waypoint(39.9042, 116.4074, 50);
```

| 字段 | 类型 | 有效范围 |
|---|---|---|
| `lat` | `double` | [-90, 90] |
| `lon` | `double` | [-180, 180] |
| `alt` | `double` | >= 0（单位：米） |

### FlightLogApi

飞行日志 API，通过 `client.flightLogs()` 获取实例。

| 方法 | 说明 | 参数 |
|---|---|---|
| `list()` | 查询飞行日志列表 | - |
| `get(String logId)` | 获取指定飞行日志详情 | `logId`：日志 ID |

### SchedulingApi

集群调度 API（M10 多机协同作业），通过 `client.scheduling()` 获取实例。
调度器按电池/负载/距离评分自动选机并跳过忙碌中的无人机；任务完成后归还无人机，
后续任务可回填到该机。

| 方法 | 说明 |
|---|---|
| `submit(Task task)` / `submit(taskId, taskType, priority, lat, lon, alt)` | 提交任务并自动分配 |
| `list()` | 查询全部任务分配结果 |
| `cancel(String taskId)` | 取消任务（移除记录） |
| `start(String taskId)` | 标记执行中 |
| `complete(String taskId)` | 标记完成（归还无人机） |
| `fail(String taskId)` | 标记执行失败（记录保留可查） |
| `retry(String taskId)` | 失败重试（重新评分，可能换机） |
| `checkConflict(ConflictSample, ConflictSample)` | 两机 4D 航迹冲突检测 |
| `scanConflicts()` | 机队冲突扫描（两两检测） |
| `reserve(AirspaceReservation)` | 提交 4D 空域预约（冲突时抛 409） |
| `reservations()` | 查询空域预约快照 |
| `releaseReservations(int sysid)` | 释放某机全部空域预约 |
| `status()` | 调度器状态摘要 |

#### Task 类

任务请求对象，字段约束与后端一致：

```java
import io.aerofleet.sdk.scheduling.SchedulingApi.Task;

ApiResponse resp = client.scheduling().submit(
        new Task("T-A", "SURVEY", 5, 45.467, -73.757, 20));
int sysid = resp.getDataAsMap().get("assignedSysid");  // 调度器选中的无人机
```

| 字段 | 类型 | 有效范围 |
|---|---|---|
| `taskId` | `String` | 1~64 字符 |
| `taskType` | `String` | `SURVEY` / `SPRAY` / `RELAY` / `RESCUE` |
| `priority` | `int` | 0~10（越高压越先） |
| `targetLat` | `double` | [-90, 90] |
| `targetLon` | `double` | [-180, 180] |
| `targetAlt` | `double` | 米 |

#### AirspaceReservation 类

4D 空域预约对象：

```java
import io.aerofleet.sdk.scheduling.SchedulingApi.AirspaceReservation;

long startMs = System.currentTimeMillis() + 60_000;   // epoch 毫秒
long endMs = startMs + 300_000;

try {
    client.scheduling().reserve(
            new AirspaceReservation(1, 45.0, -73.0, 100, startMs, endMs, 50));
} catch (SdkException e) {
    if (e.getStatusCode() == 409) {
        // 空域冲突：后端同时发布 ConflictAlert(AIRSPACE) 帧，
        // 异常消息含拒绝详情（conflictType/conflictSysid 等）
    }
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `sysid` | `int` | 无人机系统 ID |
| `lat` / `lon` | `double` | 区块中心坐标（度） |
| `alt` | `double` | 区块高度（米） |
| `startTime` / `endTime` | `double` | 预约时间窗（**epoch 毫秒**），`endTime` 必须 `>= startTime` |
| `radius` | `double` | 保护半径（米，`>= 0`） |

### EmergencyOrchApi

应急任务编排 API（M9 应急组网指挥），通过 `client.emergency()` 获取实例。
编排计划按五阶段推进：灾情测绘 → 覆盖规划 → 组网部署 → 持续服务 → 自愈。

| 方法 | 说明 |
|---|---|
| `start(scenarioType, centerLat, centerLon, radius, droneIds)` | 启动编排计划（自定义参数） |
| `abort(long planId)` | 中止编排计划 |
| `getPlan(long planId)` | 查询计划状态 |
| `progress(long planId)` | 查询五阶段进度 |
| `coverage(long planId)` | 查询覆盖信息 |
| `replan(long planId, String reason)` | 重规划（返回新 planId） |
| `adjustPriority(long planId, long taskId, int priority, String reason)` | 调整任务优先级（1=搜救最高 / 2=指挥 / 3=测绘 / 4=常规） |
| `priorityQueue(long planId)` | 查询优先级队列 |
| `scenarios()` | 查询场景预设列表 |
| `startScenario(type, centerLat, centerLon, radius, droneIds)` | 加载预设并启动（缺失参数用预设默认值） |

```java
// 自定义参数启动：场景 3（自定义）、灾区中心 45°N/73°W、半径 1000 米、两机参与
// 注意：中心坐标为 1E7 度口径（45° → 450000000）
ApiResponse started = client.emergency().start(3, 450000000, -730000000, 1000, List.of(1, 2));
int planId = ((Number) started.getDataAsMap().get("planId")).intValue();

ApiResponse progress = client.emergency().progress(planId);
List<?> phases = (List<?>) progress.getDataAsMap().get("phases");  // 五阶段状态列表
```

> 说明：`scenarioType` 取值 0=地震 / 1=泥石流 / 2=火灾 / 3=自定义；
> `centerLat`/`centerLon` 为 **1E7 度**（900000000 = 90°）；计划不存在时
> 各端点统一抛 `SdkException`（statusCode=404）。

### ApiResponse

通用 API 响应包装类，解析后端返回的 JSON 结构。

```json
{"status": "ok", "data": {...}}
```

| 方法 | 说明 | 返回类型 |
|---|---|---|
| `getStatus()` | 响应状态（"ok" 或 "error"） | `String` |
| `isOk()` | 判断是否成功 | `boolean` |
| `getData()` | 响应数据体 | `Object` |
| `getDataAsMap()` | 数据体作为 Map | `Map<String, Object>` |
| `getDataAsList()` | 数据体作为 List | `List<Object>` |
| `get(String key)` | 从数据体获取指定字段 | `Object` |
| `getString(String key)` | 获取字段并转为字符串 | `String` |
| `getInt(String key)` | 获取字段并转为整数 | `int` |

## 安全说明

SDK **默认强制 HTTPS**。如果 `baseUrl` 不是 `https://` 开头，构造时将抛出 `IllegalArgumentException`。

在本地开发或测试环境中，如需使用 HTTP，可通过 Builder 开启：

```java
NexusSkyClient client = NexusSkyClient.builder()
        .baseUrl("http://localhost:8080")
        .apiKey("your-api-key")
        .allowInsecureHttp(true)
        .build();
```

> **警告**：`allowInsecureHttp(true)` 仅应在可信的本地开发环境中使用，生产环境必须使用 HTTPS。

所有请求自动携带 `X-API-Key` 认证头，无需手动设置。

## 错误处理

SDK 通过 `SdkException`（继承 `RuntimeException`）封装所有 API 调用中可能出现的错误。

```java
import io.aerofleet.sdk.SdkException;

try {
    List<Map<String, Object>> drones = client.getDrones();
} catch (SdkException e) {
    System.err.println("错误: " + e.getMessage());
    System.err.println("HTTP 状态码: " + e.getStatusCode());
}
```

| `getStatusCode()` 返回值 | 说明 |
|---|---|
| `200-299` | 不会抛出异常 |
| `400` | 请求参数错误 |
| `401/403` | 认证失败（API Key 无效或权限不足） |
| `404` | 资源不存在（如 planId 不存在） |
| `409` | 空域预约冲突（`SchedulingApi.reserve`） |
| `>= 500` | 服务器内部错误 |
| `-1` | 非 HTTP 错误（网络中断、JSON 解析失败等） |

## 完整使用示例

```java
import io.aerofleet.sdk.NexusSkyClient;
import io.aerofleet.sdk.ApiResponse;
import io.aerofleet.sdk.SdkException;
import io.aerofleet.sdk.mission.MissionApi;
import io.aerofleet.sdk.mission.MissionApi.Waypoint;
import io.aerofleet.sdk.flightlog.FlightLogApi;

import java.util.List;
import java.util.Map;

public class NexusSkyExample {

    public static void main(String[] args) {
        // 1. 创建客户端
        NexusSkyClient client = NexusSkyClient.builder()
                .baseUrl("https://cloud.example.com")
                .apiKey("your-api-key")
                .build();

        try {
            // 2. 查询无人机列表
            List<Map<String, Object>> drones = client.getDrones();
            System.out.println("在线无人机数量: " + drones.size());

            // 3. 查询遥测数据
            Map<String, Object> telemetry = client.getTelemetry(1);
            System.out.println("遥测: " + telemetry);

            // 4. 上传航点任务
            MissionApi missions = client.missions();
            List<Waypoint> waypoints = List.of(
                    new Waypoint(39.9042, 116.4074, 50),
                    new Waypoint(39.9050, 116.4080, 60),
                    new Waypoint(39.9060, 116.4090, 40)
            );
            ApiResponse uploadResp = missions.upload(1, waypoints);
            System.out.println("任务上传: " + uploadResp.getStatus());

            // 5. 解锁并起飞
            client.sendCommand(1, "arm");
            client.sendCommand(1, "takeoff", 30);

            // 6. 开始执行任务
            client.sendCommand(1, "start_mission");

            // 7. 查询飞行日志
            FlightLogApi flightLogs = client.flightLogs();
            ApiResponse logList = flightLogs.list();
            System.out.println("飞行日志: " + logList.getDataAsList());

            // 8. 返航
            client.sendCommand(1, "rtl");

        } catch (SdkException e) {
            System.err.println("API 调用失败: " + e.getMessage());
            if (e.getStatusCode() != -1) {
                System.err.println("HTTP 状态码: " + e.getStatusCode());
            }
        }
    }
}
```