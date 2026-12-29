package io.github.pixelbrooklab.bubblefix;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Process;
import android.os.UserHandle;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 跨 ROM 通用 Android 13-16 SystemUI 通知气泡白屏修复引擎（零写死匿名类/Lambda 编号）。
 *
 * 四大 AOSP 稳定公开锚点：
 * 1) BubbleController.<init>：自动捕获控制器实例、Context、BubbleData 及自适应参数顺序的 removeBubble；
 * 2) Bubble.setEntry：缓存原始 Intent，并按运行时实际类型动态 Hook PendingIntent$CancelListener.onCanceled；
 * 3) TaskView.startActivity：统一守门传统气泡栈与 BubbleBar，同步探活死 PI 并在同包安全边界内升级防 BAL 102；
 * 4) NotifPipeline.addCollectionListener：动态捕获 BubblesManager 通知监听器，阻止 force-stop 触发 REASON_PACKAGE_CHANGED(5) 误杀。
 */
final class BubbleFixCore {
    static final String TAG = "BubbleFix";
    static final String TARGET_PKG = "com.android.systemui";
    private static final String VERSION = "2.0.0";
    private static final int DISMISS_INVALID_INTENT = 10;
    private static final int REASON_PACKAGE_CHANGED = 5;
    private static final int PI_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE;
    private static final int MAX_CACHE_SIZE = 128;

    private static final BubbleFixCore INSTANCE = new BubbleFixCore();
    private static final Executor DIRECT_EXECUTOR = Runnable::run;

    private final AtomicBoolean installed = new AtomicBoolean(false);
    private final AtomicInteger reqCodeSeq = new AtomicInteger(0x42460001);
    private final ConcurrentHashMap<String, Integer> keyToReqCode = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Intent> keyToIntentCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, WeakReference<Object>> keyToBubbleRef = new ConcurrentHashMap<>();
    private final Set<Class<?>> hookedCancelListenerClasses = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<Class<?>> hookedBmListenerClasses = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private volatile HookBridge bridge;
    private volatile Object controllerRef;

    // Framework 反射缓存
    private Class<?> cancelListenerIfc;
    private Method mPiGetIntent;
    private Method mPiGetTarget;
    private Method mPiAddCancelListener;
    private Method mPiRemoveCancelListener;
    private Method mPiUnregisterCancelListener;
    private Constructor<PendingIntent> cPiFromTarget;
    private Object noopCancelListener;
    private Method mCreateContextAsUser;
    private Method mPiGetActivityAsUser;
    private Field fPiCancelListerInfo;
    private Field fCancelInfoCanceled;

    // WM Shell 稳定类与字段反射缓存
    private Class<?> bubbleCls;
    private Field fBubbleKey;
    private Field fBubblePkg;
    private Field fBubbleUser;
    private Field fBubblePi;
    private Field fBubblePiCanceled;
    private Field fBubblePiCancelListener;
    private Field fBubbleExpandedView;
    private Field fBubbleBarExpandedView;
    private Field fBubbleTaskView;
    private Field fBubbleType;
    private Method mBubbleHasMetadataShortcutId;
    private Method mBubbleIsNote;

    private Field fControllerContext;
    private Field fControllerBubbleData;
    private Method mControllerRemoveBubble;
    private boolean removeBubbleIntFirst;

    private Field fBubbleDataBubbles;
    private Field fBubbleDataOverflow;
    private Field fBubbleDataPending;

    private Field fExpTaskView;
    private Field fExpPi;
    private Field fTaskViewTaskController;
    private Field fTaskViewTaskControllerContext;
    private Field fBubbleTaskViewInner;
    private Field fBarExpandedViewListener;
    private Field fBarListenerPi;

    // BubblesManager 反射缓存
    private Class<?> bubblesManagerCls;
    private Field fBmContext;
    private Method mNotifEntryGetSbn;
    private Field fNotifEntrySbn;

    private BubbleFixCore() {
    }

    static BubbleFixCore getInstance() {
        return INSTANCE;
    }

    void install(ClassLoader cl, HookBridge hookBridge, String engineName) {
        if (cl == null || hookBridge == null) {
            return;
        }
        Class<?> loadedBubble;
        try {
            loadedBubble = cl.loadClass("com.android.wm.shell.bubbles.Bubble");
        } catch (ClassNotFoundException e) {
            // 跳过 SystemUI 加载的非主包插件 ClassLoader
            return;
        }
        if (!installed.compareAndSet(false, true)) {
            return;
        }
        this.bridge = hookBridge;
        this.bubbleCls = loadedBubble;

        try {
            initFrameworkReflection();
            initShellReflection(cl);

            int ctrlHooks = hookBubbleControllerConstructors(cl);
            boolean setEntryHooked = hookBubbleSetEntry();
            int taskViewHooks = hookTaskViewStartActivity(cl);
            boolean notifHooked = hookBubblesManagerRemoval(cl);

            log(Log.INFO, "Installed universal hooks v" + VERSION
                    + " (engine=" + engineName
                    + ", ctrl=" + ctrlHooks
                    + ", setEntry=" + setEntryHooked
                    + ", taskView=" + taskViewHooks
                    + ", bmGuard=" + notifHooked + ")");
        } catch (Throwable t) {
            installed.set(false);
            log(Log.ERROR, "Failed to install universal hooks: " + t);
        }
    }

    private void initFrameworkReflection() throws Exception {
        mPiGetIntent = PendingIntent.class.getDeclaredMethod("getIntent");
        mPiGetIntent.setAccessible(true);

        mPiGetTarget = PendingIntent.class.getDeclaredMethod("getTarget");
        mPiGetTarget.setAccessible(true);

        cancelListenerIfc = Class.forName("android.app.PendingIntent$CancelListener");

        mPiUnregisterCancelListener = methodOpt(PendingIntent.class, "unregisterCancelListener", cancelListenerIfc);
        mPiAddCancelListener = methodOpt(PendingIntent.class, "addCancelListener", Executor.class, cancelListenerIfc);
        mPiRemoveCancelListener = methodOpt(PendingIntent.class, "removeCancelListener", cancelListenerIfc);

        try {
            Class<?> iIntentSenderCls = Class.forName("android.content.IIntentSender");
            cPiFromTarget = PendingIntent.class.getDeclaredConstructor(iIntentSenderCls);
            cPiFromTarget.setAccessible(true);
        } catch (Throwable ignored) {
            cPiFromTarget = null;
        }

        noopCancelListener = Proxy.newProxyInstance(
                cancelListenerIfc.getClassLoader(),
                new Class<?>[]{cancelListenerIfc},
                (proxy, method, args) -> {
                    String mName = method.getName();
                    if ("hashCode".equals(mName)) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(mName)) {
                        return args != null && args.length == 1 && proxy == args[0];
                    }
                    if ("toString".equals(mName)) {
                        return "BubbleFixNoopCancelListener";
                    }
                    return null;
                });

        mCreateContextAsUser = methodOpt(Context.class, "createContextAsUser", UserHandle.class, int.class);
        mPiGetActivityAsUser = methodOpt(
                PendingIntent.class, "getActivityAsUser",
                Context.class, int.class, Intent.class, int.class, android.os.Bundle.class, UserHandle.class);

        try {
            fPiCancelListerInfo = PendingIntent.class.getDeclaredField("mCancelListerInfo");
            fPiCancelListerInfo.setAccessible(true);
            Class<?> cancelInfoCls = Class.forName("android.app.PendingIntent$CancelListerInfo");
            fCancelInfoCanceled = cancelInfoCls.getDeclaredField("mCanceled");
            fCancelInfoCanceled.setAccessible(true);
        } catch (Throwable ignored) {
            fPiCancelListerInfo = null;
            fCancelInfoCanceled = null;
        }
    }

    private void initShellReflection(ClassLoader cl) throws Exception {
        fBubbleKey = field(bubbleCls, "mKey");
        fBubblePkg = field(bubbleCls, "mPackageName");
        fBubbleUser = field(bubbleCls, "mUser");
        fBubblePi = field(bubbleCls, "mPendingIntent");
        fBubblePiCanceled = field(bubbleCls, "mPendingIntentCanceled");
        fBubblePiCancelListener = fieldByNameOrType(bubbleCls, "mPendingIntentCancelListener", cancelListenerIfc);
        fBubbleExpandedView = fieldOpt(bubbleCls, "mExpandedView");
        fBubbleBarExpandedView = fieldOpt(bubbleCls, "mBubbleBarExpandedView");
        fBubbleTaskView = fieldOpt(bubbleCls, "mBubbleTaskView");
        fBubbleType = fieldOpt(bubbleCls, "mType");
        mBubbleHasMetadataShortcutId = methodOpt(bubbleCls, "hasMetadataShortcutId");
        mBubbleIsNote = methodOpt(bubbleCls, "isNote");

        Class<?> expViewCls = classOpt(cl, "com.android.wm.shell.bubbles.BubbleExpandedView");
        if (expViewCls != null) {
            fExpTaskView = fieldOpt(expViewCls, "mTaskView");
            fExpPi = fieldOpt(expViewCls, "mPendingIntent");
        }

        Class<?> taskViewCls = classOpt(cl, "com.android.wm.shell.taskview.TaskView");
        Class<?> tvTaskCtrlCls = classOpt(cl, "com.android.wm.shell.taskview.TaskViewTaskController");
        if (taskViewCls != null) {
            fTaskViewTaskController = fieldByNameOrType(taskViewCls, "mTaskViewTaskController", tvTaskCtrlCls);
        }
        if (tvTaskCtrlCls != null) {
            fTaskViewTaskControllerContext = fieldByNameOrType(tvTaskCtrlCls, "mContext", Context.class);
        }

        Class<?> bubbleTaskViewCls = classOpt(cl, "com.android.wm.shell.bubbles.BubbleTaskView");
        if (bubbleTaskViewCls != null) {
            fBubbleTaskViewInner = fieldByNameOrType(bubbleTaskViewCls, "taskView", taskViewCls);
        }

        Class<?> barExpCls = classOpt(cl, "com.android.wm.shell.bubbles.bar.BubbleBarExpandedView");
        Class<?> barListenerCls = classOpt(cl, "com.android.wm.shell.bubbles.BubbleTaskViewListener");
        if (barExpCls != null && barListenerCls != null) {
            fBarExpandedViewListener = fieldByNameOrType(barExpCls, "mBubbleTaskViewListener", barListenerCls);
            fBarListenerPi = fieldOpt(barListenerCls, "mPendingIntent");
        }

        Class<?> bubbleDataCls = classOpt(cl, "com.android.wm.shell.bubbles.BubbleData");
        if (bubbleDataCls != null) {
            fBubbleDataBubbles = fieldOpt(bubbleDataCls, "mBubbles");
            fBubbleDataOverflow = fieldOpt(bubbleDataCls, "mOverflowBubbles");
            fBubbleDataPending = fieldOpt(bubbleDataCls, "mPendingBubbles");
        }
    }

    private int hookBubbleControllerConstructors(ClassLoader cl) {
        Class<?> ctrlCls = classOpt(cl, "com.android.wm.shell.bubbles.BubbleController");
        if (ctrlCls == null) {
            return 0;
        }
        Class<?> bubbleDataCls = classOpt(cl, "com.android.wm.shell.bubbles.BubbleData");
        fControllerContext = fieldByNameOrType(ctrlCls, "mContext", Context.class);
        fControllerBubbleData = fieldByNameOrType(ctrlCls, "mBubbleData", bubbleDataCls);

        // 兼容不同 Android 版本中 BubbleController.removeBubble 的参数顺序差异
        for (Method m : ctrlCls.getDeclaredMethods()) {
            if (!"removeBubble".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 2 && pt[0] == int.class && pt[1] == String.class) {
                m.setAccessible(true);
                mControllerRemoveBubble = m;
                removeBubbleIntFirst = true;
                break;
            }
            if (pt.length == 2 && pt[0] == String.class && pt[1] == int.class) {
                m.setAccessible(true);
                mControllerRemoveBubble = m;
                removeBubbleIntFirst = false;
                break;
            }
        }

        int count = 0;
        for (Constructor<?> ctor : ctrlCls.getDeclaredConstructors()) {
            ctor.setAccessible(true);
            bridge.hook(ctor, new HookBridge.MethodCallback() {
                @Override
                public void after(HookBridge.CallFrame frame) {
                    if (frame.thisObject != null) {
                        controllerRef = frame.thisObject;
                    }
                }
            });
            count++;
        }
        return count;
    }

    private boolean hookBubbleSetEntry() {
        Method target = null;
        for (Method m : bubbleCls.getDeclaredMethods()) {
            if ("setEntry".equals(m.getName()) && m.getParameterCount() == 1) {
                m.setAccessible(true);
                target = m;
                break;
            }
        }
        if (target == null) {
            return false;
        }
        bridge.hook(target, new HookBridge.MethodCallback() {
            @Override
            public void after(HookBridge.CallFrame frame) {
                onBubbleSetEntry(frame.thisObject);
            }
        });
        return true;
    }

    private void onBubbleSetEntry(Object bubble) {
        if (bubble == null) {
            return;
        }
        try {
            String key = (String) fBubbleKey.get(bubble);
            if (key != null) {
                rememberBubbleRef(key, bubble);
            }
            if (fBubblePiCancelListener != null) {
                Object cancelListener = fBubblePiCancelListener.get(bubble);
                if (cancelListener != null) {
                    ensureCancelListenerHooked(cancelListener);
                }
            }
            if (isShortcutOrAppBubble(bubble)) {
                return;
            }
            PendingIntent pi = (PendingIntent) fBubblePi.get(bubble);
            if (key != null && pi != null) {
                Intent intent = extractIntent(pi);
                if (intent != null) {
                    putIntentCache(key, new Intent(intent));
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, "setEntry hook error: " + t);
        }
    }

    private void ensureCancelListenerHooked(Object listener) {
        Class<?> cls = listener.getClass();
        if (!hookedCancelListenerClasses.add(cls)) {
            return;
        }
        try {
            Method onCanceled = cls.getDeclaredMethod("onCanceled", PendingIntent.class);
            onCanceled.setAccessible(true);
            Field bubbleField = findFieldByType(cls, bubbleCls);
            if (bubbleField == null) {
                log(Log.WARN, "No Bubble field found on cancel listener " + cls.getName());
                return;
            }
            bridge.hook(onCanceled, new HookBridge.MethodCallback() {
                @Override
                public void before(HookBridge.CallFrame frame) {
                    handleCancelListenerTriggered(frame, bubbleField);
                }
            });
            log(Log.INFO, "Dynamically hooked cancel listener: " + cls.getName());
        } catch (Throwable t) {
            hookedCancelListenerClasses.remove(cls);
            log(Log.WARN, "Failed to dynamically hook cancel listener " + cls.getName() + ": " + t);
        }
    }

    private void handleCancelListenerTriggered(HookBridge.CallFrame frame, Field bubbleField) {
        try {
            Object listener = frame.thisObject;
            PendingIntent deadPi = (PendingIntent) frame.getArg(0);
            Object bubble = bubbleField.get(listener);
            if (bubble == null || isShortcutOrAppBubble(bubble)) {
                return;
            }
            if (deadPi == null) {
                deadPi = (PendingIntent) fBubblePi.get(bubble);
            }
            if (deadPi == null || TARGET_PKG.equals(deadPi.getCreatorPackage())) {
                return;
            }
            Context ctx = resolveContext(bubble, null);
            String pkg = (String) fBubblePkg.get(bubble);
            String key = (String) fBubbleKey.get(bubble);
            if (ctx == null) {
                return;
            }
            if (!isPackageInstalledAndEnabled(ctx, pkg)) {
                log(Log.INFO, "Skip revive for uninstalled/disabled pkg=" + pkg + " key=" + shortKey(key));
                return;
            }
            PendingIntent freshPi = revivePendingIntent(ctx, bubble, deadPi, "onCanceled");
            if (freshPi != null) {
                unregisterCancelListenerSafely(deadPi, listener);
                // 原地复活成功：阻断原取消回调，防止置 mPendingIntentCanceled=true 或误删溢出区气泡
                frame.returnEarly(null);
            }
        } catch (Throwable t) {
            log(Log.WARN, "onCanceled interceptor fallback: " + t);
        }
    }

    private int hookTaskViewStartActivity(ClassLoader cl) {
        int count = 0;
        // 1) Android 14-16 主路径：TaskViewTransitions.startActivity(TaskViewTaskController, PendingIntent, ...)
        //    通过 TaskViewController 接口分发，不会被 ART 静态内联
        Class<?> tvTransCls = classOpt(cl, "com.android.wm.shell.taskview.TaskViewTransitions");
        if (tvTransCls != null) {
            count += hookStartActivityMethods(tvTransCls);
        }
        // 2) Android 13 兼容路径：TaskViewTaskController.startActivity(PendingIntent, ...)
        Class<?> tvCtrlCls = classOpt(cl, "com.android.wm.shell.taskview.TaskViewTaskController");
        if (tvCtrlCls != null) {
            count += hookStartActivityMethods(tvCtrlCls);
        }
        // 3) 补充路径：TaskView.startActivity(PendingIntent, ...)（若未被内联则一并守门，幂等）
        Class<?> taskViewCls = classOpt(cl, "com.android.wm.shell.taskview.TaskView");
        if (taskViewCls != null) {
            count += hookStartActivityMethods(taskViewCls);
        }
        return count;
    }

    private int hookStartActivityMethods(Class<?> cls) {
        int count = 0;
        for (Method m : cls.getDeclaredMethods()) {
            if (!"startActivity".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            int piIdx = -1;
            int tvCtrlIdx = -1;
            for (int i = 0; i < pt.length; i++) {
                if (pt[i] == PendingIntent.class && piIdx < 0) {
                    piIdx = i;
                } else if (pt[i].getName().endsWith(".TaskViewTaskController") && tvCtrlIdx < 0) {
                    tvCtrlIdx = i;
                }
            }
            if (piIdx >= 0) {
                final int finalPiIdx = piIdx;
                final int finalTvCtrlIdx = tvCtrlIdx;
                m.setAccessible(true);
                bridge.hook(m, new HookBridge.MethodCallback() {
                    @Override
                    public void before(HookBridge.CallFrame frame) {
                        Object owner = finalTvCtrlIdx >= 0 ? frame.getArg(finalTvCtrlIdx) : frame.thisObject;
                        handleTaskViewStartActivity(frame, owner, finalPiIdx);
                    }
                });
                count++;
            }
        }
        return count;
    }

    private void handleTaskViewStartActivity(HookBridge.CallFrame frame, Object owner, int piIdx) {
        try {
            PendingIntent pi = (PendingIntent) frame.getArg(piIdx);
            if (owner == null || pi == null) {
                return;
            }
            Object bubble = findBubbleForTaskView(owner, pi);
            if (bubble == null || isShortcutOrAppBubble(bubble)) {
                return;
            }

            Context ctx = resolveContext(bubble, owner);
            String pkg = (String) fBubblePkg.get(bubble);
            String key = (String) fBubbleKey.get(bubble);

            // 宿主已卸载或停用：主动移除气泡并拦截发送，防止幽灵气泡与 Launch Cookie 泄漏
            if (ctx != null && !isPackageInstalledAndEnabled(ctx, pkg)) {
                log(Log.INFO, "Removing bubble for uninstalled/disabled pkg=" + pkg + " key=" + shortKey(key));
                removeBubble(key);
                frame.returnEarly(null);
                return;
            }

            // 若 bubble.mPendingIntent 已被 onCanceled 复活为 SystemUI 长生 PI，直接替换入参放行
            PendingIntent bubblePi = (PendingIntent) fBubblePi.get(bubble);
            if (bubblePi != null && bubblePi != pi && TARGET_PKG.equals(bubblePi.getCreatorPackage())) {
                syncViewPendingIntent(bubble, bubblePi);
                frame.setArg(piIdx, bubblePi);
                return;
            }

            if (!TARGET_PKG.equals(pi.getCreatorPackage())) {
                boolean dead = isPendingIntentDead(bubble, pi);
                if (ctx != null && (dead || shouldUpgradeForBal(pi, pkg))) {
                    PendingIntent freshPi = revivePendingIntent(
                            ctx, bubble, pi, dead ? "preLaunchDead" : "preLaunchBal");
                    if (freshPi != null) {
                        frame.setArg(piIdx, freshPi);
                        return;
                    }
                }
                if (dead) {
                    log(Log.WARN, "Removing unrecoverable dead bubble key=" + shortKey(key) + " pkg=" + pkg);
                    removeBubble(key);
                    frame.returnEarly(null);
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, "TaskView.startActivity guard fallback: " + t);
        }
    }

    private boolean hookBubblesManagerRemoval(ClassLoader cl) {
        bubblesManagerCls = classOpt(cl, "com.android.systemui.wmshell.BubblesManager");
        if (bubblesManagerCls == null) {
            return false;
        }
        fBmContext = fieldByNameOrType(bubblesManagerCls, "mContext", Context.class);

        Class<?> notifEntryCls = classOpt(
                cl, "com.android.systemui.statusbar.notification.collection.NotificationEntry");
        if (notifEntryCls != null) {
            mNotifEntryGetSbn = methodOpt(notifEntryCls, "getSbn");
            fNotifEntrySbn = fieldOpt(notifEntryCls, "mSbn");
        }

        boolean hooked = false;
        // 策略 1（动态发现）：监听 NotifPipeline.addCollectionListener，零硬编码捕获 BubblesManager 注册的监听器
        Class<?> pipelineCls = classOpt(
                cl, "com.android.systemui.statusbar.notification.collection.NotifPipeline");
        if (pipelineCls != null) {
            for (Method m : pipelineCls.getDeclaredMethods()) {
                if ("addCollectionListener".equals(m.getName()) && m.getParameterCount() == 1) {
                    m.setAccessible(true);
                    bridge.hook(m, new HookBridge.MethodCallback() {
                        @Override
                        public void before(HookBridge.CallFrame frame) {
                            Object listener = frame.getArg(0);
                            if (listener != null && isBubblesManagerInner(listener.getClass())) {
                                ensureBmListenerHooked(listener.getClass(), notifEntryCls);
                            }
                        }
                    });
                    hooked = true;
                }
            }
        }

        // 策略 2（兜底扫描）：若部分 ROM 不走 NotifPipeline.addCollectionListener，按结构特征扫描 BubblesManager 内部类
        if (notifEntryCls != null) {
            for (int i = 1; i <= 20; i++) {
                Class<?> inner = classOpt(cl, "com.android.systemui.wmshell.BubblesManager$" + i);
                if (inner == null) {
                    continue;
                }
                if (findOnEntryRemovedMethod(inner, notifEntryCls) != null) {
                    if (ensureBmListenerHooked(inner, notifEntryCls)) {
                        hooked = true;
                    }
                }
            }
        }
        return hooked;
    }

    private boolean isBubblesManagerInner(Class<?> cls) {
        if (cls.getName().startsWith("com.android.systemui.wmshell.BubblesManager$")) {
            return true;
        }
        return bubblesManagerCls != null && findFieldByType(cls, bubblesManagerCls) != null;
    }

    private Method findOnEntryRemovedMethod(Class<?> cls, Class<?> notifEntryCls) {
        for (Method m : cls.getDeclaredMethods()) {
            if (!"onEntryRemoved".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 2 && pt[1] == int.class
                    && (notifEntryCls == null || pt[0].isAssignableFrom(notifEntryCls))) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private boolean ensureBmListenerHooked(Class<?> listenerCls, Class<?> notifEntryCls) {
        if (!hookedBmListenerClasses.add(listenerCls)) {
            return true;
        }
        try {
            Method onEntryRemoved = findOnEntryRemovedMethod(listenerCls, notifEntryCls);
            if (onEntryRemoved == null) {
                hookedBmListenerClasses.remove(listenerCls);
                return false;
            }
            Field bmField = findFieldByType(listenerCls, bubblesManagerCls);
            bridge.hook(onEntryRemoved, new HookBridge.MethodCallback() {
                @Override
                public void before(HookBridge.CallFrame frame) {
                    handleBmEntryRemoved(frame, bmField);
                }
            });
            log(Log.INFO, "Dynamically hooked BubblesManager removal listener: " + listenerCls.getName());
            return true;
        } catch (Throwable t) {
            hookedBmListenerClasses.remove(listenerCls);
            log(Log.WARN, "Failed to hook BubblesManager listener " + listenerCls.getName() + ": " + t);
            return false;
        }
    }

    private void handleBmEntryRemoved(HookBridge.CallFrame frame, Field bmField) {
        try {
            Object reasonObj = frame.getArg(1);
            if (!(reasonObj instanceof Integer) || ((Integer) reasonObj) != REASON_PACKAGE_CHANGED) {
                return;
            }
            StatusBarNotification sbn = extractSbn(frame.getArg(0));
            if (sbn == null) {
                return;
            }
            Notification notif = sbn.getNotification();
            Notification.BubbleMetadata meta = notif != null ? notif.getBubbleMetadata() : null;
            // 覆盖栈内气泡与已移入溢出区气泡（溢出区气泡通知的 FLAG_BUBBLE 会被清零，但 BubbleMetadata 仍存在）
            if (meta == null) {
                return;
            }
            Context ctx = null;
            if (bmField != null && fBmContext != null && frame.thisObject != null) {
                Object bm = bmField.get(frame.thisObject);
                if (bm != null) {
                    ctx = (Context) fBmContext.get(bm);
                }
            }
            if (ctx == null) {
                ctx = resolveContext(null, null);
            }
            String pkg = sbn.getPackageName();
            if (ctx != null && isPackageInstalledAndEnabled(ctx, pkg)) {
                log(Log.INFO, "Preserved bubble across REASON_PACKAGE_CHANGED (force-stop) pkg="
                        + pkg + " key=" + shortKey(sbn.getKey()));
                frame.returnEarly(null);
            }
        } catch (Throwable t) {
            log(Log.WARN, "handleBmEntryRemoved fallback: " + t);
        }
    }

    private Object findBubbleForTaskView(Object owner, PendingIntent pi) {
        List<Object> candidates = collectAllBubbles();
        // 优先级 1：按 TaskView 或其内部 TaskViewTaskController 精准匹配（兼容传统栈模式与 BubbleBar 模式）
        for (Object b : candidates) {
            try {
                if (fBubbleExpandedView != null && fExpTaskView != null) {
                    Object expView = fBubbleExpandedView.get(b);
                    if (expView != null && matchesTaskViewOwner(fExpTaskView.get(expView), owner)) {
                        return b;
                    }
                }
                if (fBubbleTaskView != null && fBubbleTaskViewInner != null) {
                    Object btv = fBubbleTaskView.get(b);
                    if (btv != null && matchesTaskViewOwner(fBubbleTaskViewInner.get(btv), owner)) {
                        return b;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        // 优先级 2：按 PendingIntent 对象匹配（兜底不同 ROM 视图层级调整）
        for (Object b : candidates) {
            try {
                PendingIntent bpi = (PendingIntent) fBubblePi.get(b);
                if (bpi != null && bpi.equals(pi)) {
                    return b;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private boolean matchesTaskViewOwner(Object taskView, Object owner) {
        if (taskView == null || owner == null) {
            return false;
        }
        if (taskView == owner) {
            return true;
        }
        if (fTaskViewTaskController != null) {
            try {
                return fTaskViewTaskController.get(taskView) == owner;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private List<Object> collectAllBubbles() {
        List<Object> list = new ArrayList<>();
        Object ctrl = controllerRef;
        if (ctrl != null && fControllerBubbleData != null) {
            try {
                Object data = fControllerBubbleData.get(ctrl);
                if (data != null) {
                    addCollectionField(list, data, fBubbleDataBubbles);
                    addCollectionField(list, data, fBubbleDataOverflow);
                    if (fBubbleDataPending != null) {
                        Object mapObj = fBubbleDataPending.get(data);
                        if (mapObj instanceof Map) {
                            list.addAll(((Map<?, ?>) mapObj).values());
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        for (WeakReference<Object> ref : keyToBubbleRef.values()) {
            Object b = ref.get();
            if (b != null && !list.contains(b)) {
                list.add(b);
            }
        }
        return list;
    }

    private void addCollectionField(List<Object> out, Object target, Field field) {
        if (field == null) return;
        try {
            Object val = field.get(target);
            if (val instanceof Collection) {
                for (Object item : (Collection<?>) val) {
                    if (item != null && !out.contains(item)) {
                        out.add(item);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private Context resolveContext(Object bubble, Object owner) {
        if (owner instanceof View) {
            Context c = ((View) owner).getContext();
            if (c != null) return c;
        }
        if (owner != null && fTaskViewTaskControllerContext != null
                && fTaskViewTaskControllerContext.getDeclaringClass().isInstance(owner)) {
            try {
                Context c = (Context) fTaskViewTaskControllerContext.get(owner);
                if (c != null) return c;
            } catch (Throwable ignored) {
            }
        }
        Object ctrl = controllerRef;
        if (ctrl != null && fControllerContext != null) {
            try {
                Context c = (Context) fControllerContext.get(ctrl);
                if (c != null) return c;
            } catch (Throwable ignored) {
            }
        }
        if (bubble != null && fBubbleExpandedView != null) {
            try {
                Object expView = fBubbleExpandedView.get(bubble);
                if (expView instanceof View) {
                    Context c = ((View) expView).getContext();
                    if (c != null) return c;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Method currentApp = atCls.getDeclaredMethod("currentApplication");
            return (Context) currentApp.invoke(null);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void removeBubble(String key) {
        Object ctrl = controllerRef;
        if (ctrl == null || mControllerRemoveBubble == null || key == null) {
            return;
        }
        try {
            if (removeBubbleIntFirst) {
                mControllerRemoveBubble.invoke(ctrl, DISMISS_INVALID_INTENT, key);
            } else {
                mControllerRemoveBubble.invoke(ctrl, key, DISMISS_INVALID_INTENT);
            }
        } catch (Throwable t) {
            log(Log.WARN, "removeBubble failed for key=" + shortKey(key) + ": " + t);
        }
    }

    private boolean isShortcutOrAppBubble(Object bubble) {
        try {
            if (mBubbleHasMetadataShortcutId != null
                    && Boolean.TRUE.equals(mBubbleHasMetadataShortcutId.invoke(bubble))) {
                return true;
            }
            if (mBubbleIsNote != null && Boolean.TRUE.equals(mBubbleIsNote.invoke(bubble))) {
                return true;
            }
            if (fBubbleType != null) {
                Object type = fBubbleType.get(bubble);
                if (type != null && "TYPE_APP".equals(type.toString())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private boolean isPendingIntentDead(Object bubble, PendingIntent pi) {
        if (pi == null) {
            return true;
        }
        if (TARGET_PKG.equals(pi.getCreatorPackage())) {
            return false;
        }
        try {
            if (fBubblePiCanceled.getBoolean(bubble)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (fPiCancelListerInfo != null && fCancelInfoCanceled != null) {
                Object info = fPiCancelListerInfo.get(pi);
                if (info != null && fCancelInfoCanceled.getBoolean(info)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        // Android 14+ 用独立轻壳直连 AMS registerIntentSenderCancelListenerEx 同步探活
        if (cPiFromTarget != null && mPiAddCancelListener != null) {
            try {
                Object target = mPiGetTarget.invoke(pi);
                if (target != null) {
                    PendingIntent probe = cPiFromTarget.newInstance(target);
                    boolean alive = Boolean.TRUE.equals(
                            mPiAddCancelListener.invoke(probe, DIRECT_EXECUTOR, noopCancelListener));
                    if (alive) {
                        if (mPiRemoveCancelListener != null) {
                            try {
                                mPiRemoveCancelListener.invoke(probe, noopCancelListener);
                            } catch (Throwable ignored) {
                            }
                        }
                        return false;
                    }
                    return true;
                }
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                log(Log.WARN, "AMS liveness probe failed: " + cause);
            }
        }
        return false;
    }

    private boolean shouldUpgradeForBal(PendingIntent pi, String bubblePkg) {
        Intent intent = extractIntent(pi);
        if (intent == null) {
            return false;
        }
        int grantMask = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        if ((intent.getFlags() & grantMask) != 0) {
            return false;
        }
        String creatorPkg = pi.getCreatorPackage();
        String expectedPkg = (creatorPkg != null && !creatorPkg.isEmpty()) ? creatorPkg : bubblePkg;
        if (expectedPkg == null || expectedPkg.isEmpty()) {
            return false;
        }
        ComponentName comp = intent.getComponent();
        if (comp != null) {
            return expectedPkg.equals(comp.getPackageName());
        }
        String intentPkg = intent.getPackage();
        return intentPkg == null || expectedPkg.equals(intentPkg);
    }

    private PendingIntent revivePendingIntent(Context ctx, Object bubble, PendingIntent deadPi, String reason) {
        try {
            String key = (String) fBubbleKey.get(bubble);
            String pkg = (String) fBubblePkg.get(bubble);
            UserHandle user = (UserHandle) fBubbleUser.get(bubble);
            if (user == null) {
                user = Process.myUserHandle();
            }

            Intent origIntent = extractIntent(deadPi);
            if (origIntent == null && key != null) {
                origIntent = keyToIntentCache.get(key);
            }
            if (origIntent == null) {
                log(Log.WARN, "Cannot revive (" + reason + "): no intent extracted for key=" + shortKey(key));
                return null;
            }

            Intent cloned = new Intent(origIntent);
            String creatorPkg = deadPi.getCreatorPackage();
            String expectedPkg = (creatorPkg != null && !creatorPkg.isEmpty()) ? creatorPkg : pkg;
            ComponentName comp = cloned.getComponent();
            if (comp != null && expectedPkg != null && !expectedPkg.equals(comp.getPackageName())) {
                log(Log.WARN, "Refusing cross-package PI upgrade: expected=" + expectedPkg
                        + " target=" + comp.getPackageName());
                return null;
            }
            if (comp == null && cloned.getPackage() == null) {
                if (expectedPkg != null && !expectedPkg.isEmpty()) {
                    cloned.setPackage(expectedPkg);
                }
            } else if (comp == null && expectedPkg != null && !expectedPkg.equals(cloned.getPackage())) {
                log(Log.WARN, "Refusing cross-package implicit PI upgrade: expected=" + expectedPkg
                        + " target=" + cloned.getPackage());
                return null;
            }

            if (key != null) {
                putIntentCache(key, new Intent(cloned));
            }

            int reqCode = allocateRequestCode(key);
            PendingIntent freshPi = createSystemUiPendingIntent(ctx, user, reqCode, cloned);
            if (freshPi == null) {
                return null;
            }

            if (fBubblePiCancelListener != null) {
                try {
                    Object cancelListener = fBubblePiCancelListener.get(bubble);
                    unregisterCancelListenerSafely(deadPi, cancelListener);
                } catch (Throwable ignored) {
                }
            }

            fBubblePi.set(bubble, freshPi);
            fBubblePiCanceled.setBoolean(bubble, false);
            syncViewPendingIntent(bubble, freshPi);

            log(Log.INFO, "Revived bubble PI (" + reason + ") key=" + shortKey(key)
                    + " pkg=" + pkg + " comp=" + cloned.getComponent() + " req=" + reqCode);
            return freshPi;
        } catch (Throwable t) {
            log(Log.ERROR, "revivePendingIntent failed (" + reason + "): " + t);
            return null;
        }
    }

    private void syncViewPendingIntent(Object bubble, PendingIntent freshPi) {
        try {
            if (fBubbleExpandedView != null && fExpPi != null) {
                Object expView = fBubbleExpandedView.get(bubble);
                if (expView != null) {
                    fExpPi.set(expView, freshPi);
                }
            }
            if (fBubbleBarExpandedView != null && fBarExpandedViewListener != null && fBarListenerPi != null) {
                Object barView = fBubbleBarExpandedView.get(bubble);
                if (barView != null) {
                    Object barListener = fBarExpandedViewListener.get(barView);
                    if (barListener != null) {
                        fBarListenerPi.set(barListener, freshPi);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private PendingIntent createSystemUiPendingIntent(Context ctx, UserHandle user, int reqCode, Intent intent) {
        if (mCreateContextAsUser != null) {
            try {
                Context userCtx = (Context) mCreateContextAsUser.invoke(ctx, user, 0);
                if (userCtx != null) {
                    return PendingIntent.getActivity(userCtx, reqCode, intent, PI_FLAGS, null);
                }
            } catch (Throwable t) {
                log(Log.WARN, "createContextAsUser failed, trying getActivityAsUser: " + t);
            }
        }
        if (mPiGetActivityAsUser != null) {
            try {
                return (PendingIntent) mPiGetActivityAsUser.invoke(
                        null, ctx, reqCode, intent, PI_FLAGS, null, user);
            } catch (Throwable t) {
                log(Log.ERROR, "getActivityAsUser fallback failed: " + t);
            }
        }
        return PendingIntent.getActivity(ctx, reqCode, intent, PI_FLAGS, null);
    }

    private void unregisterCancelListenerSafely(PendingIntent pi, Object listener) {
        if (pi == null || listener == null || mPiUnregisterCancelListener == null) {
            return;
        }
        try {
            mPiUnregisterCancelListener.invoke(pi, listener);
        } catch (Throwable ignored) {
        }
    }

    private Intent extractIntent(PendingIntent pi) {
        if (pi == null) return null;
        try {
            return (Intent) mPiGetIntent.invoke(pi);
        } catch (Throwable t) {
            log(Log.WARN, "PendingIntent.getIntent() failed: " + t);
            return null;
        }
    }

    private StatusBarNotification extractSbn(Object notifEntry) {
        if (notifEntry == null) return null;
        try {
            if (mNotifEntryGetSbn != null) {
                return (StatusBarNotification) mNotifEntryGetSbn.invoke(notifEntry);
            }
            if (fNotifEntrySbn != null) {
                return (StatusBarNotification) fNotifEntrySbn.get(notifEntry);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private boolean isPackageInstalledAndEnabled(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) {
            return false;
        }
        try {
            ApplicationInfo info = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            return info != null && info.enabled;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    private int allocateRequestCode(String key) {
        String k = key != null ? key : ("anon-" + reqCodeSeq.get());
        if (keyToReqCode.size() > MAX_CACHE_SIZE * 2) {
            keyToReqCode.clear();
        }
        return keyToReqCode.computeIfAbsent(k, ignored -> reqCodeSeq.getAndIncrement());
    }

    private void putIntentCache(String key, Intent intent) {
        if (keyToIntentCache.size() >= MAX_CACHE_SIZE && !keyToIntentCache.containsKey(key)) {
            Map.Entry<String, Intent> first = keyToIntentCache.entrySet().iterator().next();
            if (first != null) {
                keyToIntentCache.remove(first.getKey());
            }
        }
        keyToIntentCache.put(key, intent);
    }

    private void rememberBubbleRef(String key, Object bubble) {
        if (keyToBubbleRef.size() > MAX_CACHE_SIZE) {
            keyToBubbleRef.entrySet().removeIf(e -> e.getValue().get() == null);
        }
        keyToBubbleRef.put(key, new WeakReference<>(bubble));
    }

    private static String shortKey(String key) {
        if (key == null) return "null";
        return key.length() <= 48 ? key : (key.substring(0, 48) + "...");
    }

    private static Class<?> classOpt(ClassLoader cl, String name) {
        try {
            return cl.loadClass(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field field(Class<?> cls, String name) throws NoSuchFieldException {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Field fieldOpt(Class<?> cls, String name) {
        try {
            return field(cls, name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findFieldByType(Class<?> cls, Class<?> expectedType) {
        if (cls == null || expectedType == null) {
            return null;
        }
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (expectedType.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        return null;
    }

    private static Field fieldByNameOrType(Class<?> cls, String name, Class<?> expectedType) {
        Field f = fieldOpt(cls, name);
        if (f != null) {
            return f;
        }
        return findFieldByType(cls, expectedType);
    }

    private static Method methodOpt(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void log(int priority, String msg) {
        HookBridge b = this.bridge;
        if (b != null) {
            b.log(priority, TAG, msg);
        } else {
            Log.println(priority, TAG, msg);
        }
    }
}
