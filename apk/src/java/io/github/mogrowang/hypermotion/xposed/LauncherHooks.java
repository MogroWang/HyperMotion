package io.github.mogrowang.hypermotion.xposed;

import android.graphics.Matrix;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.SurfaceControl;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import io.github.mogrowang.hypermotion.rt.HLog;
import io.github.mogrowang.hypermotion.rt.LayerWatch;
import io.github.mogrowang.hypermotion.rt.MotionRuntime;
import io.github.mogrowang.hypermotion.rt.Sf;

/**
 * 桌面进程里的 hook。
 *
 * <p>挂的东西只有三类，全部是<b>不依赖小米私有实现</b>的：
 *
 * <ol>
 *   <li>{@code SurfaceControl$Transaction} 的 setMatrix / setPosition / setAlpha —— 任何启动器
 *       都要经过它把窗口放到屏幕上。
 *   <li>{@code ViewRootImpl#dispatchInputEvent} —— 拿到精确到帧的松手时刻。
 *   <li>两个 HyperOS 3 的实名类（{@code GestureStubView}、{@code BaseRecentsImpl}），只做
 *       存活探针，证明注入生效、固件版本可辨。
 * </ol>
 *
 * <p>小米自己的过渡动画类（{@code LaunchAnimator} 一族）在这里<b>不挂</b>：它们的签名逐版本
 * 变化，硬挂上去只会带来「某个版本上静默失效」的结果。结构化接管留给
 * {@link Targets} 解析成功之后再说，见 docs/HYPEROS3.md。
 */
public final class LauncherHooks {

    private LauncherHooks() {
    }

    public static void install(HookEngine engine, MotionRuntime rt, Targets targets,
                               ClassLoader loader) {
        installTransactions(engine, rt, loader);
        installTouch(engine, rt);
        installProbes(engine, rt, targets);
    }

    // ---------------------------------------------------------------- 事务

    private static void installTransactions(HookEngine engine, final MotionRuntime rt,
                                            ClassLoader loader) {
        Class<?> txClass;
        try {
            txClass = Class.forName("android.view.SurfaceControl$Transaction", false, loader);
        } catch (Throwable t) {
            HLog.e("没有 SurfaceControl$Transaction，桌面上无法接管", t);
            return;
        }
        final LayerWatch watch = rt.layerWatch();

        // setMatrix(sc, matrix, float9)：窗口的位置与缩放主要走这里。
        try {
            final Method setMatrix = txClass.getMethod("setMatrix", SurfaceControl.class,
                    Matrix.class, float[].class);
            engine.hook(setMatrix, "Transaction.setMatrix", new HookEngine.HookBody() {
                @Override
                protected void onBefore(XC_MethodHook.MethodHookParam param) {
                    SurfaceControl sc = (SurfaceControl) param.args[0];
                    if (sc == null) {
                        return;
                    }
                    long id = Sf.layerId(sc);
                    long now = System.nanoTime();
                    Matrix m = (Matrix) param.args[1];
                    float[] f9 = (float[]) param.args[2];
                    watch.onMatrix(id, m, f9, now);

                    // 接管：把偏移叠上去。数组与矩阵都换成副本，调用方的对象不动。
                    if (watch.takeover() && watch.offset().active()) {
                        if (f9 != null) {
                            float[] copy = f9.clone();
                            if (watch.applyMatrix(id, copy, null)) {
                                param.args[2] = copy;
                            }
                        } else if (m != null) {
                            Matrix copy = new Matrix(m);
                            if (watch.applyMatrix(id, null, copy)) {
                                param.args[1] = copy;
                            }
                        }
                    }
                }
            });
        } catch (Throwable t) {
            HLog.v("没有 setMatrix(SurfaceControl, Matrix, float[])");
        }

        // setPosition(sc, x, y)：另一条常见路径。
        try {
            final Method setPosition = txClass.getMethod("setPosition", SurfaceControl.class,
                    float.class, float.class);
            engine.hook(setPosition, "Transaction.setPosition", new HookEngine.HookBody() {
                @Override
                protected void onBefore(XC_MethodHook.MethodHookParam param) {
                    SurfaceControl sc = (SurfaceControl) param.args[0];
                    if (sc == null) {
                        return;
                    }
                    long id = Sf.layerId(sc);
                    float x = (Float) param.args[1];
                    float y = (Float) param.args[2];
                    watch.onPosition(id, x, y, System.nanoTime());
                    float[] shifted = watch.applyPosition(x, y);
                    if (shifted != null) {
                        param.args[1] = shifted[0];
                        param.args[2] = shifted[1];
                    }
                }
            });
        } catch (Throwable t) {
            HLog.v("没有 setPosition(SurfaceControl, float, float)");
        }

        // setAlpha(sc, alpha)：窗口淡入淡出。
        try {
            final Method setAlpha = txClass.getMethod("setAlpha", SurfaceControl.class, float.class);
            engine.hook(setAlpha, "Transaction.setAlpha", new HookEngine.HookBody() {
                @Override
                protected void onBefore(XC_MethodHook.MethodHookParam param) {
                    SurfaceControl sc = (SurfaceControl) param.args[0];
                    if (sc == null) {
                        return;
                    }
                    float a = (Float) param.args[1];
                    watch.onAlpha(Sf.layerId(sc), a, System.nanoTime());
                }
            });
        } catch (Throwable t) {
            HLog.v("没有 setAlpha(SurfaceControl, float)");
        }
    }

    // ---------------------------------------------------------------- 触摸

    private static void installTouch(HookEngine engine, final MotionRuntime rt) {
        final boolean[] found = {false};
        // ViewRootImpl#dispatchInputEvent 自 API 16 起一直在，签名稳定。
        found[0] = engine.hookMethod("android.view.ViewRootImpl", "dispatchInputEvent",
                new Object[]{InputEvent.class}, "ViewRootImpl.dispatchInputEvent",
                new HookEngine.HookBody() {
                    @Override
                    protected void onBefore(XC_MethodHook.MethodHookParam param) {
                        Object e = param.args[0];
                        if (e instanceof MotionEvent) {
                            rt.touch().feed((MotionEvent) e, System.nanoTime());
                        }
                    }
                }, LauncherHooks.class.getClassLoader());
        if (!found[0]) {
            // 兜底：挂在 DecorView 上。噪声大一些，但拿得到同样的时间戳。
            engine.hookMethod("android.view.View", "dispatchTouchEvent",
                    new Object[]{MotionEvent.class}, "View.dispatchTouchEvent(",
                    new HookEngine.HookBody() {
                        @Override
                        protected void onBefore(XC_MethodHook.MethodHookParam param) {
                            Object e = param.args[0];
                            if (e instanceof MotionEvent) {
                                MotionEvent ev = (MotionEvent) e;
                                int act = ev.getActionMasked();
                                if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_UP
                                        || act == MotionEvent.ACTION_MOVE
                                        || act == MotionEvent.ACTION_CANCEL) {
                                    rt.touch().feed(ev, System.nanoTime());
                                }
                            }
                        }
                    }, LauncherHooks.class.getClassLoader());
        }
    }

    // ---------------------------------------------------------------- 探针

    private static void installProbes(HookEngine engine, final MotionRuntime rt, Targets targets) {
        Class<?> stub = targets.clazz("手势区（边缘返回）");
        if (stub != null) {
            Method m = Targets.method(stub, "shouldRedirectEvent", 1);
            if (m != null) {
                engine.hook(m, "GestureStubView.shouldRedirectEvent", new HookEngine.HookBody() {
                    @Override
                    protected void onBefore(XC_MethodHook.MethodHookParam param) {
                        // 只记一行：证明这个进程里的 HyperOS 手势区被我们看到了。
                        HLog.v("边缘返回手势区收到触摸");
                        rt.driver().poke();
                    }
                });
            }
        }
        Class<?> recents = targets.clazz("手势区初始化");
        if (recents != null) {
            Method m = Targets.method(recents, "initGestureStub", 0);
            if (m != null) {
                engine.hook(m, "BaseRecentsImpl.initGestureStub", new HookEngine.HookBody() {
                    @Override
                    protected void onAfter(XC_MethodHook.MethodHookParam param) {
                        HLog.i("HyperOS 手势区已初始化（注入存活）");
                    }
                });
            }
        }
    }
}
