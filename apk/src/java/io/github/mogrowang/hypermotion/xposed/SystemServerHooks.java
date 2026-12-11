package io.github.mogrowang.hypermotion.xposed;

import io.github.mogrowang.hypermotion.rt.HLog;
import io.github.mogrowang.hypermotion.rt.MotionRuntime;

/**
 * system_server 里的 hook。
 *
 * <p>只挂一件事：{@code SurfaceControl$Transaction} 的那四个写入点（见 {@link TransactionHooks}）。
 * 原因是结构性的 —— 窗口的位置与缩放由窗口管理器在这里写，桌面进程只画自己的界面。
 * 作用域里没有 {@code system} 时，「打开应用」这段写入一次都看不到，模块的接管与偏移都无从下手。
 *
 * <p>刻意不挂任何别的东西：system_server 里出问题要重启整机，所以这里连触摸都不碰，
 * 也不去猜小米的过渡类。改写本身仍然走「失败即降级」：拦截体里的异常一律吞掉并退回
 * {@code proceed()}，连续三次异常 {@link MotionRuntime#fail} 会把改写整个关掉。
 */
public final class SystemServerHooks {

    private SystemServerHooks() {
    }

    public static void install(Hooks hooks, ClassLoader loader) {
        MotionRuntime rt = MotionRuntime.get();
        if (rt == null) {
            HLog.w("system_server：运行时没起来，不注入");
            return;
        }
        TransactionHooks.install(hooks, rt, loader);
    }
}
