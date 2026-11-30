package io.aerofleet.sdk.scheduling;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.aerofleet.sdk.ApiResponse;
import io.aerofleet.sdk.NexusSkyClient;
import io.aerofleet.sdk.SdkException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SchedulingApi 单元测试，使用 JDK 内置 HttpServer 作为 stub。
 * <p>
 * 覆盖 M10 调度 REST 契约：任务提交/列表/取消/生命周期、冲突检测、
 * 4D 空域预约与 409 冲突错误路径。
 */
class SchedulingApiTest {

    private HttpServer server;
    private SchedulingApi schedulingApi;
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastRawPath = new AtomicReference<>();
    private final AtomicReference<String> lastApiKey = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();

        server.createContext("/api/v1", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                lastMethod.set(exchange.getRequestMethod());
                lastPath.set(exchange.getRequestURI().getPath());
                lastRawPath.set(exchange.getRequestURI().getRawPath());
                lastApiKey.set(exchange.getRequestHeaders().getFirst("X-API-Key"));
                byte[] reqBody = exchange.getRequestBody().readAllBytes();
                lastBody.set(reqBody.length > 0 ? new String(reqBody, StandardCharsets.UTF_8) : null);

                String path = exchange.getRequestURI().getPath();
                String response;
                if (path.equals("/api/v1/scheduling/tasks")) {
                    response = "{\"taskId\":\"T-A\",\"assignedSysid\":1,\"score\":75.0,"
                            + "\"reason\":\"best battery\",\"success\":true}";
                } else if (path.equals("/api/v1/scheduling/tasks/T-A/start")) {
                    response = "{\"taskId\":\"T-A\",\"started\":true}";
                } else if (path.equals("/api/v1/scheduling/tasks/T-A/complete")) {
                    response = "{\"taskId\":\"T-A\",\"completed\":true}";
                } else if (path.equals("/api/v1/scheduling/tasks/T-A/fail")) {
                    response = "{\"taskId\":\"T-A\",\"failed\":true}";
                } else if (path.equals("/api/v1/scheduling/tasks/T-A/retry")) {
                    response = "{\"taskId\":\"T-A\",\"retried\":true,\"sysid\":2}";
                } else if (path.equals("/api/v1/scheduling/conflicts/check")) {
                    response = "{\"horizontalDistance\":120.5,\"timeToConflict\":8.0,\"type\":\"COLLISION\"}";
                } else if (path.equals("/api/v1/scheduling/conflicts/scan")) {
                    response = "{\"conflictCount\":0,\"conflicts\":[]}";
                } else if (path.equals("/api/v1/scheduling/reservations/1")) {
                    response = "{\"sysid\":1,\"released\":2}";
                } else if (path.equals("/api/v1/scheduling/reservations")) {
                    response = "{\"count\":1,\"reservations\":[{\"sysid\":1,\"lat\":45.0}]}";
                } else if (path.equals("/api/v1/scheduling/status")) {
                    response = "{\"totalTasks\":2,\"status\":\"ACTIVE\"}";
                } else {
                    response = "{}";
                }

                byte[] respBytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, respBytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(respBytes);
                }
            }
        });

        server.start();
        NexusSkyClient client = NexusSkyClient.builder()
                .baseUrl("http://127.0.0.1:" + port)
                .apiKey("test-key")
                .allowInsecureHttp(true)
                .build();
        schedulingApi = client.scheduling();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void testSubmit() throws SdkException {
        ApiResponse resp = schedulingApi.submit(
                "T-A", "SURVEY", 5, 45.467, -73.757, 20);
        assertNotNull(resp);
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/scheduling/tasks", lastPath.get());
        assertNotNull(lastBody.get());
        assertTrue(lastBody.get().contains("\"taskId\":\"T-A\""));
        assertTrue(lastBody.get().contains("\"taskType\":\"SURVEY\""));
        assertTrue(lastBody.get().contains("\"priority\":5"));
        assertTrue(lastBody.get().contains("\"targetLat\":45.467"));
        Map<String, Object> data = resp.getDataAsMap();
        assertNotNull(data);
        assertEquals(1, ((Number) data.get("assignedSysid")).intValue());
    }

    @Test
    void testSubmitRejectsInvalidTaskType() {
        assertThrows(IllegalArgumentException.class, () ->
                schedulingApi.submit("T-A", "COMBAT", 5, 45.0, -73.0, 20));
    }

    @Test
    void testSubmitRejectsOutOfRangePriority() {
        assertThrows(IllegalArgumentException.class, () ->
                schedulingApi.submit("T-A", "SURVEY", 11, 45.0, -73.0, 20));
    }

    @Test
    void testSubmitRejectsOutOfRangeLat() {
        assertThrows(IllegalArgumentException.class, () ->
                schedulingApi.submit("T-A", "SURVEY", 5, 91.0, -73.0, 20));
    }

    @Test
    void testSubmitRejectsBlankTaskId() {
        assertThrows(IllegalArgumentException.class, () ->
                schedulingApi.submit("   ", "SURVEY", 5, 45.0, -73.0, 20));
    }

    @Test
    void testSubmitRejectsNullTask() {
        assertThrows(SdkException.class, () -> schedulingApi.submit((SchedulingApi.Task) null));
    }

    @Test
    void testList() throws SdkException {
        ApiResponse resp = schedulingApi.list();
        assertTrue(resp.isOk());
        assertEquals("GET", lastMethod.get());
        assertEquals("/api/v1/scheduling/tasks", lastPath.get());
    }

    @Test
    void testCancel() throws SdkException {
        ApiResponse resp = schedulingApi.cancel("T-A");
        assertTrue(resp.isOk());
        assertEquals("DELETE", lastMethod.get());
        assertEquals("/api/v1/scheduling/tasks/T-A", lastPath.get());
    }

    @Test
    void testStartLifecycle() throws SdkException {
        ApiResponse resp = schedulingApi.start("T-A");
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/scheduling/tasks/T-A/start", lastPath.get());
    }

    @Test
    void testCompleteLifecycle() throws SdkException {
        ApiResponse resp = schedulingApi.complete("T-A");
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/scheduling/tasks/T-A/complete", lastPath.get());
    }

    @Test
    void testFailLifecycle() throws SdkException {
        ApiResponse resp = schedulingApi.fail("T-A");
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/scheduling/tasks/T-A/fail", lastPath.get());
    }

    @Test
    void testRetryLifecycle() throws SdkException {
        ApiResponse resp = schedulingApi.retry("T-A");
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/scheduling/tasks/T-A/retry", lastPath.get());
        assertEquals(2, ((Number) resp.getDataAsMap().get("sysid")).intValue());
    }

    @Test
    void testCheckConflict() throws SdkException {
        ApiResponse resp = schedulingApi.checkConflict(
                new SchedulingApi.ConflictSample(45.0, -73.0, 100, 15, 90),
                new SchedulingApi.ConflictSample(45.001, -73.001, 100, 12, 270));
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/scheduling/conflicts/check", lastPath.get());
        String body = lastBody.get();
        assertNotNull(body);
        assertTrue(body.contains("\"lat1\":45.0"));
        assertTrue(body.contains("\"h1\":90.0"));
        assertTrue(body.contains("\"lat2\":45.001"));
        assertTrue(body.contains("\"v2\":12.0"));
    }

    @Test
    void testScanConflicts() throws SdkException {
        ApiResponse resp = schedulingApi.scanConflicts();
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/scheduling/conflicts/scan", lastPath.get());
        assertEquals(0, ((Number) resp.getDataAsMap().get("conflictCount")).intValue());
    }

    @Test
    void testReserve() throws SdkException {
        long startMs = System.currentTimeMillis() + 60_000;
        long endMs = startMs + 300_000;
        ApiResponse resp = schedulingApi.reserve(
                new SchedulingApi.AirspaceReservation(1, 45.0, -73.0, 100, startMs, endMs, 50));
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/scheduling/reservations", lastPath.get());
        String body = lastBody.get();
        assertNotNull(body);
        assertTrue(body.contains("\"sysid\":1"));
        // epoch 毫秒口径：JSON 数字可能是 1760000000000（整数）或 1.76E12（科学计数），
        // 故只钉键存在与相对大小，不钉字面格式。
        assertTrue(body.contains("\"startTime\":"));
        assertTrue(body.contains("\"endTime\":"));
        assertTrue(body.contains("\"radius\":50.0"));
        assertTrue(startMs < endMs);
    }

    @Test
    void testReserveRejectsInvalidWindow() {
        assertThrows(IllegalArgumentException.class, () ->
                schedulingApi.reserve(
                        new SchedulingApi.AirspaceReservation(1, 45.0, -73.0, 100, 1300, 1000, 50)));
    }

    @Test
    void testReserveAllowsZeroLengthWindow() throws SdkException {
        long now = System.currentTimeMillis();
        schedulingApi.reserve(
                new SchedulingApi.AirspaceReservation(1, 45.0, -73.0, 100, now, now, 50));
        assertEquals("/api/v1/scheduling/reservations", lastPath.get());
    }

    @Test
    void testTaskIdPathSegmentEncoded() throws SdkException {
        schedulingApi.start("T A");
        assertEquals("/api/v1/scheduling/tasks/T A/start", lastPath.get());
        assertEquals("/api/v1/scheduling/tasks/T%20A/start", lastRawPath.get());
    }

    @Test
    void testApiKeyHeaderSent() throws SdkException {
        schedulingApi.status();
        assertEquals("test-key", lastApiKey.get());
    }

    @Test
    void testReservations() throws SdkException {
        ApiResponse resp = schedulingApi.reservations();
        assertTrue(resp.isOk());
        assertEquals("GET", lastMethod.get());
        assertEquals("/api/v1/scheduling/reservations", lastPath.get());
        assertEquals(1, ((Number) resp.getDataAsMap().get("count")).intValue());
    }

    @Test
    void testReleaseReservations() throws SdkException {
        ApiResponse resp = schedulingApi.releaseReservations(1);
        assertTrue(resp.isOk());
        assertEquals("DELETE", lastMethod.get());
        assertEquals("/api/v1/scheduling/reservations/1", lastPath.get());
        assertEquals(2, ((Number) resp.getDataAsMap().get("released")).intValue());
    }

    @Test
    void testStatus() throws SdkException {
        ApiResponse resp = schedulingApi.status();
        assertTrue(resp.isOk());
        assertEquals("GET", lastMethod.get());
        assertEquals("/api/v1/scheduling/status", lastPath.get());
    }

    @Test
    void test409ConflictThrowsSdkException() {
        HttpServer conflictServer = null;
        try {
            conflictServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            int port = conflictServer.getAddress().getPort();
            conflictServer.createContext("/api/v1", exchange -> {
                byte[] respBytes = "{\"status\":\"rejected\",\"conflictType\":\"AIRSPACE\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(409, respBytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(respBytes);
                }
            });
            conflictServer.start();

            NexusSkyClient errClient = NexusSkyClient.builder()
                    .baseUrl("http://127.0.0.1:" + port)
                    .apiKey("test-key")
                    .allowInsecureHttp(true)
                    .build();

            SdkException ex = assertThrows(SdkException.class, () ->
                    errClient.scheduling().reserve(
                            new SchedulingApi.AirspaceReservation(1, 45.0, -73.0, 100, 1000, 1300, 50)));
            assertEquals(409, ex.getStatusCode());
            // 409 body 没有 error 键，但拒绝详情（conflictType）必须进异常消息，
            // 否则调用方只能看到 "HTTP 409"。
            assertTrue(ex.getMessage().contains("conflictType"));
            assertTrue(ex.getMessage().contains("AIRSPACE"));
        } catch (IOException e) {
            fail("Failed to create conflict server: " + e.getMessage());
        } finally {
            if (conflictServer != null) {
                conflictServer.stop(0);
            }
        }
    }
}
