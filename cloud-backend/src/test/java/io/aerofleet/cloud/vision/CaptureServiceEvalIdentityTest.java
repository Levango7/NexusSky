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
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CV 评测真值 id 一对一（修复「重复贴同一真值多计 TP」）：
 * 外源返回两个检出都落在同一真值目标附近、帧内另有第二个真值时，
 * 旧口径按 kind + truth cap 会记 2 TP，现在按真值 id 占位只能记 1 TP + 1 FP。
 */
@DisplayName("CaptureService 评测：重复命中同一真值只计 1 TP")
class CaptureServiceEvalIdentityTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger shotsCalls = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        shotsCalls.set(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/camera/shots", ex -> {
            if (ex.getRequestURI().getPath().endsWith(".jpg")) {
                byte[] jpg = new byte[]{1, 2, 3, 4};
                ex.sendResponseHeaders(200, jpg.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(jpg);
                }
                return;
            }
            String body;
            if (shotsCalls.getAndIncrement() == 0) {
                body = "[]";
            } else {
                body = "[{\"frameSeq\":1,\"lat\":22.59,\"lon\":113.93,\"altM\":100,"
                        + "\"droneRollDeg\":0,\"dronePitchDeg\":0,\"droneYawDeg\":0,"
                        + "\"gimbalPitchDeg\":0,\"gimbalYawDeg\":0,"
                        + "\"targets\":["
                        + "{\"id\":1,\"kind\":\"insulator\",\"u\":960.0,\"v\":540.0},"
                        + "{\"id\":2,\"kind\":\"insulator\",\"u\":1150.0,\"v\":540.0}"
                        + "]}]";
            }
            writeJson(ex, 200, body);
        });
        // 正射 gimbal=0：像素 (960,540) 正下方 = (22.59,113.93)；u=1150 → 东 19.8m
        server.createContext("/targets", ex -> writeJson(ex, 200,
                "[{\"id\":1,\"lat\":22.59,\"lon\":113.93},"
                        + "{\"id\":2,\"lat\":22.59,\"lon\":113.930193}]"));
        server.createContext("/infer", ex -> {
            ex.getRequestBody().readAllBytes();
            // JPEG 640×360 下 (320,180)/(321,180) = 1920×1080 的 (960,540)/(963,540)：
            // 两个检出都落在真值 1 附近（真值 2 在东侧 19.8m 处）
            writeJson(ex, 200, "["
                    + "{\"kind\":\"insulator\",\"confidence\":0.9,\"u\":320,\"v\":180},"
                    + "{\"kind\":\"insulator\",\"confidence\":0.8,\"u\":321,\"v\":180}"
                    + "]");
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

    private CaptureService newService(CvEvalService eval) {
        @SuppressWarnings("unchecked")
        ObjectProvider<ExternalVisionSource> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable())
                .thenReturn(new ExternalVisionSource(baseUrl + "/infer", 2000));
        return new CaptureService(
                mock(DroneCommandService.class),
                mock(DeviceRegistry.class),
                new GeolocationSolver(),
                new ObjectMapper(),
                eval,
                mock(DefectService.class),
                provider,
                baseUrl,
                "external");
    }

    @Test
    @DisplayName("两个检出都贴真值 1：评测记 1 TP + 1 FP（旧口径会记 2 TP）")
    void duplicateHitsOnSameTruthCountedOnce() throws Exception {
        CvEvalService eval = new CvEvalService(500, 5.0);

        Map<String, Object> out = newService(eval).captureAndLocate(1);

        assertThat(out.get("detectionSource")).isEqualTo("external");
        @SuppressWarnings("unchecked")
        java.util.List<Map<String, Object>> detections =
                (java.util.List<Map<String, Object>>) out.get("detections");
        assertThat(detections).hasSize(2);
        // 两个检出的定位结果都落在真值 1 附近
        assertThat(((Number) detections.get(0).get("truthErrorM")).doubleValue()).isLessThan(5.0);
        assertThat(((Number) detections.get(1).get("truthErrorM")).doubleValue()).isLessThan(5.0);

        Map<String, Object> m = eval.metrics("external");
        assertThat(m.get("truthTotal")).isEqualTo(2L);
        assertThat(m.get("truePositives")).isEqualTo(1);
        assertThat(m.get("falsePositives")).isEqualTo(1);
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
