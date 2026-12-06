package com.elegy.container.location;

/**
 * P5-ENG-2：连续、无极点奇异性的米制轨迹模型（纯 Java，无 Android 依赖）。
 *
 * <p>轨迹是 WGS84 ECEF 中一条连续可微曲线 {@code P(t)}。所有米制偏移——provider
 * 精度包络偏移与 divergent_provider 连续故障偏移——都<b>不再</b>按采样点的局部地理
 * {@code (North, East)} 施加，而是在沿轨迹自身<b>平行传输的切平面标架</b>中施加：</p>
 *
 * <pre>
 *   A(t) = 由配置初始 bearing 定向的参考切向量，从基准点沿轨迹平行传输到 t
 *   U(t) = 该点椭球法向（由 (x/a², y/a², z/b²) 解析求出，无需迭代）
 *   C(t) = U(t) × A(t)（副法向，单位正交）
 * </pre>
 *
 * <p>该标架在极点过境与 ±180° 日界线处都是连续的：旧实现用 {@code (lat, lon)} 重建
 * ENU 基，越过极点瞬间经度旋转 180°，偏移向量随之翻转，输出轨迹在
 * {@code t = 11.1695 s} 处出现 2|offset| 的跳变，导数被污染成 1344.40 m/s
 * （真实发射坐标导数 1999.52 m/s）。改用轨迹自身标架后 P(t) 的导数处处有界且
 * 与报告速度严格同源。</p>
 *
 * <p>P5-ENG-2 终极清零：水平基 {@code A(t)} <b>绝不再</b>由“当前解析速度归一化”
 * 得到。零速时 {@code alongRate()} 只剩 11 s 周期的时间抖动项，其符号每半个周期
 * 翻转一次（{@code t = 2.170004599 s} 与 {@code 7.670004599 s} 恰好相差
 * {@code TIME_JITTER / 2}），归一化后水平轴瞬间反转 180°，偏移基随之翻转，产生
 * 1.08 m 位置跳变与 1388 m/s 速度尖峰。现在 {@code A(t)} 只由连续的椭球法向序列
 * 做平行传输（Rodrigues 旋转，传输轴 {@code U₀ × U(t)}、传输角
 * {@code ∠(U₀, U(t))}）给出，与速度大小无关，因此零速/近零速下平滑连续、永不
 * 随抖动变号翻转；同时因为传输沿测地线进行，方向仍与直线推进的水平方向一致，
 * R42-A 的极点/日界线/1000 m/s/divergent_provider 精度保持不变。</p>
 *
 * <p>求导对自适应步长做 {@code dt} 与 {@code dt/2} 敛散校验，不收敛时自动减半
 * （上限 6 次），保证报告速度收敛到发射坐标的真实导数。</p>
 */
public final class TrajectoryModel {

    private static final double TAU = Math.PI * 2.0;

    /** 与旧实现完全一致的空间/时间抖动周期，保证轨迹形状不变。 */
    private static final double LEN_ALONG_1 = 23.0;
    private static final double LEN_ALONG_2 = 7.3;
    private static final double LEN_CROSS_1 = 17.0;
    private static final double LEN_CROSS_2 = 5.1;
    private static final double LEN_UP = 41.0;
    private static final double TIME_JITTER = 11.0;

    /** 切向量退化（速度为 0）时使用的最小模长阈值。 */
    private static final double RATE_EPS = 1e-12;

    /**
     * 平行传输轴退化的判定阈值（{@code |U₀ × U(t)|}）。低于该值时传输角小于
     * 1e-14 rad，直接取参考切向量本身引入的方向误差不超过 1e-14 rad
     * （偏移 ≤ 3.5 m 时位置误差 ≤ 4e-14 m），可视为恒等。
     */
    private static final double TRANSPORT_EPS = 1e-14;

    /** 报告速度与发射坐标数值导数的收敛判据（相对）。 */
    private static final double DERIV_REL_TOL = 1e-6;
    /** 最多减半次数。 */
    private static final int DERIV_MAX_HALVINGS = 6;

    /** 局部 ENU 偏移（米）。 */
    public static final class Enu {
        public final double east;
        public final double north;
        public final double up;

        Enu(double east, double north, double up) {
            this.east = east;
            this.north = north;
            this.up = up;
        }
    }

    /** 连续轨迹标架：位置 + 三个连续单位正交向量。 */
    public static final class Frame {
        public final double[] p;
        public final double[] along;
        public final double[] cross;
        public final double[] up;

        Frame(double[] p, double[] along, double[] cross, double[] up) {
            this.p = p;
            this.along = along;
            this.cross = cross;
            this.up = up;
        }
    }

    /** 速度与航向。 */
    public static final class Velocity {
        public final double speed;
        public final double bearing;

        Velocity(double speed, double bearing) {
            this.speed = speed;
            this.bearing = bearing;
        }
    }

    /**
     * 连续位移源：在给定时刻把米制偏移写入 {@code out}（ECEF 增量）。
     * 实现必须是 t 的连续函数，才能保证输出轨迹可微。
     */
    public interface Displacement {
        void addTo(double elapsedNanos, Frame frame, double[] out);
    }

    private final double mBaseLatD;
    private final double mBaseLonD;
    private final double mBaseEllM;
    private final double mSpeed;
    private final double mSinB;
    private final double mCosB;
    private final double mPhaseAlong1;
    private final double mPhaseAlong2;
    private final double mPhaseCross1;
    private final double mPhaseCross2;
    private final double mPhaseAlt;
    private final double mPhaseJitterTime;

    /** 基准点 ECEF、该点椭球法向，以及按初始 bearing 定向的水平参考切向量。 */
    private final double[] mP0;
    private final double[] mU0;
    private final double[] mAlong0;

    public TrajectoryModel(double baseLatDeg, double baseLonDeg, double baseEllM,
                           double speedMps, double bearingDeg, long seed) {
        mBaseLatD = baseLatDeg;
        mBaseLonD = baseLonDeg;
        mBaseEllM = baseEllM;
        mSpeed = speedMps;
        double rad = Math.toRadians(bearingDeg);
        mSinB = Math.sin(rad);
        mCosB = Math.cos(rad);
        mPhaseAlong1 = GeoMath.unit(seed, 1, 0) * TAU;
        mPhaseAlong2 = GeoMath.unit(seed, 2, 0) * TAU;
        mPhaseCross1 = GeoMath.unit(seed, 3, 0) * TAU;
        mPhaseCross2 = GeoMath.unit(seed, 4, 0) * TAU;
        mPhaseAlt = GeoMath.unit(seed, 5, 0) * TAU;
        mPhaseJitterTime = GeoMath.unit(seed, 9, 0) * TAU;

        // P5-ENG-2：平行传输的起点。参考切向量只由初始 bearing 与基准点决定，
        // 之后随椭球法向连续旋转，绝不从“当前速度”重建，因此零速抖动无法翻转它。
        mP0 = baseEcef(0L);
        mU0 = ellipsoidNormal(mP0);
        mAlong0 = bearingAlong(mU0);
    }

    private static double seconds(double elapsedNanos) {
        return Math.max(0.0, elapsedNanos) / 1_000_000_000.0;
    }

    // ------------------------------------------------------------ 解析轨迹

    private double alongOffset(double tSec) {
        double dist = mSpeed * tSec;
        return dist
                + 0.10 * Math.sin(TAU * dist / LEN_ALONG_1 + mPhaseAlong1)
                + 0.04 * Math.sin(TAU * dist / LEN_ALONG_2 + mPhaseAlong2)
                + 0.008 * Math.sin(TAU * tSec / TIME_JITTER + mPhaseJitterTime);
    }

    private double crossOffset(double tSec) {
        double dist = mSpeed * tSec;
        return 0.06 * Math.sin(TAU * dist / LEN_CROSS_1 + mPhaseCross1)
                + 0.03 * Math.sin(TAU * dist / LEN_CROSS_2 + mPhaseCross2);
    }

    private double upOffset(double tSec) {
        double dist = mSpeed * tSec;
        return 0.35 * Math.sin(TAU * dist / LEN_UP + mPhaseAlt);
    }

    /** 相对基准点的 ENU 米制偏移（与旧 enuAt 完全同源）。 */
    public Enu enuAt(double elapsedNanos) {
        double t = seconds(elapsedNanos);
        return new Enu(enuEast(t), enuNorth(t), upOffset(t));
    }

    private double enuEast(double t) {
        return alongOffset(t) * mSinB + crossOffset(t) * mCosB;
    }

    private double enuNorth(double t) {
        return alongOffset(t) * mCosB - crossOffset(t) * mSinB;
    }

    /** 基准 ECEF（剖面 base 点 + 连续轨迹 ENU 偏移）。 */
    public double[] baseEcef(double elapsedNanos) {
        double t = seconds(elapsedNanos);
        double[] base = GeoMath.geodeticToEcef(mBaseLatD, mBaseLonD, mBaseEllM);
        double[] d = GeoMath.enuToEcefDelta(mBaseLatD, mBaseLonD,
                enuEast(t), enuNorth(t), upOffset(t));
        return new double[]{base[0] + d[0], base[1] + d[1], base[2] + d[2]};
    }

    // ------------------------------------------------------------ 连续标架

    /**
     * 连续轨迹切平面标架。
     *
     * <p>U 由当前椭球法向解析给出；A 由初始 bearing 定向的参考切向量沿轨迹
     * <b>平行传输</b>得到（见 {@link #transportAlong(double[])}）；C = U × A。
     * 三者对 t 连续，且与地理 (North, East) 无关——极点/日界线不奇异。</p>
     *
     * <p>关键点：A 的构造<b>不引用任何速率</b>。旧实现在这里对
     * {@code baseEcefRate()} 归一化，零速时该速率只剩时间抖动项，符号翻转会让 A
     * 瞬间反转 180°，偏移基随之翻转（1.08 m 跳变 / 1388 m/s 尖峰）。平行传输只
     * 依赖连续的椭球法向，与速度大小完全解耦。</p>
     */
    public Frame frame(double elapsedNanos) {
        double[] p = baseEcef(elapsedNanos);
        double[] u = ellipsoidNormal(p);
        double[] a = transportAlong(u);
        if (a == null) {
            a = fallbackAlong();
        }
        double[] flat = normalize(projectToTangent(a, u));
        if (flat == null) {
            flat = fallbackAlong();
        }
        double[] c = normalize(cross(u, flat));
        if (c == null) {
            c = fallbackCross(flat, u);
        }
        return new Frame(p, flat, c, u);
    }

    /**
     * 把初始 bearing 定向的参考切向量从基准点平行传输到椭球法向 {@code u} 处。
     *
     * <p>以 {@code k = U₀ × U(t)} 为轴、{@code θ = ∠(U₀, U(t))} 为角做 Rodrigues
     * 旋转：{@code A = A₀·cosθ + (k × A₀)·sinθ}。传输沿测地线进行，因此在直线
     * 推进下与运动方向一致；在极点过境时随法向连续转过极点而不跳变。零速时
     * {@code U(t)} 只有约 1e-9 rad 的微小平移抖动，乘以幅度后对 A 的影响为 1e-9
     * 量级，<b>不存在</b>变号翻转。</p>
     *
     * @return 单位切向量；法向退化/对跖时返回 {@code null} 交由调用方兜底
     */
    private double[] transportAlong(double[] u) {
        double sin = norm(cross(mU0, u));
        double cos = dot(mU0, u);
        if (!Double.isFinite(sin) || !Double.isFinite(cos) || cos < 0.0) {
            // 传输角接近 π（对跖）时轴与角都病态；现实中轨迹位移远小于 2×地球
            // 半径，不会到达这里，直接交给 bearing 兜底。
            return null;
        }
        if (!(sin > TRANSPORT_EPS)) {
            // 传输角 < 1e-14 rad：投影即恒等，避免对极小叉积除零。
            return projectToTangent(mAlong0, u);
        }
        double[] k = new double[]{
                (mU0[1] * u[2] - mU0[2] * u[1]) / sin,
                (mU0[2] * u[0] - mU0[0] * u[2]) / sin,
                (mU0[0] * u[1] - mU0[1] * u[0]) / sin};
        double[] kxa = cross(k, mAlong0);
        return new double[]{
                mAlong0[0] * cos + kxa[0] * sin,
                mAlong0[1] * cos + kxa[1] * sin,
                mAlong0[2] * cos + kxa[2] * sin};
    }

    /** 按初始 bearing 定向、与 {@code up} 正交的单位切向量（平行传输起点）。 */
    private double[] bearingAlong(double[] up) {
        double[] v = GeoMath.enuToEcefDelta(mBaseLatD, mBaseLonD, mSinB, mCosB, 0.0);
        double[] t = normalize(projectToTangent(v, up));
        return t != null ? t : new double[]{1.0, 0.0, 0.0};
    }

    /** 去掉沿 {@code up} 的分量，得到切平面内的向量（未归一化）。 */
    private static double[] projectToTangent(double[] v, double[] up) {
        double d = dot(v, up);
        return new double[]{
                v[0] - d * up[0],
                v[1] - d * up[1],
                v[2] - d * up[2]};
    }

    /** 速度为 0 时的稳定沿轨迹方向：由 profile bearing 决定，与位置无关。 */
    private double[] fallbackAlong() {
        double[] v = GeoMath.enuToEcefDelta(mBaseLatD, mBaseLonD, mSinB, mCosB, 0.0);
        double[] n = normalize(v);
        return n != null ? n : new double[]{1.0, 0.0, 0.0};
    }

    private static double[] fallbackCross(double[] along, double[] up) {
        double[] c = normalize(cross(up, along));
        return c != null ? c : new double[]{0.0, 1.0, 0.0};
    }

    /** 椭球法向：{@code (x/a², y/a², z/b²)} 归一化，解析、无迭代。 */
    private static double[] ellipsoidNormal(double[] p) {
        double a2 = GeoMath.WGS84_A * GeoMath.WGS84_A;
        double b = GeoMath.WGS84_A * (1.0 - GeoMath.WGS84_F);
        double b2 = b * b;
        double[] n = normalize(new double[]{p[0] / a2, p[1] / a2, p[2] / b2});
        return n != null ? n : new double[]{0.0, 0.0, 1.0};
    }

    // ------------------------------------------------------------ 输出与求导

    /** 实际输出点（含全部连续/离散偏移），尚未规范化到地表。 */
    public double[] outputEcef(double elapsedNanos, Displacement displacement) {
        Frame f = frame(elapsedNanos);
        double[] out = new double[]{f.p[0], f.p[1], f.p[2]};
        if (displacement != null) {
            double[] delta = new double[3];
            displacement.addTo(elapsedNanos, f, delta);
            out[0] += delta[0];
            out[1] += delta[1];
            out[2] += delta[2];
        }
        return out;
    }

    /**
     * 规范发射点：同一大地经纬度、椭球高 0 的 ECEF。
     * 报告的 (lat, lon) 与求导使用的 ECEF 是同一个点，二者绝不同源不同步。
     */
    public double[] emittedEcef(double elapsedNanos, Displacement displacement) {
        double[] p = outputEcef(elapsedNanos, displacement);
        double[] geo = GeoMath.ecefToGeodetic(p[0], p[1], p[2]);
        return GeoMath.geodeticToEcef(geo[0], geo[1], 0.0);
    }

    /** 在轨迹标架中施加 (along, cross) 米制位移。 */
    public static void addOffset(double[] out, Frame frame, double along, double cross) {
        out[0] += along * frame.along[0] + cross * frame.cross[0];
        out[1] += along * frame.along[1] + cross * frame.cross[1];
        out[2] += along * frame.along[2] + cross * frame.cross[2];
    }

    /**
     * 报告速度：发射坐标的中心差分，并对步长做 dt / (dt/2) 敛散校验。
     */
    public Velocity velocity(double elapsedNanos, Displacement displacement, double startDtSec) {
        double dt = startDtSec > 0.0 ? startDtSec : 1e-4;
        Velocity v = central(elapsedNanos, displacement, dt);
        for (int i = 0; i < DERIV_MAX_HALVINGS; i++) {
            Velocity finer = central(elapsedNanos, displacement, dt * 0.5);
            if (converged(v, finer)) {
                return finer;
            }
            dt *= 0.5;
            v = finer;
        }
        return v;
    }

    private static boolean converged(Velocity a, Velocity b) {
        double scale = Math.max(1.0, Math.max(a.speed, b.speed));
        return Math.abs(a.speed - b.speed) <= DERIV_REL_TOL * scale;
    }

    private Velocity central(double elapsedNanos, Displacement displacement, double dtSec) {
        double h = dtSec * 1_000_000_000.0;
        double t1 = elapsedNanos - h;
        double t2 = elapsedNanos + h;
        if (t1 < 0.0) {
            // 锚点之前位置被钳在 t=0：只能做单侧差分（速度仍严格由同一函数求出）。
            t1 = 0.0;
            t2 = h;
        }
        double sec = (t2 - t1) / 1_000_000_000.0;
        if (!(sec > 0.0)) {
            return new Velocity(0.0, 0.0);
        }
        double[] p1 = emittedEcef(t1, displacement);
        double[] p2 = emittedEcef(t2, displacement);
        double[] p0 = emittedEcef(elapsedNanos, displacement);
        double[] geo = GeoMath.ecefToGeodetic(p0[0], p0[1], p0[2]);
        double[] enu = GeoMath.ecefToEnuDelta(geo[0], geo[1],
                (p2[0] - p1[0]) / sec,
                (p2[1] - p1[1]) / sec,
                (p2[2] - p1[2]) / sec);
        double speed = Math.hypot(enu[0], enu[1]);
        double bearing = Math.toDegrees(Math.atan2(enu[0], enu[1]));
        bearing %= 360.0;
        if (bearing < 0.0) {
            bearing += 360.0;
        }
        if (!Double.isFinite(speed) || speed < 0.0) {
            speed = 0.0;
        }
        if (!Double.isFinite(bearing)) {
            bearing = 0.0;
        }
        return new Velocity(speed, bearing);
    }

    // ------------------------------------------------------------ 向量工具

    private static double[] cross(double[] a, double[] b) {
        return new double[]{
                a[1] * b[2] - a[2] * b[1],
                a[2] * b[0] - a[0] * b[2],
                a[0] * b[1] - a[1] * b[0]};
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double norm(double[] v) {
        return Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
    }

    private static double[] normalize(double[] v) {
        double n = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        if (!(n > RATE_EPS) || !Double.isFinite(n)) {
            return null;
        }
        return new double[]{v[0] / n, v[1] / n, v[2] / n};
    }
}
