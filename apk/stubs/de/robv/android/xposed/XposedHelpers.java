package de.robv.android.xposed;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;

/** 编译期桩，见 {@link XposedBridge}。只声明模块实际用到的那些。 */
public final class XposedHelpers {

    private XposedHelpers() {
    }

    public static Class<?> findClass(String className, ClassLoader loader) {
        throw new XposedBridge.Stub();
    }

    public static Class<?> findClassIfExists(String className, ClassLoader loader) {
        throw new XposedBridge.Stub();
    }

    public static Field findField(Class<?> clazz, String fieldName) {
        throw new XposedBridge.Stub();
    }

    public static Field findFieldIfExists(Class<?> clazz, String fieldName) {
        throw new XposedBridge.Stub();
    }

    public static Object getObjectField(Object obj, String fieldName) {
        throw new XposedBridge.Stub();
    }

    public static int getIntField(Object obj, String fieldName) {
        throw new XposedBridge.Stub();
    }

    public static float getFloatField(Object obj, String fieldName) {
        throw new XposedBridge.Stub();
    }

    public static boolean getBooleanField(Object obj, String fieldName) {
        throw new XposedBridge.Stub();
    }

    public static void setObjectField(Object obj, String fieldName, Object value) {
        throw new XposedBridge.Stub();
    }

    public static void setIntField(Object obj, String fieldName, int value) {
        throw new XposedBridge.Stub();
    }

    public static void setBooleanField(Object obj, String fieldName, boolean value) {
        throw new XposedBridge.Stub();
    }

    public static Method findMethodExact(Class<?> clazz, String methodName, Object... parameterTypes) {
        throw new XposedBridge.Stub();
    }

    public static Method findMethodExactIfExists(Class<?> clazz, String methodName,
                                                Object... parameterTypes) {
        throw new XposedBridge.Stub();
    }

    public static Set<Method> findMethodsByName(Class<?> clazz, String methodName) {
        throw new XposedBridge.Stub();
    }

    public static Object callMethod(Object obj, String methodName, Object... args) {
        throw new XposedBridge.Stub();
    }

    public static Object callStaticMethod(Class<?> clazz, String methodName, Object... args) {
        throw new XposedBridge.Stub();
    }

    public static Object newInstance(Class<?> clazz, Object... args) {
        throw new XposedBridge.Stub();
    }

    public static Constructor<?> findConstructorExact(Class<?> clazz, Object... parameterTypes) {
        throw new XposedBridge.Stub();
    }

    public static Object getAdditionalInstanceField(Object obj, String key) {
        throw new XposedBridge.Stub();
    }

    public static Object setAdditionalInstanceField(Object obj, String key, Object value) {
        throw new XposedBridge.Stub();
    }
}
