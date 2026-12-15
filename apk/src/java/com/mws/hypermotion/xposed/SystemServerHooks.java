package com.mws.hypermotion.xposed;

import com.mws.hypermotion.rt.HLog;
import com.mws.hypermotion.rt.MotionRuntime;

/**
 * system_server 里的 hook。
 *
 * <p>两件事：
 * <ul>
 *   <li>{@code SurfaceControl$Transaction} 的写入点（见 {@link TransactionHooks}）。窗口的位置与
 *       缩放由窗口管理器在这里写，桌面进程只画自己的界面；作用域里没有 {@code system} 时，
 *       「打开应用」那段写入一次都看不到。</li>
 *   <li>触摸观察（{@link TouchHooks}）：InputManagerService 的 PointerEventDispatcher 是
 *       {@code InputEventReceiver}，monitor 通道收得到全屏触摸。挂它只是为了拿到 {@code ACTION_UP}
 *       的真实时刻，让这里写入的偏移能在松手那一帧起跳；纯旁路、异常吞掉。</li>
 * </ul>
 *
 * <p>仍然不碰任何小米的过渡类。改写与触摸拦截体里的异常一律吞掉并退回 {@code proceed()}，
 * 连续三次异常 {@link MotionRuntime#fail} 会把改写整个关掉。
 */
public final class SystemServerHooks {

    private SystemServerHooks() {
    }

    public static int install(Hooks hooks, ClassLoader loader) {
        MotionRuntime rt = MotionRuntime.get();
        if (rt == null) {
            HLog.w("system_server：运行时没起来，不注入");
            return 0;
        }
        int wrote = TransactionHooks.install(hooks, rt, loader);
        TouchHooks.install(hooks, rt);
        return wrote;
    }
}
