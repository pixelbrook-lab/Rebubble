package io.github.pixelbrooklab.bubblefix;

import java.lang.reflect.Executable;

/**
 * 抹平现代 libxposed API (101+) 与经典 Xposed API (82-93) 的极简薄桥接接口。
 */
interface HookBridge {
    void hook(Executable member, MethodCallback callback);

    void log(int priority, String tag, String msg);

    interface MethodCallback {
        default void before(CallFrame frame) throws Throwable {
        }

        default void after(CallFrame frame) throws Throwable {
        }
    }

    final class CallFrame {
        final Object thisObject;
        final Object[] args;
        boolean argsModified;
        boolean returnEarly;
        boolean resultModified;
        Object result;

        CallFrame(Object thisObject, Object[] args) {
            this.thisObject = thisObject;
            this.args = args;
        }

        Object getArg(int index) {
            return (args != null && index >= 0 && index < args.length) ? args[index] : null;
        }

        void setArg(int index, Object value) {
            if (args != null && index >= 0 && index < args.length) {
                args[index] = value;
                argsModified = true;
            }
        }

        void returnEarly(Object value) {
            this.result = value;
            this.returnEarly = true;
            this.resultModified = true;
        }
    }
}
