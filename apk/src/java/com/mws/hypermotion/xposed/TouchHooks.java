package com.mws.hypermotion.xposed;

import android.view.InputEvent;
import android.view.MotionEvent;

import io.github.libxposed.api.XposedInterface;
import com.mws.hypermotion.rt.HLog;
import com.mws.hypermotion.rt.MotionRuntime;

/**
 * 触摸观察的挂载（桌面与 system_server 共用）。
 *
 * <p>为什么挂 {@code InputEventReceiver.dispatchInputEvent(int, InputEvent)}：
 * Android 16 的输入链路是 native 收包 → {@code InputEventReceiver.dispatchInputEvent(int, InputEvent)}
 * → {@code onInputEvent} → {@code ViewRootImpl} 的 InputStage → {@code View.dispatchPointerEvent}。
 * 旧版挂的 {@code ViewRootImpl.dispatchInputEvent(InputEvent)} 虽然签名解析得到、hook 也能挂上，
 * 但它不在正常触摸路径上 —— 于是「挂上了」却一次都收不到，桌面进程的松手计数永远是 0。
 *
 * <p>system_server 也要挂：窗口管理器/InputManagerService 的 PointerEventDispatcher 就是一个
 * {@code InputEventReceiver}，monitor 通道会收到全屏触摸。这样 system_server 里写入侧的偏移
 * 也能在真正的 {@code ACTION_UP} 那一帧起跳，而不是等「写入停顿 80 ms」（那条路只在动画
 * 结束、速度已经降到 0 附近时才成立，推断不出要交接的速度）。
 *
 * <p>失败即降级：主路径挂不上就退回 {@code View.dispatchTouchEvent}（同一事件经过多级 View
 * 会重复出现，由 {@code TouchTrace.feed} 去重）；再挂不上只记一行，写入侧推断仍保留。
 */
final class TouchHooks {

    private TouchHooks() {
    }

    /** @return 挂上的触摸观察点数（0 表示主路径与兜底都没挂上） */
    static int install(Hooks hooks, final MotionRuntime rt) {
        boolean ok = hooks.hookMethod("android.view.InputEventReceiver",
                ClassLoader.getSystemClassLoader(), "dispatchInputEvent",
                new Class<?>[]{int.class, InputEvent.class}, "inputreceiver.dispatch",
                "InputEventReceiver.dispatchInputEvent", new Hooks.Body() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        // 参数是 (seq, InputEvent)；只关心 MotionEvent，其余原样放行。
                        Object e = chain.getArg(1);
                        if (e instanceof MotionEvent) {
                            rt.touch().feed((MotionEvent) e, System.nanoTime());
                        }
                        return chain.proceed();
                    }
                });
        if (ok) {
            HLog.i("触摸观察：InputEventReceiver.dispatchInputEvent 已挂");
            return 1;
        }
        boolean fb = hooks.hookMethod("android.view.View", ClassLoader.getSystemClassLoader(),
                "dispatchTouchEvent", new Class<?>[]{MotionEvent.class}, "view.touch",
                "View.dispatchTouchEvent", new Hooks.Body() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object e = chain.getArg(0);
                        if (e instanceof MotionEvent) {
                            MotionEvent ev = (MotionEvent) e;
                            int act = ev.getActionMasked();
                            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_UP
                                    || act == MotionEvent.ACTION_MOVE
                                    || act == MotionEvent.ACTION_CANCEL) {
                                rt.touch().feed(ev, System.nanoTime());
                            }
                        }
                        return chain.proceed();
                    }
                });
        if (fb) {
            HLog.i("触摸观察：回退到 View.dispatchTouchEvent");
            return 1;
        }
        HLog.w("触摸观察没挂上：松手只能靠写入停顿推断");
        return 0;
    }
}
