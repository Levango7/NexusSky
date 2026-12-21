package io.aerofleet.cloud.twin;

import io.aerofleet.cloud.flightlog.FlightLogService;
import io.aerofleet.cloud.gateway.TrackPoint;
import org.springframework.stereotype.Service;
import java.util.*;

/** M13 预测性模拟 */
@Service
public class PredictionService {

    /** 滤波窗口：从飞行日志回看的最近观测点数（1Hz 下约 1 分钟历史）。 */
    public static final int FILTER_WINDOW_POINTS = 60;
    /** 观测时间戳缺失/异常时的采样间隔回退值（秒）。 */
    private static final double FILTER_DT_FALLBACK = 1.0;
    /** 有效采样间隔下限（秒），防止除零/负间隔。 */
    private static final double FILTER_DT_MIN = 0.05;

    private final TrajectoryPredictor predictor = new TrajectoryPredictor();
    private final FlightLogService flightLogService;

    public PredictionService(FlightLogService flightLogService) {
        this.flightLogService = flightLogService;
    }

    public PredictionResult predict(int sysid, double lat, double lon, double alt, double heading, double velocity, int horizonSec) {
        List<double[]> points = new ArrayList<>();
        int numPoints = Math.min(horizonSec, 30);
        for (int i = 1; i <= numPoints; i++) {
            double dt = i;
            double dLat = (velocity * dt * Math.cos(Math.toRadians(heading))) / 111000;
            double dLon = (velocity * dt * Math.sin(Math.toRadians(heading))) / (111000 * Math.cos(Math.toRadians(lat)));
            points.add(new double[]{lat + dLat, lon + dLon, alt});
        }
        return new PredictionResult(sysid, points, horizonSec, 0.8);
    }

    /**
     * 卡尔曼滤波 + 运动学模型增强的轨迹预测（M13 精化）。
     * <p>
     * 默认使用匀速（CV）模型，步数 = min(horizonSec, 30)，每步 1 秒。
     * 输出每步位置/速度/协方差/95% 置信椭圆，并据平均不确定性反算置信度。
     */
    public KalmanPredictionResult predictWithKalman(int sysid, double lat, double lon, double alt,
                                                    double heading, double velocity, int horizonSec) {
        return predictWithKalman(sysid, lat, lon, alt, heading, velocity, horizonSec,
                TrajectoryPredictor.MotionModel.CV);
    }

    /**
     * 指定运动学模型的卡尔曼预测。CV/CA/CT 三种模型可选。
     */
    public KalmanPredictionResult predictWithKalman(int sysid, double lat, double lon, double alt,
                                                    double heading, double velocity, int horizonSec,
                                                    TrajectoryPredictor.MotionModel model) {
        int steps = Math.min(horizonSec, 30);
        double[] vc = TrajectoryPredictor.velocityComponents(heading, velocity, lat);
        List<TrajectoryPredictor.PredictedPoint> pts = predictor.predictTrajectory(
                lat, lon, alt, vc[0], vc[1], 0, model, horizonSec, steps);
        double avgSemiMajor = pts.isEmpty() ? 0
                : pts.stream().mapToDouble(p -> p.confSemiMajorMeters).average().orElse(0);
        // 置信度：不确定性 0 时为 0.99，随椭圆增大衰减；下限 0.5
        double confidence = Math.max(0.5, 0.99 * Math.exp(-avgSemiMajor / 20.0));
        return new KalmanPredictionResult(sysid, pts, horizonSec, model, avgSemiMajor, confidence);
    }

    /**
     * 根据历史观测自动选择模型并预测。
     *
     * @param obs 历史观测，每行 [lat, lon, alt]
     * @param dt  采样间隔（秒）
     */
    public KalmanPredictionResult predictWithAutoModel(int sysid, double lat, double lon, double alt,
                                                      double heading, double velocity, int horizonSec,
                                                      List<double[]> obs, double dt) {
        TrajectoryPredictor.MotionModel model = predictor.selectModel(obs, dt);
        return predictWithKalman(sysid, lat, lon, alt, heading, velocity, horizonSec, model);
    }

    // ===================== 卡尔曼更新环接线（M13 收口） =====================

    /**
     * 无状态窗口卡尔曼滤波预测：拉取最近观测、在窗口内跑 predict+update
     * 收敛滤波器，再以滤波后的状态为种子前向预测。
     * <p>
     * 这是 {@code TrajectoryPredictor.KalmanFilter.update()} 的首个生产调用方——
     * 此前更新环在生产路径上从未被走通（仅有单测驱动）。每次调用独立构建滤波器，
     * 不持有跨请求状态，故无并发/可变状态问题。
     *
     * @param sysid     目标机
     * @param horizonSec 预测时域（秒）
     */
    public KalmanPredictionResult predictWithKalmanFiltered(int sysid, int horizonSec) {
        return predictWithKalmanFiltered(sysid,
                flightLogService.recentTrack(sysid, FILTER_WINDOW_POINTS), horizonSec);
    }

    /**
     * 无状态窗口卡尔曼滤波预测（显式观测版本，便于单测）。
     *
     * @param recent 时间升序的观测轨迹；为空时返回空预测
     */
    public KalmanPredictionResult predictWithKalmanFiltered(int sysid,
                                                             List<TrackPoint> recent,
                                                             int horizonSec) {
        if (recent == null || recent.isEmpty()) {
            return new KalmanPredictionResult(sysid, Collections.emptyList(),
                    horizonSec, TrajectoryPredictor.MotionModel.CV, 0, 0);
        }
        TrajectoryPredictor.KalmanFilter kf = runWindowedFilter(recent);
        double[] x = kf.getState();
        int steps = Math.min(horizonSec, 30);
        List<TrajectoryPredictor.PredictedPoint> pts = predictor.predictTrajectory(
                x[0], x[1], x[2], x[3], x[4], x[5],
                TrajectoryPredictor.MotionModel.CV, horizonSec, steps);
        double avgSemiMajor = pts.isEmpty() ? 0
                : pts.stream().mapToDouble(p -> p.confSemiMajorMeters).average().orElse(0);
        double confidence = Math.max(0.5, 0.99 * Math.exp(-avgSemiMajor / 20.0));
        return new KalmanPredictionResult(sysid, pts, horizonSec,
                TrajectoryPredictor.MotionModel.CV, avgSemiMajor, confidence);
    }

    /**
     * 在观测窗口上构建并收敛 CV 卡尔曼滤波器：首点定态、首末点估速度，
     * 随后逐点 predict→update。返回收敛后的滤波器（状态 = 窗口末时刻估计）。
     */
    TrajectoryPredictor.KalmanFilter runWindowedFilter(List<TrackPoint> recent) {
        List<double[]> obs = new ArrayList<>(recent.size());
        for (TrackPoint p : recent) {
            obs.add(new double[]{p.lat, p.lon, p.alt});
        }
        double dt = estimateDt(recent);
        double[] seed = seedState(recent, dt);
        TrajectoryPredictor.KalmanFilter kf = TrajectoryPredictor.buildCV(
                seed[0], seed[1], seed[2], seed[3], seed[4], seed[5], dt,
                TrajectoryPredictor.DEF_Q_POS, TrajectoryPredictor.DEF_Q_VEL,
                TrajectoryPredictor.DEF_R_MEAS);
        // 首点已作为种子；对其余观测逐点预测+更新
        for (int i = 1; i < obs.size(); i++) {
            kf.predict();
            kf.update(obs.get(i));
        }
        return kf;
    }

    /** 由相邻观测时间戳估计采样间隔（秒），无效时回退。 */
    private static double estimateDt(List<TrackPoint> recent) {
        List<Double> dts = new ArrayList<>();
        for (int i = 1; i < recent.size(); i++) {
            double d = (recent.get(i).ts - recent.get(i - 1).ts) / 1000.0;
            if (d >= FILTER_DT_MIN) {
                dts.add(d);
            }
        }
        if (dts.isEmpty()) {
            return FILTER_DT_FALLBACK;
        }
        double median = dts.get(dts.size() / 2);
        return median >= FILTER_DT_MIN ? median : FILTER_DT_FALLBACK;
    }

    /**
     * 由窗口首末观测估计初始状态 [lat, lon, alt, vLat, vLon, vAlt]：
     * 位置取首点，速度由首末点位移除以时间跨度（跨度无效则速度归零）。
     */
    private static double[] seedState(List<TrackPoint> recent, double dt) {
        TrackPoint first = recent.get(0);
        TrackPoint last = recent.get(recent.size() - 1);
        double spanSec = (last.ts - first.ts) / 1000.0;
        double vLat = 0, vLon = 0, vAlt = 0;
        if (spanSec >= FILTER_DT_MIN) {
            vLat = (last.lat - first.lat) / spanSec;
            vLon = (last.lon - first.lon) / spanSec;
            vAlt = (last.alt - first.alt) / spanSec;
        }
        return new double[]{first.lat, first.lon, first.alt, vLat, vLon, vAlt};
    }
}
