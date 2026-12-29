package io.github.pixelbrooklab.bubblefix;

import android.util.Log;

import java.lang.reflect.Executable;
import java.util.List;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 现代 libxposed API 101/102 入口（Vector、现代 LSPosed 等）。
 */
public final class ModernHookEntry extends XposedModule {
    public ModernHookEntry() {
        super();
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!BubbleFixCore.TARGET_PKG.equals(param.getPackageName())) {
            return;
        }
        HookBridge bridge = new HookBridge() {
            @Override
            public void hook(Executable member, MethodCallback callback) {
                ModernHookEntry.this.hook(member).intercept(chain -> {
                    List<Object> argList = chain.getArgs();
                    Object[] args = argList != null ? argList.toArray(new Object[0]) : new Object[0];
                    CallFrame frame = new CallFrame(chain.getThisObject(), args);
                    callback.before(frame);
                    if (frame.returnEarly) {
                        return frame.result;
                    }
                    frame.result = frame.argsModified ? chain.proceed(frame.args) : chain.proceed();
                    callback.after(frame);
                    return frame.result;
                });
            }

            @Override
            public void log(int priority, String tag, String msg) {
                try {
                    ModernHookEntry.this.log(priority, tag, msg);
                } catch (Throwable ignored) {
                }
                Log.println(priority, tag, msg);
            }
        };
        BubbleFixCore.getInstance().install(param.getClassLoader(), bridge, "libxposed");
    }
}
