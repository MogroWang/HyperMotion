package com.mws.hypermotion.core;

/**
 * 一个窗口的矩形（中心、宽度、宽高比）走在弹簧上，从起点飞向终点，路上可重定目标而速度不丢；
 * 外加 iOS 的 genie 变形。
 *
 * <p>变形是一张 {@link Genie#ROWS} 行的网格，每一行都是<b>一个完整的窗口</b>，用同一组三档弹簧
 * 驱动、从同一个起点飞向同一个终点，只是 response 乘以该行的 {@code f(ν)}；形状的第 ν 行取自
 * 第 ν 个窗口的第 ν 行。
 *
 * <p>为什么不是「每行追随窗口对应的那一行」：那样每行只能滞后于窗口，不能领先。它拟合得出打开，
 * 但对关闭给出的最优解是「不变形」，与观察不符 —— 关闭时图标一侧的行在宽度上先收窄。
 * 让每行都是一个完整窗口，因子小于 1 的行领先、大于 1 的行滞后，两个方向都表达得出来。
 *
 * <p>每一行都是闭式求值的弹簧，所以变形可以在任意时刻被打断、反转，或与另一段飞行同时进行，
 * 所有行与窗口在同一时刻到达终点。
 */
public final class WindowMotion {

    /** 一组弹簧的参数。 */
    public static final class SpringParams {
        public final double damping;
        public final double response;

        public SpringParams(double damping, double response) {
            this.damping = damping;
            this.response = response;
        }
    }

    /** 窗口的三组弹簧。 */
    public static final class Params {
        public final SpringParams position;
        public final SpringParams scale;
        public final SpringParams layout;

        public Params(SpringParams position, SpringParams scale, SpringParams layout) {
            this.position = position;
            this.scale = scale;
            this.layout = layout;
        }
    }

    /** 一行：横向（中心 x、宽度）乘 fx，纵向乘 fy。 */
    private static final class Row {
        double fx;
        double fy;
        final Spring cx = new Spring();
        final Spring w = new Spring();
        final Spring cy = new Spring();
        /** 取高度用的宽度（纵向因子）。 */
        final Spring wy = new Spring();
        final Spring ratio = new Spring();

        Row(double fx, double fy) {
            this.fx = fx;
            this.fy = fy;
        }

        void start(Rect from, Rect to, double vx, double vy, double vw, long t, Params p) {
            cx.start(from.centerX(), vx, to.centerX(), t, p.position.response * fx, p.position.damping);
            w.start(from.width(), vw, to.width(), t, p.scale.response * fx, p.scale.damping);
            cy.start(from.centerY(), vy, to.centerY(), t, p.position.response * fy, p.position.damping);
            wy.start(from.width(), vw, to.width(), t, p.scale.response * fy, p.scale.damping);
            ratio.start(from.aspect(), 0.0, to.aspect(), t, p.layout.response * fy, p.layout.damping);
        }

        /** 直接把这一行放到 r 上（拖动期间，窗口位置由手指决定）。 */
        void follow(Rect r, long t, Params p) {
            cx.start(r.centerX(), 0.0, r.centerX(), t, p.position.response * fx, p.position.damping);
            w.start(r.width(), 0.0, r.width(), t, p.scale.response * fx, p.scale.damping);
            cy.start(r.centerY(), 0.0, r.centerY(), t, p.position.response * fy, p.position.damping);
            wy.start(r.width(), 0.0, r.width(), t, p.scale.response * fy, p.scale.damping);
            ratio.start(r.aspect(), 0.0, r.aspect(), t, p.layout.response * fy, p.layout.damping);
        }

        /** 从当下的值与速度起飞，朝 to 走：松手时把手指的速度交给弹簧。 */
        void launch(Rect to, double vx, double vy, double vw, long t, Params p) {
            cx.start(cx.value(), vx, to.centerX(), t, p.position.response * fx, p.position.damping);
            w.start(w.value(), vw, to.width(), t, p.scale.response * fx, p.scale.damping);
            cy.start(cy.value(), vy, to.centerY(), t, p.position.response * fy, p.position.damping);
            wy.start(wy.value(), vw, to.width(), t, p.scale.response * fy, p.scale.damping);
            ratio.start(ratio.value(), 0.0, to.aspect(), t, p.layout.response * fy, p.layout.damping);
        }

        void retarget(Rect to, long t, Params p) {
            cx.retarget(to.centerX(), t, p.position.response * fx, p.position.damping);
            w.retarget(to.width(), t, p.scale.response * fx, p.scale.damping);
            cy.retarget(to.centerY(), t, p.position.response * fy, p.position.damping);
            wy.retarget(to.width(), t, p.scale.response * fy, p.scale.damping);
            ratio.retarget(to.aspect(), t, p.layout.response * fy, p.layout.damping);
        }

        void evaluate(long t) {
            cx.evaluate(t);
            w.evaluate(t);
            cy.evaluate(t);
            wy.evaluate(t);
            ratio.evaluate(t);
        }

        double height() {
            return wy.value() * ratio.value();
        }

        boolean settled(double epsPx, double epsRatio) {
            return cx.isSettled(epsPx) && w.isSettled(epsPx) && cy.isSettled(epsPx)
                    && wy.isSettled(epsPx) && ratio.isSettled(epsRatio);
        }

        void snap() {
            cx.snap();
            w.snap();
            cy.snap();
            wy.snap();
            ratio.snap();
        }

        Row copy() {
            Row r = new Row(fx, fy);
            r.cx.set(cx);
            r.w.set(w);
            r.cy.set(cy);
            r.wy.set(wy);
            r.ratio.set(ratio);
            return r;
        }
    }

    /** 每次改变运动方向（start / retarget / setGenie / snap）都自增；比它旧的副本已过期。 */
    private int version = 0;

    /** 窗口整体（无因子）。 */
    private Row mid = new Row(1.0, 1.0);

    /** 网格，顶到底。行数可变：模型用 9 行（着色器只有两行），演示用 24 行。 */
    private Row[] rows = new Row[Genie.ROWS];

    /** 最近一次 evaluate 时包住 genie 的矩形：窗口要映射到这个矩形上。 */
    public final Rect rect = new Rect();

    /** 最近一次 evaluate 时未变形的窗口，用于算进度。 */
    public final Rect window = new Rect();

    /** 着色器的两个端行：中心与宽度。 */
    private double tCx;
    private double tW;
    private double bCx;
    private double bW;

    /** 着色器的行混合：1 = √u，−1 = 1 − √(1 − u)。 */
    public int genieSign = 1;

    /** 沿运动方向的拉伸（0 = 无）与方向（度）。 */
    private final Spring strain = new Spring();
    private float strainAngle = 90f;

    /**
     * 行因子实际用到的 g（−1 顶 … 1 底），已经按方向取过符号（见 {@link #rowG}）。
     * 调用方给的是原始 g（{@link Genie#g}），不要自己取符号。
     */
    public double genieG = 0.0;

    /**
     * 行因子用的 g：<b>打开时取反</b>。
     *
     * <p>公式 {@code f(ν) = 1 + m·g − 2·m·g·e(ν)} 里，凡是给出 f 的符号都让「靠近图标的一行」
     * 因子小于 1（领先）。关闭时这正是观察到的样子：靠图标的一行先收窄。而打开时相反 ——
     * 那一行整体滞后（文章：打开 m=0.231 作用于该行全部弹簧，靠近图标的行整体滞后，
     * 于是图标一侧的边缘先随窗口的中心移动、再展开）。所以打开时把方向取反：
     * 靠近图标一侧的行因子大于 1。
     *
     * <p>取反放在这里而不是各个调用方：{@code start} / {@code interrupt} / {@code setGenie}
     * 三处都收原始 g，桌面注入（{@code rt/Takeover}）与演示页才不会各写一份符号。
     */
    private static double rowG(double g, boolean opening) {
        return opening ? -g : g;
    }

    /** 绘制形状时绕窗口中心再缩放的系数（1 = 不缩）。 */
    public double sizeFactor = 1.0;

    /** 最近一次 start / launch 用到的弹簧参数，follow 时沿用。 */
    private Params params;

    /**
     * 最近一次 evaluate 的逐行几何。长度必须等于 {@link #rowCount}：网格行数可变（模型 9、
     * 演示 24），这里曾按 {@link Genie#ROWS} 定长，于是 24 行的演示在第一次 evaluate 就越界 ——
     * 「打开运动演示立刻闪退」就是这一处。
     */
    private double[] ys = new double[Genie.ROWS];
    private double[] ws = new double[Genie.ROWS];
    private double[] cs = new double[Genie.ROWS];
    private final Genie.Fit fitResult = new Genie.Fit();
    private final float[] shapeOut = new float[4];
    /** 这一实例的网格行数。 */
    private final int rowCount;

    /** follow 在还没有过 start 时用的一组默认参数。 */
    private static final Params sDefaultParams = new Params(
            new SpringParams(1.0, 0.35), new SpringParams(1.0, 0.35), new SpringParams(1.0, 0.42));

    public WindowMotion() {
        this(Genie.ROWS);
    }

    /** @param rowCount 网格行数：模型 9，演示 24 */
    public WindowMotion(int rowCount) {
        this.rowCount = Math.max(2, rowCount);
        rows = new Row[this.rowCount];
        for (int i = 0; i < this.rowCount; i++) {
            rows[i] = new Row(1.0, 1.0);
        }
        ys = new double[this.rowCount];
        ws = new double[this.rowCount];
        cs = new double[this.rowCount];
    }

    public int rows() {
        return rows.length;
    }

    public int version() {
        return version;
    }

    public double width() {
        return mid.w.value();
    }

    public double velocityX() {
        return mid.cx.velocity();
    }

    public double velocityY() {
        return mid.cy.velocity();
    }

    public double strainValue() {
        return strain.value();
    }

    public float strainAngle() {
        return strainAngle;
    }

    /**
     * 从 {@code from} 出发，带着速度（vx、vy 为窗口中心，vw 为宽度，px/s）朝 {@code to} 走。
     *
     * @param g       图标在窗口里的位置给出的方向参数（{@link Genie#g}，原始值，不要取反），
     *                0 为不区分。打开时的取反由本类按 {@link #rowG} 处理。
     * @param opening true 为打开
     */
    public void start(Rect from, Rect to, double vx, double vy, double vw, long t, Params params,
                      double g, boolean opening, MotionSpec spec) {
        version++;
        this.params = params;
        double gRow = rowG(g, opening);
        genieG = gRow;
        mid = new Row(1.0, 1.0);
        rows = new Row[rowCount];
        ensureGeometry(rowCount);
        for (int i = 0; i < rowCount; i++) {
            double f = Genie.factor(gRow, i / (rowCount - 1.0), opening);
            // 打开：水平与纵向全部弹簧都乘 f；关闭：只有水平（中心 x、宽度），纵向用 1。
            rows[i] = new Row(f, opening ? f : 1.0);
        }
        mid.start(from, to, vx, vy, vw, t, params);
        for (Row r : rows) {
            r.start(from, to, vx, vy, vw, t, params);
        }
        strain.start(0.0, 0.0, 0.0, t, spec.strainResponse, 1.0);
        rect.set(from);
        window.set(from);
        tCx = from.centerX();
        bCx = tCx;
        tW = from.width();
        bW = tW;
    }

    /** 从当前状态朝 {@code to} 走，速度保留。 */
    public void retarget(Rect to, long t, Params params) {
        version++;
        this.params = params;
        mid.retarget(to, t, params);
        for (Row r : rows) {
            r.retarget(to, t, params);
        }
    }

    /**
     * 拖动：把整个窗口（以及每一行）精确放到 {@code r} 上。手指直接决定位置，
     * 此时不存在连续性问题，也不需要速度 —— 速度在松手时从采样里拟合出来。
     */
    public void follow(Rect r, long t) {
        version++;
        Params p = params != null ? params : sDefaultParams;
        for (Row row : rows) {
            row.follow(r, t, p);
        }
        mid.follow(r, t, p);
        update();
        strain.start(0.0, 0.0, 0.0, t, 0.15, 1.0);
    }

    /**
     * 松手：从当下的位置与速度起飞。位置与速度都连续，这是弹簧模型本身保证的。
     *
     * @param vx x 方向速度（px/s）@param vy y 方向速度（px/s）@param vw 宽度变化率（px/s）
     */
    public void launch(Rect to, double vx, double vy, double vw, long t, Params params) {
        version++;
        this.params = params;
        for (Row row : rows) {
            row.launch(to, vx, vy, vw, t, params);
        }
        mid.launch(to, vx, vy, vw, t, params);
    }

    /**
     * 打断：换一个终点，并从当下的位置与<b>速度</b>重新出发（而不是先停住再加速）。
     * 与 {@link #launch} 的差别是语义而非机制 —— 两者都是「带着现有速度重定目标」。
     */
    public void interrupt(Rect to, long t, Params params, double g, boolean opening) {
        setGenie(g, to, t, params, opening);
    }

    /**
     * 把慢行挪到 {@code g}（掉头）并在同时改朝 {@code to} 走：每一行都从它当下的位置与速度出发，
     * 换到新的 response。
     */
    public void setGenie(double g, Rect to, long t, Params params, boolean opening) {
        double gRow = rowG(g, opening);
        genieG = gRow;
        for (int i = 0; i < rows.length; i++) {
            double f = Genie.factor(gRow, i / (rows.length - 1.0), opening);
            rows[i].fx = f;
            rows[i].fy = opening ? f : 1.0;
        }
        retarget(to, t, params);
    }

    public void evaluate(long t, MotionSpec spec) {
        mid.evaluate(t);
        for (Row r : rows) {
            r.evaluate(t);
        }
        update();
        // 拉伸随窗口中心的速度走；它自己也是一根弹簧，所以速度突变（松手、掉头）时不会跳。
        double vx = mid.cx.velocity();
        double vy = mid.cy.velocity();
        double speed = Math.hypot(vx, vy);
        if (speed > 50.0) {
            strainAngle = (float) Math.toDegrees(Math.atan2(vy, vx));
        }
        strain.retarget(spec.strainMax * Math.min(1.0, speed / spec.strainSpeed), t);
        strain.evaluate(t);
    }

    private void update() {
        ensureGeometry(rows.length);
        double halfW = mid.w.value() / 2.0;
        double halfH = mid.height() / 2.0;
        double cx = mid.cx.value();
        double cy = mid.cy.value();
        double k = sizeFactor;
        window.set(
                (float) (cx - halfW * k), (float) (cy - halfH * k),
                (float) (cx + halfW * k), (float) (cy + halfH * k));

        double top = Double.MAX_VALUE;
        double bottom = -Double.MAX_VALUE;
        for (int i = 0; i < rows.length; i++) {
            Row r = rows[i];
            double v = i / (rows.length - 1.0);
            double h = r.height();
            ys[i] = cy + (r.cy.value() - h / 2.0 + v * h - cy) * k;
            ws[i] = r.w.value() * k;
            cs[i] = cx + (r.cx.value() - cx) * k;
            top = Math.min(top, ys[i]);
            bottom = Math.max(bottom, ys[i]);
        }
        if (bottom < top + 1.0) {
            double c = (top + bottom) / 2.0;
            top = c - 0.5;
            bottom = c + 0.5;
        }
        fitShader(top, bottom);
        rect.set(
                (float) Math.min(tCx - tW / 2.0, bCx - bW / 2.0), (float) top,
                (float) Math.max(tCx + tW / 2.0, bCx + bW / 2.0), (float) bottom);
    }

    /** 把网格行最小二乘到着色器的两个端行上，两种混合函数取拟合更好的。 */
    private void fitShader(double top, double bottom) {
        Genie.Fit fit = Genie.fit(ws, cs, fitResult);
        // 矩阵退化（没有变形、每一行都一样）时保留原值，不跳。
        if (fit.blend != 0) {
            tW = Math.max(fit.topWidth, 1.0);
            bW = Math.max(fit.bottomWidth, 1.0);
            tCx = fit.topCenter;
            bCx = fit.bottomCenter;
            genieSign = fit.blend;
        }
        if (bottom <= top) {
            // 极薄的一帧（刚起步或刚落地）：退回窗口自身，避免除零。
            tW = Math.max(ws[0], 1.0);
            bW = tW;
            tCx = cs[0];
            bCx = tCx;
        }
    }

    /**
     * 着色器要的两行：{@code [wTop, cxTop, wBottom, cxBottom]}，宽度与中心偏移都以 {@link #rect}
     * 的宽度为单位。混合函数见 {@link #genieSign}。
     */
    public float[] genieShape() {
        double ew = rect.width();
        if (ew < 1.0) {
            shapeOut[0] = 1f;
            shapeOut[1] = 0f;
            shapeOut[2] = 1f;
            shapeOut[3] = 0f;
            return shapeOut;
        }
        double ecx = rect.centerX();
        shapeOut[0] = (float) (tW / ew);
        shapeOut[1] = (float) ((tCx - ecx) / ew);
        shapeOut[2] = (float) (bW / ew);
        shapeOut[3] = (float) ((bCx - ecx) / ew);
        return shapeOut;
    }

    /**
     * 逐行的几何，供「显示每一条」这类诊断视图把网格画出来。
     * {@code out} 长度至少 3·{@link #rows()}，依次填 cx、width、y（该行的位置）。
     * 画布给短了只画前几行，不越界 —— 诊断视图不该把演示页带崩。
     */
    public void rowGeometry(float[] out) {
        int n = Math.min(rows.length, out.length / 3);
        for (int i = 0; i < n; i++) {
            out[i * 3] = (float) cs[i];
            out[i * 3 + 1] = (float) ws[i];
            out[i * 3 + 2] = (float) ys[i];
        }
    }

    /**
     * 逐行的<b>速度</b>（px/s），与 {@link #rowGeometry} 一一对应：每行依次是
     * 中心 x 的速度、宽度的速度、中心 y 的速度。
     *
     * <p>给主机断言用：打断（{@link #interrupt}）必须保留每一行各自的位置<b>与速度</b>，
     * 只看 {@link #velocityY()}（窗口整体）看不出某一行掉速。
     */
    public void rowVelocity(float[] out) {
        int n = Math.min(rows.length, out.length / 3);
        for (int i = 0; i < n; i++) {
            Row r = rows[i];
            out[i * 3] = (float) r.cx.velocity();
            out[i * 3 + 1] = (float) r.w.velocity();
            out[i * 3 + 2] = (float) r.cy.velocity();
        }
    }

    /** 沿运动方向的仿射拉伸参数，写成 3×3 矩阵的分量顺序 {@code [MSCALE_X, MSKEW_X, MTRANS_X, ...]}。 */
    public boolean deformation(float[] out9) {
        float e = (float) strain.value();
        if (Math.abs(e) < 1e-3f) {
            return false;
        }
        double cx = window.centerX();
        double cy = window.centerY();
        double rad = Math.toRadians(-strainAngle);
        double cs = Math.cos(rad);
        double sn = Math.sin(rad);
        // R(-θ) · S(1+e, 1/(1+e)) · R(θ)，绕 (cx, cy)
        double s = 1.0 + e;
        double sy = 1.0 / s;
        double a = cs * cs * s + sn * sn * sy;
        double b = cs * sn * (s - sy);
        double d = sn * sn * s + cs * cs * sy;
        double tx = cx - a * cx - b * cy;
        double ty = cy - b * cx - d * cy;
        out9[0] = (float) a;
        out9[1] = (float) b;
        out9[2] = (float) tx;
        out9[3] = (float) b;
        out9[4] = (float) d;
        out9[5] = (float) ty;
        out9[6] = 0f;
        out9[7] = 0f;
        out9[8] = 1f;
        return true;
    }

    /**
     * 已静止，或在最近一次 evaluate 后窗口与 genie 的每条边都落在目标 {@code nearPx} 之内。
     *
     * <p>为什么还要第二个判据：一根弹簧可能在离目标几个 px 的地方以极慢的速度爬行半秒，
     * 这会把整段流程的收尾（以及桌面的触摸锁）一直拖着。
     */
    public boolean isSettled(MotionSpec spec) {
        boolean all = mid.settled(spec.epsilonPx, spec.epsilonRatio);
        if (all) {
            for (Row r : rows) {
                if (!r.settled(spec.epsilonPx, spec.epsilonRatio)) {
                    all = false;
                    break;
                }
            }
        }
        if (all) {
            return true;
        }
        double tw = mid.w.target() * sizeFactor;
        double th = tw * mid.ratio.target();
        double l = mid.cx.target() - tw / 2.0;
        double tp = mid.cy.target() - th / 2.0;
        double r = l + tw;
        double b = tp + th;
        return near(rect, l, tp, r, b, spec.nearPx) && near(window, l, tp, r, b, spec.nearPx);
    }

    private static boolean near(Rect f, double l, double t, double r, double b, double eps) {
        return Math.abs(f.left - l) < eps && Math.abs(f.right - r) < eps
                && Math.abs(f.top - t) < eps && Math.abs(f.bottom - b) < eps;
    }

    /** 全部弹簧停在目标上，{@link #rect} 落在目标矩形，无变形。 */
    public void snap() {
        version++;
        mid.snap();
        for (Row r : rows) {
            r.snap();
        }
        update();
        strain.snap();
    }

    /**
     * 整个状态的独立副本（每根弹簧、最近一次求值、拉伸），供另一线程求值：
     * 弹簧是闭式的，所以直到本对象再次改变方向（{@link #version}）之前它给出相同的矩形。
     */
    public WindowMotion copy() {
        WindowMotion m = new WindowMotion(rowCount);
        m.copyFrom(this);
        return m;
    }

    /** 把 {@code o} 的全部状态搬到本对象上（打断时把旧飞行的速度交给新飞行）。 */
    public void copyFrom(WindowMotion o) {
        version = o.version;
        mid = o.mid.copy();
        rows = new Row[o.rows.length];
        for (int i = 0; i < o.rows.length; i++) {
            rows[i] = o.rows[i].copy();
        }
        // 几何缓存跟着行数走，否则行数不同的副本一 evaluate 就越界。
        ensureGeometry(o.rows.length);
        System.arraycopy(o.ys, 0, ys, 0, o.ys.length);
        System.arraycopy(o.ws, 0, ws, 0, o.ws.length);
        System.arraycopy(o.cs, 0, cs, 0, o.cs.length);
        rect.set(o.rect);
        window.set(o.window);
        tCx = o.tCx;
        tW = o.tW;
        bCx = o.bCx;
        bW = o.bW;
        genieSign = o.genieSign;
        strain.set(o.strain);
        strainAngle = o.strainAngle;
        genieG = o.genieG;
        sizeFactor = o.sizeFactor;
        params = o.params;
    }

    /** 逐行几何缓存的长度必须等于网格行数 —— 不等就重建，否则 {@link #update()} 会越界。 */
    private void ensureGeometry(int n) {
        if (ys.length != n) {
            ys = new double[n];
            ws = new double[n];
            cs = new double[n];
        }
    }
}
