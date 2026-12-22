package io.aerofleet.cloud.vision;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.aerofleet.cloud.defect.DefectService;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.mission.common.DroneCommandService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * F1 source=external：外部推理失败必须真正回退投影源并把来源标成 truth(fallback)，
 * 不能把失败返空记成 external（旧实现 ExternalVisionSource 内部吞异常返空，
 * CaptureService 的 catch 永不触发）。
 */
@DisplayName("CaptureService external：推理失败回退 truth(fallback)，成功零检出仍记 external")
class CaptureServiceExternalFallbackTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger shotsCalls = new AtomicInteger();
    private final AtomicReference<String> inferStatus = new AtomicReference<>("500");
    private final AtomicReference<String> inferBody = new AtomicReference<>("[]");
    private final AtomicReference<Boolean> jpegAvailable = new AtomicReference<>(true);

    @BeforeEach
    void setUp() throws Exception {
        shotsCalls.set(0);
        inferStatus.set("500");
        inferBody.set("[]");
        jpegAvailable.set(true);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/camera/shots", ex -> {
            if (ex.getRequestURI().getPath().endsWith(".jpg")) {
                if (!jpegAvailable.get()) {
                    ex.sendResponseHeaders(404, -1);
                    ex.close();
                    return;
                }
                byte[] jpg = new byte[]{1, 2, 3, 4};
                ex.sendResponseHeaders(200, jpg.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(jpg);
                }
                return;
            }
            String body;
            if (shotsCalls.getAndIncrement() == 0) {
                body = "[]"; // latestFrameSeq() → before=0
            } else {
                body = "[{\"frameSeq\":1,\"lat\":22.59,\"lon\":113.93,\"altM\":100,"
                        + "\"droneRollDeg\":0,\"dronePitchDeg\":0,\"droneYawDeg\":0,"
                        + "\"gimbalPitchDeg\":90,\"gimbalYawDeg\":0,"
                        + "\"targets\":[{\"id\":1,\"kind\":\"insulator\",\"u\":120.5,\"v\":80.0}]}]";
            }
            writeJson(ex, 200, body);
        });
        server.createContext("/targets", ex -> writeJson(ex, 200,
                "[{\"id\":1,\"lat\":22.5907,\"lon\":113.9345}]"));
        server.createContext("/infer", ex -> {
            ex.getRequestBody().readAllBytes();
            int status = Integer.parseInt(inferStatus.get());
            writeJson(ex, status, inferBody.get());
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private CaptureService newService() {
        @SuppressWarnings("unchecked")
        ObjectProvider<ExternalVisionSource> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable())
                .thenReturn(new ExternalVisionSource(baseUrl + "/infer", 2000));
        return new CaptureService(
                mock(DroneCommandService.class),
                mock(DeviceRegistry.class),
                new GeolocationSolver(),
                new ObjectMapper(),
                mock(CvEvalService.class),
                mock(DefectService.class),
                provider,
                baseUrl,
                "external");
    }

    @Test
    @DisplayName("推理服务 500 → 回退投影源，detectionSource=truth(fallback)")
    void inferenceFailureFallsBackToTruth() throws Exception {
        inferStatus.set("500");

        Map<String, Object> out = newService().captureAndLocate(1);

        assertThat(out.get("detectionSource")).isEqualTo("truth(fallback)");
        assertThat(detections(out)).hasSize(1);
    }

    @Test
    @DisplayName("推理服务 200 但响应非 JSON 数组 → 回退 truth(fallback)")
    void invalidResponseFallsBackToTruth() throws Exception {
        inferStatus.set("200");
        inferBody.set("{\"oops\":true}");

        Map<String, Object> out = newService().captureAndLocate(1);

        assertThat(out.get("detectionSource")).isEqualTo("truth(fallback)");
        assertThat(detections(out)).hasSize(1);
    }

    @Test
    @DisplayName("JPEG 拉取失败（404）→ 回退 truth(fallback)，不再记 external")
    void jpegFetchFailureFallsBackToTruth() throws Exception {
        jpegAvailable.set(false);

        Map<String, Object> out = newService().captureAndLocate(1);

        assertThat(out.get("detectionSource")).isEqualTo("truth(fallback)");
        assertThat(detections(out)).hasSize(1);
    }

    @Test
    @DisplayName("推理成功且零检出 → 仍记 external（成功与失败可区分）")
    void emptyDetectionsFromSuccessfulInferenceStayExternal() throws Exception {
        inferStatus.set("200");
        inferBody.set("[]");

        Map<String, Object> out = newService().captureAndLocate(1);

        assertThat(out.get("detectionSource")).isEqualTo("external");
        assertThat(detections(out)).isEmpty();
    }

    @Test
    @DisplayName("推理成功有检出 → external，检出带置信度")
    void successfulInferenceStaysExternal() throws Exception {
        inferStatus.set("200");
        inferBody.set("[{\"kind\":\"insulator\",\"confidence\":0.9,\"u\":120,\"v\":80}]");

        Map<String, Object> out = newService().captureAndLocate(1);

        assertThat(out.get("detectionSource")).isEqualTo("external");
        assertThat(detections(out)).hasSize(1);
        assertThat(detections(out).get(0).get("confidence")).isEqualTo(0.9);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> detections(Map<String, Object> out) {
        return (List<Map<String, Object>>) out.get("detections");
    }

    private static void writeJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }
}
