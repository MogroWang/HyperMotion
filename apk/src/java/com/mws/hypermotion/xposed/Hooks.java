package com.mws.hypermotion.xposed;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import com.mws.hypermotion.rt.HLog;
import com.mws.hypermotion.rt.MotionRuntime;

/**
 * 装 hook 时唯一允许的写法：先试，失败就记一笔，不抛。
 *
 * <p>API 102 的拦截是「链」：想改参数就 {@code chain.proceed(newArgs)}，否则
 * {@code chain.proceed()} 原样放行。所以这里的包装只做一件事 —— 把拦截体里任何异常吞掉并
 * 计数，最坏情况下退回 {@code proceed()}，注入进别人的进程不至于把对方带崩。
 */
public final class Hooks {

    /** 拦截体。返回值即该方法的返回值。 */
    public interface Body {
        Object intercept(XposedInterface.Chain chain) throws Throwable;
    }

    private final XposedModule module;
    private final MotionRuntime rt;
    private final Targets targets;
    private int installed;
    private int skipped;
    private int failed;

    public Hooks(XposedModule module, MotionRuntime rt, Targets targets) {
        this.module = module;
        this.rt = rt;
        this.targets = targets;
    }

    /**
     * 装 hook。返回<b>真正挂上的写入点数</b> —— 「注入了」与「有一处会改图层」是两件事，
     * 调用方据此决定要不要留着重试的机会。
     */
    public int install(ClassLoader loader) {
        switch (rt.kind()) {
            case LAUNCHER:
                return LauncherHooks.install(this, targets, loader);
            case SYSTEM_UI:
                return SystemUiHooks.install(this, targets, loader);
            case SYSTEM_SERVER:
                return SystemServerHooks.install(this, loader);
            default:
                return 0;
        }
    }

    /** 真正挂上的 hook 数量（含触摸、探针）。 */
    public int installed() {
        return installed;
    }

    /** 挂一个成员。id 用于「同一方法上换实现」，它必须有意义且稳定。 */
    public boolean hook(Executable e, String id, String label, final Body body) {
        if (e == null) {
            skipped++;
            HLog.w("跳过 " + label + "：成员不存在");
            return false;
        }
        try {
            module.hook(e).setId(id).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        return body.intercept(chain);
                    } catch (Throwable t) {
                        failed++;
                        if (failed <= 3) {
                            HLog.e("拦截体异常（第 " + failed + " 次）：" + chain.getExecutable(), t);
                        }
                        if (failed >= 3) {
                            rt.fail("拦截体连续异常", t);
                            return chain.proceed();
                        }
                        return chain.proceed();
                    }
                }
            });
            installed++;
            HLog.i("已挂 " + label);
            return true;
        } catch (Throwable t) {
            skipped++;
            HLog.e("挂 " + label + " 失败", t);
            return false;
        }
    }

    /** 按类名 + 方法名 + 参数类型挂。找不到返回 false，不抛。 */
    public boolean hookMethod(String className, ClassLoader loader, String name,
                              Class<?>[] params, String id, String label, Body body) {
        try {
            Class<?> c = Class.forName(className, false, loader);
            Method m = c.getDeclaredMethod(name, params);
            return hook(m, id, label, body);
        } catch (Throwable t) {
            skipped++;
            HLog.v("找不到 " + className + "#" + name + "（" + t.getClass().getSimpleName() + "）");
            return false;
        }
    }

    public String report() {
        return "hook 成功 " + installed + "，跳过 " + skipped + "，拦截体异常 " + failed;
    }
}
