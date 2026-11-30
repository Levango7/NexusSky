package io.aerofleet.sdk.emergency;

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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * EmergencyOrchApi 单元测试，使用 JDK 内置 HttpServer 作为 stub。
 * <p>
 * 覆盖 M9 应急编排 REST 契约：启动/中止/状态/进度/覆盖/重规划/优先级/
 * 场景预设，以及计划不存在（404）错误路径。
 */
class EmergencyOrchApiTest {

    private HttpServer server;
    private EmergencyOrchApi emergencyApi;
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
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
                byte[] reqBody = exchange.getRequestBody().readAllBytes();
                lastBody.set(reqBody.length > 0 ? new String(reqBody, StandardCharsets.UTF_8) : null);

                String path = exchange.getRequestURI().getPath();
                String response;
                if (path.equals("/api/v1/emergency/orch/start")) {
                    response = "{\"planId\":1001,\"status\":\"RUNNING\",\"timestamp\":1700000000000}";
                } else if (path.equals("/api/v1/emergency/orch/1001/abort")) {
                    response = "{\"planId\":1001,\"status\":\"ABORTED\",\"timestamp\":1700000000001}";
                } else if (path.equals("/api/v1/emergency/orch/1001")) {
                    response = "{\"planId\":1001,\"status\":\"RUNNING\",\"phase\":\"DISASTER_MAPPING\"}";
                } else if (path.equals("/api/v1/emergency/orch/1001/progress")) {
                    // 真实形状：phases + events（EmergencyOrchService.getProgress）
                    response = "{\"phases\":[{\"phase\":\"COVERAGE_PLANNING\",\"status\":\"RUNNING\"}],"
                            + "\"events\":[\"plan started\"]}";
                } else if (path.equals("/api/v1/emergency/orch/1001/coverage")) {
                    // 真实形状：coverageRate/connectRate/deployments/uncoveredAreas
                    response = "{\"coverageRate\":0.8,\"connectRate\":100.0,"
                            + "\"deployments\":[],\"uncoveredAreas\":[]}";
                } else if (path.equals("/api/v1/emergency/orch/1001/replan")) {
                    response = "{\"newPlanId\":1002,\"status\":\"RUNNING\"}";
                } else if (path.equals("/api/v1/emergency/orch/1001/priority")) {
                    // 真实形状：taskId/oldPriority/newPriority/preemptedTaskId
                    response = "{\"taskId\":7,\"oldPriority\":4,\"newPriority\":1,"
                            + "\"preemptedTaskId\":0}";
                } else if (path.equals("/api/v1/emergency/orch/1001/priority/queue")) {
                    // 真实形状：queues 映射（SEARCH_RESCUE/COMMAND/MAPPING/ROUTINE）
                    response = "{\"queues\":{\"SEARCH_RESCUE\":[7],\"COMMAND\":[],"
                            + "\"MAPPING\":[],\"ROUTINE\":[]}}";
                } else if (path.equals("/api/v1/emergency/scenarios")) {
                    response = "{\"scenarios\":[{\"type\":1,\"name\":\"urban_fire\"}]}";
                } else if (path.equals("/api/v1/emergency/scenarios/1/start")) {
                    response = "{\"planId\":1003,\"status\":\"RUNNING\"}";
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
        emergencyApi = client.emergency();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void testStart() throws SdkException {
        List<Integer> droneIds = Arrays.asList(1, 2);
        ApiResponse resp = emergencyApi.start(3, 450000000, -730000000, 1000, droneIds);
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/emergency/orch/start", lastPath.get());
        String body = lastBody.get();
        assertNotNull(body);
        assertTrue(body.contains("\"scenarioType\":3"));
        // 中心坐标为 1E7 度口径（45° → 450000000）
        assertTrue(body.contains("\"centerLat\":450000000"));
        assertTrue(body.contains("\"centerLon\":-730000000"));
        assertTrue(body.contains("\"radius\":1000"));
        assertTrue(body.contains("\"droneIds\":[1,2]"));
        assertEquals(1001, ((Number) resp.getDataAsMap().get("planId")).intValue());
    }

    @Test
    void testAbort() throws SdkException {
        ApiResponse resp = emergencyApi.abort(1001);
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/emergency/orch/1001/abort", lastPath.get());
    }

    @Test
    void testGetPlan() throws SdkException {
        ApiResponse resp = emergencyApi.getPlan(1001);
        assertTrue(resp.isOk());
        assertEquals("GET", lastMethod.get());
        assertEquals("/api/v1/emergency/orch/1001", lastPath.get());
    }

    @Test
    void testProgress() throws SdkException {
        ApiResponse resp = emergencyApi.progress(1001);
        assertTrue(resp.isOk());
        assertEquals("GET", lastMethod.get());
        assertEquals("/api/v1/emergency/orch/1001/progress", lastPath.get());
        // 真实响应无顶层 phase 字段：进度在 phases 列表与 events 里
        assertNull(resp.getDataAsMap().get("phase"));
        assertNotNull(resp.getDataAsMap().get("phases"));
        assertNotNull(resp.getDataAsMap().get("events"));
    }

    @Test
    void testCoverage() throws SdkException {
        ApiResponse resp = emergencyApi.coverage(1001);
        assertTrue(resp.isOk());
        assertEquals("GET", lastMethod.get());
        assertEquals("/api/v1/emergency/orch/1001/coverage", lastPath.get());
        assertNotNull(resp.getDataAsMap().get("coverageRate"));
        assertNotNull(resp.getDataAsMap().get("connectRate"));
    }

    @Test
    void testReplan() throws SdkException {
        ApiResponse resp = emergencyApi.replan(1001, "storm damaged relay");
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/emergency/orch/1001/replan", lastPath.get());
        assertTrue(lastBody.get().contains("storm damaged relay"));
        assertEquals(1002, ((Number) resp.getDataAsMap().get("newPlanId")).intValue());
    }

    @Test
    void testAdjustPriority() throws SdkException {
        ApiResponse resp = emergencyApi.adjustPriority(1001, 7, 1, "urgent casualty");
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/emergency/orch/1001/priority", lastPath.get());
        String body = lastBody.get();
        assertTrue(body.contains("\"taskId\":7"));
        assertTrue(body.contains("\"priority\":1"));
        assertEquals(1, ((Number) resp.getDataAsMap().get("newPriority")).intValue());
    }

    @Test
    void testAdjustPriorityRejectsOutOfRange() {
        assertThrows(SdkException.class, () -> emergencyApi.adjustPriority(1001, 7, 0, ""));
        assertThrows(SdkException.class, () -> emergencyApi.adjustPriority(1001, 7, 5, ""));
    }

    @Test
    void testPriorityQueue() throws SdkException {
        ApiResponse resp = emergencyApi.priorityQueue(1001);
        assertTrue(resp.isOk());
        assertEquals("GET", lastMethod.get());
        assertEquals("/api/v1/emergency/orch/1001/priority/queue", lastPath.get());
        assertNotNull(resp.getDataAsMap().get("queues"));
    }

    @Test
    void testScenarios() throws SdkException {
        ApiResponse resp = emergencyApi.scenarios();
        assertTrue(resp.isOk());
        assertEquals("GET", lastMethod.get());
        assertEquals("/api/v1/emergency/scenarios", lastPath.get());
        assertNotNull(resp.getDataAsMap().get("scenarios"));
    }

    @Test
    void testStartScenario() throws SdkException {
        ApiResponse resp = emergencyApi.startScenario(1, 450000000, -730000000, 0,
                Arrays.asList(1, 2));
        assertTrue(resp.isOk());
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/emergency/scenarios/1/start", lastPath.get());
        String body = lastBody.get();
        assertTrue(body.contains("\"centerLat\":450000000"));
        assertEquals(1003, ((Number) resp.getDataAsMap().get("planId")).intValue());
    }

    @Test
    void testStartScenario404() {
        HttpServer errorServer = null;
        try {
            errorServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            int port = errorServer.getAddress().getPort();
            errorServer.createContext("/api/v1", exchange -> {
                byte[] respBytes = "{\"error\":\"scenario type 9 not found\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(404, respBytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(respBytes);
                }
            });
            errorServer.start();

            NexusSkyClient errClient = NexusSkyClient.builder()
                    .baseUrl("http://127.0.0.1:" + port)
                    .apiKey("test-key")
                    .allowInsecureHttp(true)
                    .build();

            SdkException ex = assertThrows(SdkException.class, () ->
                    errClient.emergency().startScenario(9, 0, 0, 0, List.of()));
            assertEquals(404, ex.getStatusCode());
            assertTrue(ex.getMessage().contains("not found"));
        } catch (IOException e) {
            fail("Failed to create error server: " + e.getMessage());
        } finally {
            if (errorServer != null) {
                errorServer.stop(0);
            }
        }
    }

    @Test
    void test404ThrowsSdkException() {
        HttpServer errorServer = null;
        try {
            errorServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            int port = errorServer.getAddress().getPort();
            errorServer.createContext("/api/v1", exchange -> {
                byte[] respBytes = "{\"error\":\"planId 999 not found\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(404, respBytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(respBytes);
                }
            });
            errorServer.start();

            NexusSkyClient errClient = NexusSkyClient.builder()
                    .baseUrl("http://127.0.0.1:" + port)
                    .apiKey("test-key")
                    .allowInsecureHttp(true)
                    .build();

            SdkException ex = assertThrows(SdkException.class,
                    () -> errClient.emergency().getPlan(999));
            assertEquals(404, ex.getStatusCode());
            assertTrue(ex.getMessage().contains("not found"));
        } catch (IOException e) {
            fail("Failed to create error server: " + e.getMessage());
        } finally {
            if (errorServer != null) {
                errorServer.stop(0);
            }
        }
    }
}
