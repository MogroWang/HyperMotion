package io.github.mogrowang.hypermotion.xposed;

import java.lang.reflect.Member;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import io.github.mogrowang.hypermotion.rt.HLog;

/**
 * 装 hook 时唯一允许的写法：先试，失败就记一笔，不抛。
 *
 * <p>文章里说得很直白：注入到别人进程里的代码，出错时要能<i>降级</i>而不是把对方带崩。
 * 一个 try/catch 的边界就是这条线 —— 装不上就少一个功能，装上了但跑出错由各 hook 内部的
 * 守卫负责，两者都不影响系统本身的动画。
 */
public final class HookEngine {

    private int installed;
    private int failed;

    public int installed() {
        return installed;
    }

    public int failed() {
        return failed;
    }

    /** 挂一个成员，返回是否成功。 */
    public boolean hook(Member member, String label, HookBody body) {
        if (member == null) {
            failed++;
            HLog.w("跳过 " + label + "：成员不存在");
            return false;
        }
        try {
            XposedBridge.hookMethod(member, body);
            installed++;
            HLog.i("已挂 " + label);
            return true;
        } catch (Throwable t) {
            failed++;
            HLog.e("挂 " + label + " 失败", t);
            return false;
        }
    }

    /** 挂一个方法，body 里自己决定 before / after。 */
    public boolean hookMethod(String className, String methodName, Object[] paramTypes,
                              String label, HookBody body, ClassLoader loader) {
        try {
            Class<?> c = Class.forName(className, false, loader);
            Member m = c.getDeclaredMethod(methodName, (Class<?>[]) paramTypes);
            return hook(m, label, body);
        } catch (Throwable t) {
            failed++;
            HLog.v("找不到 " + className + "#" + methodName + "（" + t.getClass().getSimpleName() + "）");
            return false;
        }
    }

    public String report() {
        return "hook 成功 " + installed + "，跳过 " + failed;
    }

    /** 带守卫的 hook 体：任何异常都吞掉并计数，绝不让它冒到目标进程里。 */
    public abstract static class HookBody extends XC_MethodHook {

        private int failures;

        @Override
        protected final void beforeHookedMethod(MethodHookParam param) {
            try {
                onBefore(param);
            } catch (Throwable t) {
                onFailure(t);
            }
        }

        @Override
        protected final void afterHookedMethod(MethodHookParam param) {
            try {
                onAfter(param);
            } catch (Throwable t) {
                onFailure(t);
            }
        }

        protected void onBefore(MethodHookParam param) throws Throwable {
        }

        protected void onAfter(MethodHookParam param) throws Throwable {
        }

        private void onFailure(Throwable t) {
            failures++;
            // 前三次记全，之后就只计数：一个坏 hook 每帧报错会把日志刷爆。
            if (failures <= 3) {
                HLog.e("hook 体内异常（第 " + failures + " 次）", t);
            }
        }

        public int failures() {
            return failures;
        }
    }

    /** 名字 + 参数个数的宽松解析：混淆会让参数类型不可知，但个数通常还在。 */
    public static Member loose(Class<?> c, String name, int params) {
        if (c == null) {
            return null;
        }
        try {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == params) {
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
