package com.github.rove24.oplusqsb;

import android.app.Activity;
import android.app.PendingIntent;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.UserHandle;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import androidx.annotation.NonNull;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public class OPlusGoogleSearchBoxModule extends XposedModule {

    private static final String TAG = "OPlusGoogleSearchBox";
    private static final String TARGET_PKG = "com.android.launcher";
    private static final String GOOGLE_QSB_PKG = "com.google.android.googlequicksearchbox";
    private static final String KEY_QSB_PREF = "launcher_dock_search_for_qsb";

    private static final String PROVIDER_CLASS_DEFAULT = "com.google.android.apps.gsa.staticplugins.searchwidget.GoogleSearchWidgetProvider";
    private static final String PROVIDER_CLASS_ALT = "com.google.android.googlequicksearchbox.SearchWidgetProvider";
    private static final String PROVIDER_CLASS_PREMIUM = "com.google.android.apps.gsa.staticplugins.searchwidget.PremiumSearchWidgetProvider";

    private static final List<String> VALID_SEARCH_WIDGET_CLASSES = Arrays.asList(
        PROVIDER_CLASS_DEFAULT,
        PROVIDER_CLASS_ALT,
        PROVIDER_CLASS_PREMIUM
    );

    // Track click sources for targeted return and swipe-to-home animations
    private static final int CLICK_SOURCE_NONE = 0;
    private static final int CLICK_SOURCE_BOTTOM = 1;
    private static final int CLICK_SOURCE_WORKSPACE = 2;

    private static volatile int sLastClickSource = CLICK_SOURCE_NONE;
    private static volatile long sLastClickTime = 0L;
    private static volatile WeakReference<View> sLastClickedWorkspaceWidget = null;
    private static volatile WeakReference<View> sLastClickedBottomWidget = null;
    private static volatile WeakReference<Activity> sCurrentLauncher = null;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    @Override
    public void onModuleLoaded(@NonNull ModuleLoadedParam param) {
        log(Log.INFO, TAG, "OPlusGoogleSearchBoxModule v2.3 loaded in: " + param.getProcessName());
    }

    @Override
    public void onPackageReady(@NonNull PackageReadyParam param) {
        if (!TARGET_PKG.equals(param.getPackageName())) {
            return;
        }

        ClassLoader cl = param.getClassLoader();
        log(Log.INFO, TAG, "Initializing API 102 hooks v2.3 for " + TARGET_PKG);

        // 1. Core Feature activation: safely set isExp = true in initFeature, getHasQsbAtBottomFeature = true
        hookFeatureOption(cl);

        // 2. Animations: restore return animation and gesture swipe-to-home animation
        hookAnimations(cl);

        // 3. ExportBottomSearch widget provider resolution
        hookExportBottomSearch(cl);

        // 4. Launcher tracking and adaptive popup positioning (workspace popup position fix)
        hookContainerAndPopup(cl);

        // 5. Settings switch unlock and zero desktop reload
        hookSettingsAndLayoutCompat(cl);
    }

    /**
     * Core feature hooks based on 2.0 APK:
     * - ONLY hook initFeature(Context) afterHookedMethod: set isExp = true after Context is fully ready!
     * - NEVER touch FeatureOption via reflection in onPackageReady to prevent premature <clinit> crash!
     * - Hook getHasQsbAtBottomFeature() -> return true.
     */
    private void hookFeatureOption(ClassLoader cl) {
        try {
            Class<?> foClass = Class.forName("com.android.common.config.FeatureOption", false, cl);
            for (Method m : foClass.getDeclaredMethods()) {
                if ("initFeature".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            Object res = chain.proceed();
                            try {
                                Field isExpField = foClass.getDeclaredField("isExp");
                                isExpField.setAccessible(true);
                                isExpField.setBoolean(null, true);
                                log(Log.INFO, TAG, "FeatureOption.initFeature executed -> isExp set to true safely");
                            } catch (Throwable t) {
                                log(Log.WARN, TAG, "Failed to set isExp: " + t.getMessage());
                            }
                            return res;
                        });
                        log(Log.INFO, TAG, "Hooked FeatureOption.initFeature");
                    } catch (Throwable t) {
                        log(Log.WARN, TAG, "Failed to hook FeatureOption.initFeature: " + t.getMessage());
                    }
                }

                if ("getHasQsbAtBottomFeature".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> true);
                        log(Log.INFO, TAG, "Hooked FeatureOption.getHasQsbAtBottomFeature -> true");
                    } catch (Throwable t) {
                        log(Log.WARN, TAG, "Failed to hook FeatureOption.getHasQsbAtBottomFeature: " + t.getMessage());
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to find FeatureOption class: " + t.getMessage());
        }
    }

    /**
     * Restore return animation and swipe-to-home gesture animation:
     * 1. Hook Launcher.getFirstMatchForAppClose: ColorOS explicitly returned null for QSB!
     *    We intercept this and return the bottom search bar view (or workspace widget).
     * 2. Hook QuickstepTransitionManager.findLauncherView (single & array overloads).
     * 3. Hook LauncherSwipeHandlerV2.findWorkspaceView (gesture navigation swipe up to home).
     * 4. Hook OplusLauncherSwipeHandlerV2Impl$createHomeAnimationFactory$3 for smooth ColorOS window morphing.
     * 5. Hook OplusSpecialListHelper & OplusBaseSwipeUpHandler gesture flags.
     * 6. Track touch clicks to distinguish bottom search bar from workspace Google widgets.
     */
    private void hookAnimations(ClassLoader cl) {
        // 1. Hook Launcher.getFirstMatchForAppClose ONLY in com.android.launcher.Launcher
        // DO NOT hook superclass com.android.launcher3.Launcher to avoid recursive hook loops!
        try {
            Class<?> lClass = Class.forName("com.android.launcher.Launcher", false, cl);
            Method matchMethod = lClass.getDeclaredMethod("getFirstMatchForAppClose",
                int.class, String.class, UserHandle.class, boolean.class);
            hook(matchMethod).intercept(chain -> {
                Object res = chain.proceed();
                if (res != null) {
                    return res;
                }

                List<Object> args = chain.getArgs();
                String pkg = (args != null && args.size() > 1 && args.get(1) instanceof String) ? (String) args.get(1) : null;
                if (GOOGLE_QSB_PKG.equals(pkg)) {
                    // Check if workspace widget was clicked recently
                    if (isRecentWorkspaceActive()) {
                        if (sLastClickedWorkspaceWidget != null) {
                            View ws = sLastClickedWorkspaceWidget.get();
                            if (ws != null && ws.isAttachedToWindow() && !isViewInBottomSearch(ws, cl)) {
                                log(Log.INFO, TAG, "getFirstMatchForAppClose: returning clicked workspace widget");
                                return ws;
                            }
                        }
                        View top = findTopGoogleSearchWidget(chain.getThisObject());
                        if (top != null) {
                            log(Log.INFO, TAG, "getFirstMatchForAppClose: returning top workspace widget");
                            return top;
                        }
                    }

                    // Otherwise return bottom search view
                    View bottomWidget = getBottomSearchWidgetView(cl, chain.getThisObject());
                    if (bottomWidget != null) {
                        View hostView = extractLauncherAppWidgetHostView(bottomWidget);
                        View target = hostView != null ? hostView : bottomWidget;
                        log(Log.INFO, TAG, "getFirstMatchForAppClose: returning bottom search view: " + target);
                        return target;
                    }
                }
                return res;
            });
            log(Log.INFO, TAG, "Hooked com.android.launcher.Launcher.getFirstMatchForAppClose");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook Launcher.getFirstMatchForAppClose: " + t.getMessage());
        }

        // 2. Hook QuickstepTransitionManager.findLauncherView
        try {
            Class<?> qtmClass = Class.forName("com.android.launcher3.QuickstepTransitionManager", false, cl);
            for (Method m : qtmClass.getDeclaredMethods()) {
                if ("findLauncherView".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            Object res = chain.proceed();
                            List<Object> args = chain.getArgs();
                            Object target = (args != null && !args.isEmpty()) ? args.get(0) : null;
                            return resolveLauncherView(cl, chain.getThisObject(), target, res);
                        });
                        log(Log.INFO, TAG, "Hooked QuickstepTransitionManager.findLauncherView (" + Arrays.toString(m.getParameterTypes()) + ")");
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook QuickstepTransitionManager: " + t.getMessage());
        }

        // 3. Hook LauncherSwipeHandlerV2.findWorkspaceView (Gesture swipe-up-to-home)
        try {
            Class<?> swipeHandlerV2Class = Class.forName("com.android.quickstep.LauncherSwipeHandlerV2", false, cl);
            for (Method m : swipeHandlerV2Class.getDeclaredMethods()) {
                if ("findWorkspaceView".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            Object res = chain.proceed();
                            List<Object> args = chain.getArgs();
                            Object taskView = (args != null && args.size() > 1) ? args.get(1) : null;
                            if (isGoogleTaskView(taskView) || isRecentGoogleActive()) {
                                if (res instanceof View && !isViewInBottomSearch((View) res, cl)) {
                                    if (!isRecentBottomActive()) {
                                        return res;
                                    }
                                }
                                if (isRecentWorkspaceActive()) {
                                    if (sLastClickedWorkspaceWidget != null) {
                                        View wsView = sLastClickedWorkspaceWidget.get();
                                        if (wsView != null && wsView.isAttachedToWindow() && !isViewInBottomSearch(wsView, cl)) {
                                            return wsView;
                                        }
                                    }
                                }
                                if (isRecentBottomActive() || res == null) {
                                    View bottomWidget = getBottomSearchWidgetView(cl, chain.getThisObject());
                                    if (bottomWidget != null) {
                                        View hostView = extractLauncherAppWidgetHostView(bottomWidget);
                                        return hostView != null ? hostView : bottomWidget;
                                    }
                                }
                            }
                            return res;
                        });
                        log(Log.INFO, TAG, "Hooked LauncherSwipeHandlerV2.findWorkspaceView");
                    } catch (Throwable ex) {
                        log(Log.WARN, TAG, "Failed to hook findWorkspaceView: " + ex.getMessage());
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to load LauncherSwipeHandlerV2: " + t.getMessage());
        }

        // 4. Hook OplusLauncherSwipeHandlerV2Impl$createHomeAnimationFactory$3 for native ColorOS gesture animation
        try {
            Class<?> factory3Class = Class.forName("com.android.quickstep.OplusLauncherSwipeHandlerV2Impl$createHomeAnimationFactory$3", false, cl);

            for (Method m : factory3Class.getDeclaredMethods()) {
                if ("getWindowTargetRect".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            if (isRecentBottomActive()) {
                                View bottomWidget = getBottomSearchWidgetView(cl, null);
                                if (bottomWidget != null) {
                                    int[] loc = new int[2];
                                    bottomWidget.getLocationOnScreen(loc);
                                    int w = bottomWidget.getWidth();
                                    int h = bottomWidget.getHeight();
                                    if (w > 0 && h > 0) {
                                        RectF targetRect = new RectF(loc[0], loc[1], loc[0] + w, loc[1] + h);
                                        log(Log.INFO, TAG, "createHomeAnimationFactory$3.getWindowTargetRect -> " + targetRect);
                                        return targetRect;
                                    }
                                }
                            }
                            return chain.proceed();
                        });
                        log(Log.INFO, TAG, "Hooked createHomeAnimationFactory$3.getWindowTargetRect");
                    } catch (Throwable ignored) {
                    }
                }

                if ("getCardAnimRadius".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            if (isRecentBottomActive()) {
                                View bottomWidget = getBottomSearchWidgetView(cl, null);
                                if (bottomWidget != null && bottomWidget.getHeight() > 0) {
                                    return Math.round(bottomWidget.getHeight() / 2.0f);
                                }
                                return 31;
                            }
                            return chain.proceed();
                        });
                        log(Log.INFO, TAG, "Hooked createHomeAnimationFactory$3.getCardAnimRadius");
                    } catch (Throwable ignored) {
                    }
                }

                if ("getIsDisappear".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            if (isRecentBottomActive()) {
                                return false;
                            }
                            return chain.proceed();
                        });
                        log(Log.INFO, TAG, "Hooked createHomeAnimationFactory$3.getIsDisappear -> false");
                    } catch (Throwable ignored) {
                    }
                }

                if ("isDisableReturnToViewPosition".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            if (isRecentBottomActive()) {
                                return false;
                            }
                            return chain.proceed();
                        });
                        log(Log.INFO, TAG, "Hooked createHomeAnimationFactory$3.isDisableReturnToViewPosition -> false");
                    } catch (Throwable ignored) {
                    }
                }

                if ("isWidget".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            if (isRecentBottomActive()) {
                                return false;
                            }
                            return chain.proceed();
                        });
                        log(Log.INFO, TAG, "Hooked createHomeAnimationFactory$3.isWidget -> false for bottom search");
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook createHomeAnimationFactory$3: " + t.getMessage());
        }

        // 5. Hook OplusSpecialListHelper & OplusBaseSwipeUpHandler
        try {
            Class<?> helperClass = Class.forName("com.oplus.quickstep.memory.OplusSpecialListHelper", false, cl);
            for (Method m : helperClass.getDeclaredMethods()) {
                if ("consumeBottomSearchStartFlag".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            boolean orig = (boolean) chain.proceed();
                            if (!orig && isRecentBottomActive()) {
                                return true;
                            }
                            return orig;
                        });
                        log(Log.INFO, TAG, "Hooked OplusSpecialListHelper.consumeBottomSearchStartFlag");
                    } catch (Throwable ignored) {
                    }
                }

                if ("isQuickSearchBoxPkg".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            List<Object> args = chain.getArgs();
                            if (args != null) {
                                for (Object arg : args) {
                                    if (arg instanceof String && GOOGLE_QSB_PKG.equals(arg)) {
                                        return true;
                                    }
                                    if (arg instanceof ComponentName && GOOGLE_QSB_PKG.equals(((ComponentName) arg).getPackageName())) {
                                        return true;
                                    }
                                }
                            }
                            return chain.proceed();
                        });
                        log(Log.INFO, TAG, "Hooked OplusSpecialListHelper.isQuickSearchBoxPkg");
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook OplusSpecialListHelper: " + t.getMessage());
        }

        try {
            Class<?> baseSwipeClass = Class.forName("com.oplus.quickstep.gesture.OplusBaseSwipeUpHandler", false, cl);
            for (Method m : baseSwipeClass.getDeclaredMethods()) {
                if ("getMIsStartFromBottomSearch".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            boolean orig = (boolean) chain.proceed();
                            if (!orig && isRecentBottomActive()) {
                                return true;
                            }
                            return orig;
                        });
                        log(Log.INFO, TAG, "Hooked OplusBaseSwipeUpHandler.getMIsStartFromBottomSearch");
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook OplusBaseSwipeUpHandler: " + t.getMessage());
        }

        // 6. Hook click and touch tracking to distinguish bottom search from workspace
        try {
            Class<?> containerClass = Class.forName("com.android.launcher.bottomsearch.BottomSearchBoxContainerView", false, cl);
            Method dispatchTouch = containerClass.getDeclaredMethod("dispatchTouchEvent", MotionEvent.class);
            hook(dispatchTouch).intercept(chain -> {
                MotionEvent ev = (MotionEvent) chain.getArg(0);
                if (ev != null && (ev.getActionMasked() == MotionEvent.ACTION_UP || ev.getActionMasked() == MotionEvent.ACTION_DOWN)) {
                    sLastClickSource = CLICK_SOURCE_BOTTOM;
                    sLastClickTime = System.currentTimeMillis();
                    View bottomWidget = getBottomSearchWidgetView(cl, null);
                    sLastClickedBottomWidget = new WeakReference<>(bottomWidget != null ? bottomWidget : (View) chain.getThisObject());
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "Hooked BottomSearchBoxContainerView.dispatchTouchEvent for click tracking");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook BottomSearchBoxContainerView.dispatchTouchEvent: " + t.getMessage());
        }

        try {
            Class<?> handlerClass = Class.forName("com.android.launcher3.uioverrides.QuickstepInteractionHandler", false, cl);
            Class<?> responseClass = Class.forName("android.widget.RemoteViews$RemoteResponse", false, cl);
            Method onInteraction = handlerClass.getDeclaredMethod("onInteraction", View.class, PendingIntent.class, responseClass);
            hook(onInteraction).intercept(chain -> {
                View view = (View) chain.getArg(0);
                PendingIntent pi = (PendingIntent) chain.getArg(1);
                if (isGoogleInteraction(view, pi)) {
                    sLastClickTime = System.currentTimeMillis();
                    if (isViewInBottomSearch(view, cl)) {
                        sLastClickSource = CLICK_SOURCE_BOTTOM;
                        View bottomWidget = getBottomSearchWidgetView(cl, null);
                        sLastClickedBottomWidget = new WeakReference<>(bottomWidget != null ? bottomWidget : view);
                        log(Log.INFO, TAG, "Google interaction from BOTTOM search bar");
                    } else {
                        sLastClickSource = CLICK_SOURCE_WORKSPACE;
                        View hostView = findEnclosingWidgetView(view);
                        sLastClickedWorkspaceWidget = new WeakReference<>(hostView != null ? hostView : view);
                        log(Log.INFO, TAG, "Google interaction from WORKSPACE widget: " + hostView);
                    }
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "Hooked QuickstepInteractionHandler.onInteraction for click tracking");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook QuickstepInteractionHandler.onInteraction: " + t.getMessage());
        }
    }

    /**
     * Hook ExportBottomSearch:
     * - chooseSearchWidgetComponentName: return available Google search provider.
     * - oplusFeatureSupport: returns true.
     * - isBottomSearchWidget: validate Google provider.
     */
    private void hookExportBottomSearch(ClassLoader cl) {
        try {
            Class<?> exportClass = Class.forName("com.android.launcher.bottomsearch.ExportBottomSearch", false, cl);

            Method featureSupportMethod = exportClass.getDeclaredMethod("oplusFeatureSupport", Context.class);
            hook(featureSupportMethod).intercept(chain -> {
                Context context = (Context) chain.getArg(0);
                if (context != null && !isGoogleAppInstalled(context)) {
                    return false;
                }
                return true;
            });
            log(Log.INFO, TAG, "Hooked ExportBottomSearch.oplusFeatureSupport -> true");

            Method chooseMethod = exportClass.getDeclaredMethod("chooseSearchWidgetComponentName", Context.class);
            hook(chooseMethod).intercept(chain -> {
                Context context = (Context) chain.getArg(0);
                ComponentName comp = getAvailableGoogleSearchWidgetComponent(context);
                if (comp != null) {
                    return comp;
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "Hooked ExportBottomSearch.chooseSearchWidgetComponentName");

            Method isWidgetMethod = exportClass.getDeclaredMethod("isBottomSearchWidget", ComponentName.class);
            hook(isWidgetMethod).intercept(chain -> {
                ComponentName name = (ComponentName) chain.getArg(0);
                if (name != null && GOOGLE_QSB_PKG.equals(name.getPackageName())) {
                    if (VALID_SEARCH_WIDGET_CLASSES.contains(name.getClassName())) {
                        return true;
                    }
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "Hooked ExportBottomSearch.isBottomSearchWidget(ComponentName)");

            Method isInfoWidgetMethod = exportClass.getMethod("isBottomSearchWidget", AppWidgetProviderInfo.class);
            hook(isInfoWidgetMethod).intercept(chain -> {
                AppWidgetProviderInfo info = (AppWidgetProviderInfo) chain.getArg(0);
                if (isValidSearchWidget(info)) {
                    return true;
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "Hooked ExportBottomSearch.isBottomSearchWidget(AppWidgetProviderInfo)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook ExportBottomSearch: " + t.getMessage());
        }

        try {
            Class<?> bsmClass = Class.forName("com.android.launcher.bottomsearch.BottomSearchManager", false, cl);
            Method isWidgetMethod = bsmClass.getDeclaredMethod("isBottomSearchWidget", ComponentName.class);
            hook(isWidgetMethod).intercept(chain -> {
                ComponentName name = (ComponentName) chain.getArg(0);
                if (name != null && GOOGLE_QSB_PKG.equals(name.getPackageName())) {
                    if (VALID_SEARCH_WIDGET_CLASSES.contains(name.getClassName())) {
                        return true;
                    }
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "Hooked BottomSearchManager.isBottomSearchWidget(ComponentName)");

            Method isInfoWidgetMethod = bsmClass.getDeclaredMethod("isBottomSearchWidget", AppWidgetProviderInfo.class);
            hook(isInfoWidgetMethod).intercept(chain -> {
                AppWidgetProviderInfo info = (AppWidgetProviderInfo) chain.getArg(0);
                if (isValidSearchWidget(info)) {
                    return true;
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "Hooked BottomSearchManager.isBottomSearchWidget(AppWidgetProviderInfo)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook BottomSearchManager.isBottomSearchWidget: " + t.getMessage());
        }
    }

    /**
     * Container & Popup menu handling:
     * 1. Track current Launcher activity reference safely.
     * 2. Hook OplusPopupContainerWithArrow.isShortcutAboveIconForBottomSearch:
     *    If long-pressed item is on desktop (itemInfo.container == -100), return false!
     *    This allows the workspace search widget to adapt its popup position (below when at top, above when at bottom)
     *    instead of being forced above the screen where it cannot be tapped!
     * 3. Native long-press on BottomSearchBoxContainerView is completely preserved (not disabled)
     *    so users can long-press the bottom search bar to adjust search bar styles.
     */
    private void hookContainerAndPopup(ClassLoader cl) {
        // 1. Hook Launcher lifecycle
        try {
            Class<?> launcherClass = Class.forName("com.android.launcher.Launcher", false, cl);
            Method launcherOnCreate = launcherClass.getDeclaredMethod("onCreate", Bundle.class);
            hook(launcherOnCreate).intercept(chain -> {
                Object res = chain.proceed();
                try {
                    Activity launcher = (Activity) chain.getThisObject();
                    sCurrentLauncher = new WeakReference<>(launcher);
                } catch (Throwable ignored) {
                }
                return res;
            });
            log(Log.INFO, TAG, "Hooked Launcher.onCreate");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook Launcher.onCreate: " + t.getMessage());
        }

        try {
            Class<?> launcherClass = Class.forName("com.android.launcher.Launcher", false, cl);
            Method onResumeMethod = launcherClass.getDeclaredMethod("onResume");
            hook(onResumeMethod).intercept(chain -> {
                Object res = chain.proceed();
                try {
                    Activity launcher = (Activity) chain.getThisObject();
                    sCurrentLauncher = new WeakReference<>(launcher);
                    // Reset click source after user has settled back on launcher
                    mMainHandler.postDelayed(() -> {
                        sLastClickSource = CLICK_SOURCE_NONE;
                    }, 2000);
                } catch (Throwable ignored) {
                }
                return res;
            });
            log(Log.INFO, TAG, "Hooked Launcher.onResume");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook Launcher.onResume: " + t.getMessage());
        }

        // 2. Hook OplusPopupContainerWithArrow.isShortcutAboveIconForBottomSearch
        try {
            Class<?> popupClass = Class.forName("com.android.launcher3.popup.OplusPopupContainerWithArrow", false, cl);
            Class<?> itemInfoClass = Class.forName("com.android.launcher3.model.data.ItemInfo", false, cl);
            for (Method m : popupClass.getDeclaredMethods()) {
                if ("isShortcutAboveIconForBottomSearch".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            List<Object> args = chain.getArgs();
                            if (args != null && !args.isEmpty()) {
                                Object itemInfo = args.get(0);
                                if (itemInfo != null) {
                                    try {
                                        Field containerField = itemInfoClass.getField("container");
                                        int container = containerField.getInt(itemInfo);
                                        // -100 is LauncherSettings.Favorites.CONTAINER_DESKTOP
                                        if (container == -100) {
                                            log(Log.INFO, TAG, "Workspace search widget long-pressed -> returning false for bottomSearch to allow adaptive popup position");
                                            return false;
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                            return chain.proceed();
                        });
                        log(Log.INFO, TAG, "Hooked OplusPopupContainerWithArrow.isShortcutAboveIconForBottomSearch");
                    } catch (Throwable ex) {
                        log(Log.WARN, TAG, "Failed to hook isShortcutAboveIconForBottomSearch: " + ex.getMessage());
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook OplusPopupContainerWithArrow: " + t.getMessage());
        }
    }

    /**
     * Hook Settings and LayoutCompat:
     * 1. Prevent ColorOS settings from removing 'launcher_dock_search_for_qsb' preference.
     * 2. Prevent desktop layout reload when toggling search switch:
     *    Hook BottomSearchCompat.applyLayoutCompat -> do nothing.
     *    Hook BottomSearchCompat.needChangeLayoutRow -> return false.
     */
    private void hookSettingsAndLayoutCompat(ClassLoader cl) {
        // 1. Unlock settings switch
        try {
            Class<?> prefGroupClass = Class.forName("androidx.preference.PreferenceGroup", false, cl);
            Class<?> prefClass = Class.forName("androidx.preference.Preference", false, cl);
            Method removePrefMethod = prefGroupClass.getDeclaredMethod("removePreference", prefClass);
            hook(removePrefMethod).intercept(chain -> {
                Object pref = chain.getArg(0);
                if (pref != null) {
                    try {
                        Method getKeyMethod = pref.getClass().getMethod("getKey");
                        String key = (String) getKeyMethod.invoke(pref);
                        if (KEY_QSB_PREF.equals(key)) {
                            log(Log.INFO, TAG, "Blocked removePreference for '" + KEY_QSB_PREF + "' (settings unlocked)");
                            return false;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "Hooked PreferenceGroup.removePreference");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook PreferenceGroup.removePreference: " + t.getMessage());
        }

        // 2. Suppress desktop layout reload and confirmation dialog on switch toggle
        try {
            Class<?> bscClass = Class.forName("com.android.launcher.bottomsearch.BottomSearchCompat", false, cl);
            for (Method m : bscClass.getDeclaredMethods()) {
                if ("applyLayoutCompat".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            log(Log.INFO, TAG, "Blocked BottomSearchCompat.applyLayoutCompat (prevented desktop reload)");
                            return null;
                        });
                        log(Log.INFO, TAG, "Hooked BottomSearchCompat.applyLayoutCompat -> no-op");
                    } catch (Throwable ex) {
                        log(Log.WARN, TAG, "Failed to hook applyLayoutCompat: " + ex.getMessage());
                    }
                }
                if ("needChangeLayoutRow".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            log(Log.INFO, TAG, "Blocked BottomSearchCompat.needChangeLayoutRow -> false");
                            return false;
                        });
                        log(Log.INFO, TAG, "Hooked BottomSearchCompat.needChangeLayoutRow -> false");
                    } catch (Throwable ex) {
                        log(Log.WARN, TAG, "Failed to hook needChangeLayoutRow: " + ex.getMessage());
                    }
                }
                if ("needShowAlert".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            log(Log.INFO, TAG, "Blocked BottomSearchCompat.needShowAlert -> false (no dialog prompt)");
                            return false;
                        });
                        log(Log.INFO, TAG, "Hooked BottomSearchCompat.needShowAlert -> false");
                    } catch (Throwable ex) {
                        log(Log.WARN, TAG, "Failed to hook needShowAlert: " + ex.getMessage());
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook BottomSearchCompat: " + t.getMessage());
        }

        // 3. Hook LauncherQsbSettingsFragment.needShowLayoutCompatDialog -> return false
        try {
            Class<?> lqsfClass = Class.forName("com.android.launcher.settings.LauncherQsbSettingsFragment", false, cl);
            for (Method m : lqsfClass.getDeclaredMethods()) {
                if ("needShowLayoutCompatDialog".equals(m.getName())) {
                    try {
                        hook(m).intercept(chain -> {
                            log(Log.INFO, TAG, "Blocked LauncherQsbSettingsFragment.needShowLayoutCompatDialog -> false (no dialog prompt)");
                            return false;
                        });
                        log(Log.INFO, TAG, "Hooked LauncherQsbSettingsFragment.needShowLayoutCompatDialog -> false");
                    } catch (Throwable ex) {
                        log(Log.WARN, TAG, "Failed to hook needShowLayoutCompatDialog: " + ex.getMessage());
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook LauncherQsbSettingsFragment: " + t.getMessage());
        }
    }

    private boolean isRecentGoogleActive() {
        return sLastClickSource != CLICK_SOURCE_NONE && (System.currentTimeMillis() - sLastClickTime < 300000);
    }

    private boolean isRecentBottomActive() {
        return sLastClickSource == CLICK_SOURCE_BOTTOM && (System.currentTimeMillis() - sLastClickTime < 300000);
    }

    private boolean isRecentWorkspaceActive() {
        return sLastClickSource == CLICK_SOURCE_WORKSPACE && (System.currentTimeMillis() - sLastClickTime < 300000);
    }

    private View resolveLauncherView(ClassLoader cl, Object qtmInstance, Object targetOrTargets, Object originalRes) {
        if (!isGoogleTarget(targetOrTargets)) {
            return (View) originalRes;
        }

        // 1. If originalRes is already a valid View NOT in bottom search, respect workspace widget
        if (originalRes instanceof View) {
            View origView = (View) originalRes;
            if (!isViewInBottomSearch(origView, cl)) {
                if (!isRecentBottomActive()) {
                    log(Log.INFO, TAG, "resolveLauncherView: preserving original workspace widget view: " + origView);
                    return origView;
                }
            }
        }

        // 2. If recent click was on a workspace widget, return that workspace widget
        if (isRecentWorkspaceActive()) {
            if (sLastClickedWorkspaceWidget != null) {
                View wsView = sLastClickedWorkspaceWidget.get();
                if (wsView != null && wsView.isAttachedToWindow() && !isViewInBottomSearch(wsView, cl)) {
                    log(Log.INFO, TAG, "resolveLauncherView: returning clicked workspace widget: " + wsView);
                    return wsView;
                }
            }
            View topWidget = findTopGoogleSearchWidget(getLauncherFromContext(cl));
            if (topWidget != null) {
                log(Log.INFO, TAG, "resolveLauncherView: returning fallback top widget: " + topWidget);
                return topWidget;
            }
        }

        // 3. Otherwise, return bottom search widget
        View bottomWidget = getBottomSearchWidgetView(cl, qtmInstance);
        if (bottomWidget != null) {
            log(Log.INFO, TAG, "resolveLauncherView: returning bottom search widget: " + bottomWidget);
            return bottomWidget;
        }

        return (View) originalRes;
    }

    private View getBottomSearchWidgetView(ClassLoader cl, Object qtmInstance) {
        // 1. Primary path: BottomSearchManager.INSTANCE.getBottomView()
        try {
            Class<?> bsmClass = Class.forName("com.android.launcher.bottomsearch.BottomSearchManager", false, cl);
            Object bsm = bsmClass.getField("INSTANCE").get(null);
            Method getBottomView = bsmClass.getDeclaredMethod("getBottomView");
            Object bottomContainer = getBottomView.invoke(bsm);
            if (bottomContainer != null) {
                try {
                    Method getWidgetView = bottomContainer.getClass().getDeclaredMethod("getSearchBoxWidgetView");
                    Object widgetView = getWidgetView.invoke(bottomContainer);
                    if (widgetView instanceof View) {
                        return (View) widgetView;
                    }
                } catch (Throwable ignored) {
                }
                if (bottomContainer instanceof View) {
                    return (View) bottomContainer;
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed getBottomSearchWidgetView via BottomSearchManager: " + t.getMessage());
        }

        // 2. Secondary path: qtmInstance.mLauncher.getDragLayer()
        if (qtmInstance != null) {
            try {
                Field mLauncherField = qtmInstance.getClass().getDeclaredField("mLauncher");
                mLauncherField.setAccessible(true);
                Object launcher = mLauncherField.get(qtmInstance);
                if (launcher != null) {
                    Method getDragLayer = launcher.getClass().getMethod("getDragLayer");
                    ViewGroup dragLayer = (ViewGroup) getDragLayer.invoke(launcher);
                    if (dragLayer != null) {
                        Class<?> containerClass = Class.forName("com.android.launcher.bottomsearch.BottomSearchBoxContainerView", false, cl);
                        for (int i = 0; i < dragLayer.getChildCount(); i++) {
                            View child = dragLayer.getChildAt(i);
                            if (containerClass.isInstance(child)) {
                                try {
                                    Method getWidgetView = child.getClass().getDeclaredMethod("getSearchBoxWidgetView");
                                    Object widgetView = getWidgetView.invoke(child);
                                    if (widgetView instanceof View) {
                                        return (View) widgetView;
                                    }
                                } catch (Throwable ignored) {
                                }
                                return child;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private View extractLauncherAppWidgetHostView(View view) {
        if (view == null) return null;
        if (view instanceof AppWidgetHostView) {
            return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            try {
                Method getWidget = view.getClass().getDeclaredMethod("getSearchBoxWidgetView");
                Object w = getWidget.invoke(view);
                if (w instanceof AppWidgetHostView) {
                    return (View) w;
                }
            } catch (Throwable ignored) {
            }
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child instanceof AppWidgetHostView) {
                    return child;
                }
                if (child instanceof ViewGroup) {
                    View sub = extractLauncherAppWidgetHostView(child);
                    if (sub != null) return sub;
                }
            }
        }
        return view;
    }

    private View findTopGoogleSearchWidget(Object launcherObj) {
        if (launcherObj == null) return null;
        try {
            Method getWorkspace = launcherObj.getClass().getMethod("getWorkspace");
            ViewGroup workspace = (ViewGroup) getWorkspace.invoke(launcherObj);
            if (workspace != null) {
                return findGoogleWidgetInViewGroup(workspace);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private View findGoogleWidgetInViewGroup(ViewGroup vg) {
        if (vg == null) return null;
        int count = vg.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = vg.getChildAt(i);
            if (child instanceof AppWidgetHostView) {
                AppWidgetProviderInfo info = ((AppWidgetHostView) child).getAppWidgetInfo();
                if (isValidSearchWidget(info)) {
                    return child;
                }
            }
            if (child instanceof ViewGroup) {
                View found = findGoogleWidgetInViewGroup((ViewGroup) child);
                if (found != null) return found;
            }
        }
        return null;
    }

    private View findEnclosingWidgetView(View v) {
        View curr = v;
        while (curr != null) {
            if (curr instanceof AppWidgetHostView) {
                return curr;
            }
            if (curr.getParent() instanceof View) {
                curr = (View) curr.getParent();
            } else {
                break;
            }
        }
        return null;
    }

    private boolean isGoogleInteraction(View view, PendingIntent pi) {
        if (pi != null) {
            String creatorPkg = pi.getCreatorPackage();
            if (GOOGLE_QSB_PKG.equals(creatorPkg)) return true;
            Intent intent = null;
            try {
                Method getIntent = PendingIntent.class.getMethod("getIntent");
                intent = (Intent) getIntent.invoke(pi);
            } catch (Throwable ignored) {
            }
            if (intent != null) {
                if (GOOGLE_QSB_PKG.equals(intent.getPackage())) return true;
                if (intent.getComponent() != null && GOOGLE_QSB_PKG.equals(intent.getComponent().getPackageName())) return true;
            }
        }
        if (view != null) {
            View enclosing = findEnclosingWidgetView(view);
            if (enclosing instanceof AppWidgetHostView) {
                AppWidgetProviderInfo pInfo = ((AppWidgetHostView) enclosing).getAppWidgetInfo();
                if (pInfo != null && pInfo.provider != null && GOOGLE_QSB_PKG.equals(pInfo.provider.getPackageName())) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isGoogleTaskView(Object taskView) {
        if (taskView == null) return false;
        try {
            Method getTask = taskView.getClass().getMethod("getTask");
            Object task = getTask.invoke(taskView);
            if (task != null) {
                Field keyField = task.getClass().getField("key");
                Object key = keyField.get(task);
                if (key != null) {
                    Method getComp = key.getClass().getMethod("getComponent");
                    ComponentName cn = (ComponentName) getComp.invoke(key);
                    if (cn != null && GOOGLE_QSB_PKG.equals(cn.getPackageName())) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Method getFirstTask = taskView.getClass().getMethod("getFirstTask");
            Object task = getFirstTask.invoke(taskView);
            if (task != null) {
                Field keyField = task.getClass().getField("key");
                Object key = keyField.get(task);
                if (key != null) {
                    Method getComp = key.getClass().getMethod("getComponent");
                    ComponentName cn = (ComponentName) getComp.invoke(key);
                    if (cn != null && GOOGLE_QSB_PKG.equals(cn.getPackageName())) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private boolean isGoogleTarget(Object targetOrTargets) {
        if (targetOrTargets == null) {
            return false;
        }
        if (targetOrTargets.getClass().isArray()) {
            int len = Array.getLength(targetOrTargets);
            for (int i = 0; i < len; i++) {
                Object t = Array.get(targetOrTargets, i);
                if (checkSingleGoogleTarget(t)) {
                    return true;
                }
            }
            return false;
        }
        return checkSingleGoogleTarget(targetOrTargets);
    }

    private boolean checkSingleGoogleTarget(Object target) {
        if (target == null) return false;
        try {
            Field launchPkgField = target.getClass().getField("launchPkg");
            String launchPkg = (String) launchPkgField.get(target);
            if (GOOGLE_QSB_PKG.equals(launchPkg)) {
                return true;
            }
        } catch (Throwable ignored) {
        }

        try {
            Field taskInfoField = target.getClass().getField("taskInfo");
            Object taskInfo = taskInfoField.get(target);
            if (taskInfo != null) {
                String[] compFields = {"topActivity", "realActivity", "baseActivity", "origActivity"};
                for (String fName : compFields) {
                    try {
                        Field f = taskInfo.getClass().getField(fName);
                        ComponentName cn = (ComponentName) f.get(taskInfo);
                        if (cn != null && GOOGLE_QSB_PKG.equals(cn.getPackageName())) {
                            return true;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            String s = target.toString();
            if (s != null && s.contains(GOOGLE_QSB_PKG)) {
                return true;
            }
        } catch (Throwable ignored) {
        }

        return false;
    }

    private boolean isDescendantOfWorkspace(View v) {
        if (v == null) return false;
        android.view.ViewParent curr = v.getParent();
        while (curr != null) {
            String name = curr.getClass().getName();
            if (name.contains("Workspace") || name.contains("CellLayout")) {
                return true;
            }
            curr = curr.getParent();
        }
        return false;
    }

    private boolean isViewInBottomSearch(View v, ClassLoader cl) {
        if (v == null) return false;
        try {
            if (isDescendantOfWorkspace(v)) {
                return false;
            }

            Class<?> containerClass = null;
            try {
                containerClass = Class.forName("com.android.launcher.bottomsearch.BottomSearchBoxContainerView", false, cl);
            } catch (Throwable ignored) {
            }

            View curr = v;
            while (curr != null) {
                if (containerClass != null && containerClass.isInstance(curr)) {
                    return true;
                }
                String name = curr.getClass().getName();
                if (name.contains("BottomSearchBoxContainerView") || name.contains("BottomSearch")) {
                    return true;
                }
                if (curr.getParent() instanceof View) {
                    curr = (View) curr.getParent();
                } else {
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isValidSearchWidget(AppWidgetProviderInfo info) {
        if (info == null || info.provider == null) {
            return false;
        }
        if (!GOOGLE_QSB_PKG.equals(info.provider.getPackageName())) {
            return false;
        }
        String className = info.provider.getClassName();
        if (VALID_SEARCH_WIDGET_CLASSES.contains(className)) {
            return true;
        }
        String lower = className.toLowerCase(Locale.ROOT);
        if (lower.contains("smartspace") || lower.contains("glance") || lower.contains("weather") || lower.contains("stock")
                || lower.contains("battery") || lower.contains("clock") || lower.contains("soundsearch") || lower.contains("audio")) {
            return false;
        }
        try {
            int category = info.widgetCategory;
            if ((category & 0x4) != 0) { // WIDGET_CATEGORY_SEARCHBOX
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private ComponentName getAvailableGoogleSearchWidgetComponent(Context context) {
        ComponentName defaultComp = new ComponentName(GOOGLE_QSB_PKG, PROVIDER_CLASS_DEFAULT);
        ComponentName altComp = new ComponentName(GOOGLE_QSB_PKG, PROVIDER_CLASS_ALT);
        if (context == null) {
            return defaultComp;
        }

        try {
            AppWidgetManager awm = AppWidgetManager.getInstance(context);
            List<AppWidgetProviderInfo> providers = null;
            try {
                Method getProvidersForPkg = AppWidgetManager.class.getMethod("getInstalledProvidersForPackage", String.class, UserHandle.class);
                providers = (List<AppWidgetProviderInfo>) getProvidersForPkg.invoke(awm, GOOGLE_QSB_PKG, Process.myUserHandle());
            } catch (Throwable ignored) {
                providers = awm.getInstalledProviders();
            }

            if (providers != null) {
                for (AppWidgetProviderInfo info : providers) {
                    if (info.provider != null && PROVIDER_CLASS_DEFAULT.equals(info.provider.getClassName())) {
                        log(Log.INFO, TAG, "Found primary Google search widget provider: " + info.provider);
                        return info.provider;
                    }
                }
                for (AppWidgetProviderInfo info : providers) {
                    if (info.provider != null && PROVIDER_CLASS_ALT.equals(info.provider.getClassName())) {
                        log(Log.INFO, TAG, "Found alternate Google search widget provider: " + info.provider);
                        return info.provider;
                    }
                }
                for (AppWidgetProviderInfo info : providers) {
                    if (isValidSearchWidget(info)) {
                        log(Log.INFO, TAG, "Found valid Google search widget provider: " + info.provider);
                        return info.provider;
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Error querying installed providers: " + t.getMessage());
        }

        try {
            PackageManager pm = context.getPackageManager();
            int state1 = pm.getComponentEnabledSetting(defaultComp);
            if (state1 == PackageManager.COMPONENT_ENABLED_STATE_ENABLED || state1 == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) {
                return defaultComp;
            }
            int state2 = pm.getComponentEnabledSetting(altComp);
            if (state2 == PackageManager.COMPONENT_ENABLED_STATE_ENABLED || state2 == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) {
                return altComp;
            }
        } catch (Throwable ignored) {
        }

        return defaultComp;
    }

    private boolean isGoogleAppInstalled(Context context) {
        if (context == null) return true;
        try {
            PackageManager pm = context.getPackageManager();
            pm.getPackageInfo(GOOGLE_QSB_PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    private Object getLauncherFromContext(ClassLoader cl) {
        try {
            Class<?> taskbarUtilsClass = Class.forName("com.android.launcher3.taskbar.TaskbarUtils", false, cl);
            Method getOplusLauncher = taskbarUtilsClass.getDeclaredMethod("getOplusLauncher");
            Object launcher = getOplusLauncher.invoke(null);
            if (launcher != null) return launcher;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> launcherClass = Class.forName("com.android.launcher.Launcher", false, cl);
            Method getLauncher = launcherClass.getMethod("getLauncher", Context.class);
            Class<?> appClass = Class.forName("com.android.common.LauncherApplication", false, cl);
            Context ctx = (Context) appClass.getMethod("getAppContext").invoke(null);
            if (ctx != null) {
                Object launcher = getLauncher.invoke(null, ctx);
                if (launcher != null) return launcher;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}