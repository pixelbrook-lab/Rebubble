package io.github.pixelbrooklab.bubblefix;

import android.util.Log;

import java.lang.reflect.Executable;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 经典 Xposed API 82-93 入口（经典 LSPosed v1.9.x、JingMatrix LSPosed 等）。
 */
public final class LegacyHookEntry implements IXposedHookLoadPackage {
    private static final String EXTRA_EARLY = "bubblefix_early";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !BubbleFixCore.TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        HookBridge bridge = new HookBridge() {
            @Override
            public void hook(Executable member, MethodCallback callback) {
                XposedBridge.hookMethod(member, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        Object[] args = param.args != null ? param.args : new Object[0];
                        CallFrame frame = new CallFrame(param.thisObject, args);
                        callback.before(frame);
                        if (frame.argsModified && param.args != null) {
                            System.arraycopy(frame.args, 0, param.args, 0, param.args.length);
                        }
                        if (frame.returnEarly) {
                            param.setObjectExtra(EXTRA_EARLY, Boolean.TRUE);
                            param.setResult(frame.result);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (param.hasThrowable() || Boolean.TRUE.equals(param.getObjectExtra(EXTRA_EARLY))) {
                            return;
                        }
                        Object[] args = param.args != null ? param.args : new Object[0];
                        CallFrame frame = new CallFrame(param.thisObject, args);
                        frame.result = param.getResult();
                        callback.after(frame);
                        if (frame.resultModified) {
                            param.setResult(frame.result);
                        }
                    }
                });
            }

            @Override
            public void log(int priority, String tag, String msg) {
                try {
                    XposedBridge.log(tag + ": " + msg);
                } catch (Throwable ignored) {
                }
                Log.println(priority, tag, msg);
            }
        };
        BubbleFixCore.getInstance().install(lpparam.classLoader, bridge, "legacy-xposed");
    }
}
