package de.robv.android.xposed;

import java.io.File;
import java.util.Map;
import java.util.Set;

/**
 * 编译期桩，见 {@link XposedBridge}。
 *
 * <p>跨进程读设置靠它：模块的设置写在模块自己的 SharedPreferences 里，LSPosed 在模块声明
 * {@code xposedsharedprefs=true} 时把该文件置为世界可读，注入到别的进程的代码于是能读到。
 */
public final class XSharedPreferences implements android.content.SharedPreferences {

    public XSharedPreferences(String packageName, String prefFileName) {
    }

    public XSharedPreferences(File prefFile) {
    }

    public XSharedPreferences(String packageName) {
    }

    public void reload() {
    }

    public boolean hasFileChanged() {
        return false;
    }

    public void makeWorldReadable() {
    }

    public Map<String, ?> getAll() {
        throw new XposedBridge.Stub();
    }

    public String getString(String key, String defValue) {
        return defValue;
    }

    public Set<String> getStringSet(String key, Set<String> defValues) {
        return defValues;
    }

    public int getInt(String key, int defValue) {
        return defValue;
    }

    public long getLong(String key, long defValue) {
        return defValue;
    }

    public float getFloat(String key, float defValue) {
        return defValue;
    }

    public boolean getBoolean(String key, boolean defValue) {
        return defValue;
    }

    public boolean contains(String key) {
        return false;
    }

    public Editor edit() {
        throw new XposedBridge.Stub();
    }

    public void registerOnSharedPreferenceChangeListener(
            OnSharedPreferenceChangeListener listener) {
    }

    public void unregisterOnSharedPreferenceChangeListener(
            OnSharedPreferenceChangeListener listener) {
    }
}
