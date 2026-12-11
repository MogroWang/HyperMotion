package de.robv.android.xposed;

import java.lang.reflect.Member;

/**
 * 编译期桩：只为让模块代码对着 legacy Xposed API 编译。
 *
 * <p>这些 .class <b>不进 APK</b>（见 build.sh 里 dex 的文件白名单）—— 运行时由 Xposed /
 * LSPosed 在模块的父 classloader 里提供真身。这和 Gradle 里 {@code compileOnly} 依赖
 * api-82.jar 是同一件事。
 */
public final class XposedBridge {

    private XposedBridge() {
    }

    public static void log(String text) {
        throw new Stub();
    }

    public static void log(Throwable t) {
        throw new Stub();
    }

    public static XC_MethodHook.Unhook hookMethod(Member hookMethod, XC_MethodHook callback) {
        throw new Stub();
    }

    /** 桩专用的异常：一旦运行到桩体，说明打包错了（桩被塞进了 APK）。 */
    public static final class Stub extends RuntimeException {
        public Stub() {
            super("Xposed stub reached: the stub classes must not be packaged into the APK");
        }
    }
}
