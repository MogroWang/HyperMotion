package de.robv.android.xposed;

import java.lang.reflect.Member;

/** 编译期桩，见 {@link XposedBridge}。 */
public abstract class XC_MethodHook {

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    }

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    }

    public static final class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;
        private Object result;
        private Throwable throwable;
        public boolean returnEarly;

        public Object getResult() {
            return result;
        }

        public void setResult(Object result) {
            this.result = result;
            this.returnEarly = true;
        }

        public Throwable getThrowable() {
            return throwable;
        }

        public void setThrowable(Throwable t) {
            this.throwable = t;
            this.returnEarly = true;
        }

        public boolean hasThrowable() {
            return throwable != null;
        }
    }

    public static final class Unhook {
        private final Member member;

        public Unhook(Member member) {
            this.member = member;
        }

        public Member getHookedMethod() {
            return member;
        }

        public void unhook() {
        }
    }
}
