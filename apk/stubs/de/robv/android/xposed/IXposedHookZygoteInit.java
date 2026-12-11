package de.robv.android.xposed;

/** 编译期桩，见 {@link XposedBridge}。 */
public interface IXposedHookZygoteInit {

    void initZygote(StartupParam startupParam) throws Throwable;

    final class StartupParam {
        public String modulePath;
        public boolean startsSystemServer;
    }
}
