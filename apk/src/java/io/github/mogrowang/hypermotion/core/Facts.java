package io.github.mogrowang.hypermotion.core;

/**
 * 各模块只报告<b>事实</b>，不直接设定目标。
 *
 * <p>这是整套设计里最容易做错的一处。如果每个模块都能直接写「桌面缩放应该是 0.85」，那么
 * 一个应用关闭过程中又点开另一个应用时，谁写谁的值取决于时序。所以模块只说「系统处于何种
 * 状态」「手势进行到哪一步」「有哪些窗口正在飞」，由一张按优先级排列的规则表把它们映射成
 * 各通道的目标。
 *
 * <p>同时这也是「不以单一的当前阶段描述整个系统」的实现：状态被划分为相互独立的部分 ——
 * 系统状态、手势、以及每个飞行中的窗口各自的一份 {@link FlightRecord}。当一个窗口正在关闭、
 * 另一个正在打开、手指又再次按下时，不存在某一个阶段变量能表示它。
 */
public final class Facts {

    /** 系统状态：互相独立的一维，不与手势、飞行混在一起。 */
    public enum State {
        /** 桌面在前台，无过渡。 */
        IDLE,
        /** 应用在前台。 */
        APP,
        /** 正在回到桌面（手指仍按着或刚松开）。 */
        GOING_HOME,
        /** 最近任务可见。 */
        RECENTS
    }

    public State state = State.IDLE;

    /** 手指是否按在屏幕上。 */
    public boolean gestureActive;
    /** 手势进度：0 = 应用全屏，1 = 完全回到桌面。 */
    public double gestureProgress;
    /** 手指是否已停住（滞回判定，不是逐帧原始判定）。 */
    public boolean gesturePaused;

    /** 正在打开的应用窗口数。 */
    public int windowsOpening;
    /** 正在关闭（飞回图标）的窗口数。 */
    public int windowsClosing;

    /** 最近任务卡片是否正在展开。 */
    public boolean recentsExpanding;
    /** 抽屉是否展开。 */
    public boolean drawerOpen;

    public void reset() {
        state = State.IDLE;
        gestureActive = false;
        gestureProgress = 0.0;
        gesturePaused = false;
        windowsOpening = 0;
        windowsClosing = 0;
        recentsExpanding = false;
        drawerOpen = false;
    }

    @Override
    public String toString() {
        return "Facts(" + state + ", gesture=" + (gestureActive ? "on" : "off")
                + " p=" + String.format("%.2f", gestureProgress)
                + (gesturePaused ? " paused" : "")
                + ", open=" + windowsOpening + ", close=" + windowsClosing
                + (recentsExpanding ? ", recents" : "") + (drawerOpen ? ", drawer" : "") + ")";
    }
}
