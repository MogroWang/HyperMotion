package io.github.mogrowang.hypermotion.xposed;

import android.os.Build;

import io.github.mogrowang.hypermotion.rt.HLog;
import io.github.mogrowang.hypermotion.rt.MotionRuntime;

/**
 * system_server 里的 hook。
 *
 * <p>目前什么都不改，只打印一行环境信息。理由：system_server 里出问题要重启整台机器，而这一版
 * 需要的功能（读触摸、写图层）都已经在桌面进程里拿到了。
 *
 * <p>这里留着的意义是记录「我们连 system_server 都注入了，但没有动它」—— 排查时能区分
 * 「没注入」和「注入了但没做事」。
 */
public final class FrameworkHooks {

    private FrameworkHooks() {
    }

    public static void install(HookEngine engine, MotionRuntime rt, Targets targets,
                               ClassLoader loader) {
        HLog.i("system_server 注入（只读）：Android " + Build.VERSION.SDK_INT
                + "，HyperOS " + rt.hyperOsVersion());
    }
}
