package io.aerofleet.sim;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Virtual drone simulator entry point: a software stand-in for a PX4 flight
 * controller speaking MAVLink v2 over UDP. Supports mission upload (Mission
 * Protocol server role), arm/disarm/takeoff/mission start/RTL commands, and a
 * 20 Hz physics + telemetry tick loop.
 */
public final class DroneSimMain {

    private static final Logger log = LoggerFactory.getLogger(DroneSimMain.class);

    private DroneSimMain() {
    }

    public static void main(String[] args) throws Exception {
        // F2：`dock` 子命令启动机巢模拟器（与无人机模拟器同 jar，可同机并存）。
        // 必须在最前面分派：dock 的参数面与无人机完全不同，不做混解析。
        if (args.length > 0 && "dock".equals(args[0])) {
            String[] rest = new String[args.length - 1];
            System.arraycopy(args, 1, rest, 0, rest.length);
            DockSimMain.main(rest);
            return;
        }

        // 容量基线工具：`fleetload inject|probe`（见 FleetLoadMain）。
        // 同样最先分派——它不启动任何虚拟无人机，参数面与单机模式无关。
        if (args.length > 0 && "fleetload".equals(args[0])) {
            FleetLoadMain.main(args);
            return;
        }

        SimConfig config = SimConfig.parse(args);

        log.info("[sim] AeroFleet virtual drone simulator starting");
        log.info("[sim] config: name={} sysid={} port={} bind={} lat={} lon={} speed={}m/s scenario={}",
                config.name, config.sysid, config.port, config.bindIp, config.lat, config.lon, config.speed, config.scenario);
        if (config.envEnabled) {
            log.info("[sim] env: scenario={} seed={} windMax={}m/s tempRange={}:{}C",
                    config.envScenario, config.envSeed, config.envWindMax, config.envTempRange[0], config.envTempRange[1]);
        } else {
            log.info("[sim] env: disabled (no --env flag)");
        }
        if (config.signingEnabled) {
            log.info("[sim] signing: enabled keyStore={} rejectUnsigned={}",
                    config.signingKeyStore != null && !config.signingKeyStore.isEmpty()
                            ? config.signingKeyStore : "single-key",
                    config.rejectUnsigned);
        } else {
            log.info("[sim] signing: disabled (no --signing-key or --signing-key-store)");
        }
        log.info("[sim] sensors: lidar={} imu={} (未装配 ⇒ /api/v1/lidar/data、/api/v1/imu/data 恒 404)",
                config.lidarEnabled ? "on" : "off",
                config.imuEnabled ? "on" : "off");

        try (VirtualDrone drone = new VirtualDrone(config)) {
            // 2026-12-02：M3 障碍上报需要显式启用（此前 CLI 形态没有入口，
            // 只有单测能 setObstacleEnabled(true)；无超声波源的预算模式下开启也无效）。
            if (config.obstacleEnabled) {
                drone.setObstacleEnabled(true);
                log.info("[sim] obstacle detection reports: enabled (5Hz, scenario obstacle source)");
            }
            drone.start();
            SimLog.info("listening on UDP " + config.port
                    + " (waiting for GCS packets to learn peer address)");
            log.info("[sim] running. Press Ctrl+C to stop.");

            CountDownLatch stop = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                SimLog.info("shutting down");
                stop.countDown();
            }));
            // Park the main thread; tick/telemetry run on their own threads.
            while (true) {
                if (stop.await(1, TimeUnit.MINUTES)) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            SimLog.error("simulator failed to start: " + e.getMessage());
            SimLog.error("hint: is port " + config.port + " already in use? (--port to change)");
            System.exit(1);
        }
    }
}
