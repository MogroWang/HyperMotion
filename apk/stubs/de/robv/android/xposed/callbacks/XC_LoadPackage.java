package de.robv.android.xposed.callbacks;

/** 编译期桩，见 {@link de.robv.android.xposed.XposedBridge}。 */
public final class XC_LoadPackage {

    private XC_LoadPackage() {
    }

    public static final class LoadPackageParam {
        public String packageName;
        public String processName;
        public ClassLoader classLoader;
        public android.content.pm.ApplicationInfo appInfo;
        public boolean isFirstApplication;
    }
}
