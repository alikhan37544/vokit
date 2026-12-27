package com.vokit.workspace;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.Application;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Point;
import android.graphics.drawable.Drawable;
import android.content.ComponentName;
import android.content.Context;
import android.content.IContentProvider;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.IInterface;
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** Hidden framework bridges used by the shell-privileged workspace helper. */
@SuppressLint("PrivateApi,DiscouragedPrivateApi,BlockedPrivateApi")
final class WorkspaceEnv {
    private static final String TAG = "VokitWorkspace";
    private static Class<?> activityThreadClass;
    private static Object activityThread;
    private static DisplayManager displayManager;
    private static InputManager inputManager;
    private static IInterface activityManager;
    private static Method startActivityAsUser;
    private static Method injectInputEvent;
    private static Method setDisplayId;
    private static Method getContentProviderExternalMethod;
    private static boolean getContentProviderExternalNewVersion = true;
    private static PowerManager.WakeLock wakeLock;
    private static PowerManager.WakeLock screenWakeLock;
    private static volatile boolean forcedPanelOff;
    private static Class<?> displayControlClass;
    private static boolean displayControlTried;

    private WorkspaceEnv() {
    }

    static void init() throws Exception {
        if (android.os.Looper.myLooper() == null) {
            android.os.Looper.prepare();
            android.os.Looper looper = android.os.Looper.myLooper();
            synchronized (android.os.Looper.class) {
                Field mainLooper = android.os.Looper.class.getDeclaredField("sMainLooper");
                mainLooper.setAccessible(true);
                mainLooper.set(null, looper);
            }
        }
        activityThreadClass = Class.forName("android.app.ActivityThread");
        Constructor<?> constructor = activityThreadClass.getDeclaredConstructor();
        constructor.setAccessible(true);
        activityThread = constructor.newInstance();
        Field current = activityThreadClass.getDeclaredField("sCurrentActivityThread");
        current.setAccessible(true);
        current.set(null, activityThread);
        Field systemThread = activityThreadClass.getDeclaredField("mSystemThread");
        systemThread.setAccessible(true);
        systemThread.setBoolean(activityThread, true);

        if (Build.VERSION.SDK_INT >= 31) {
            try {
                Class<?> configurationController = Class.forName("android.app.ConfigurationController");
                Class<?> internal = Class.forName("android.app.ActivityThreadInternal");
                Constructor<?> c = configurationController.getDeclaredConstructor(internal);
                c.setAccessible(true);
                Object controller = c.newInstance(activityThread);
                Field field = activityThreadClass.getDeclaredField("mConfigurationController");
                field.setAccessible(true);
                field.set(activityThread, controller);
            } catch (Throwable ignored) {
            }
        }
        try {
            Class<?> bindDataClass = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> c = bindDataClass.getDeclaredConstructor();
            c.setAccessible(true);
            Object bindData = c.newInstance();
            ApplicationInfo applicationInfo = new ApplicationInfo();
            applicationInfo.packageName = FakeContext.PACKAGE_NAME;
            Field appInfo = bindDataClass.getDeclaredField("appInfo");
            appInfo.setAccessible(true);
            appInfo.set(bindData, applicationInfo);
            Field bound = activityThreadClass.getDeclaredField("mBoundApplication");
            bound.setAccessible(true);
            bound.set(activityThread, bindData);
        } catch (Throwable ignored) {
        }
        try {
            Application application = Instrumentation.newApplication(Application.class, FakeContext.get());
            Field initial = activityThreadClass.getDeclaredField("mInitialApplication");
            initial.setAccessible(true);
            initial.set(activityThread, application);
        } catch (Throwable ignored) {
        }

        displayManager = DisplayManager.class.getDeclaredConstructor(Context.class)
                .newInstance(FakeContext.get());
        inputManager = (InputManager) FakeContext.get().getSystemService(Context.INPUT_SERVICE);

        Class<?> amNative = Class.forName("android.app.ActivityManagerNative");
        Method getDefault = amNative.getDeclaredMethod("getDefault");
        activityManager = (IInterface) getDefault.invoke(null);
        Class<?> appThread = Class.forName("android.app.IApplicationThread");
        Class<?> profiler = Class.forName("android.app.ProfilerInfo");
        startActivityAsUser = activityManager.getClass().getMethod("startActivityAsUser",
                appThread, String.class, Intent.class, String.class, IBinder.class, String.class,
                int.class, int.class, profiler, Bundle.class, int.class);

        injectInputEvent = InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
        setDisplayId = InputEvent.class.getMethod("setDisplayId", int.class);
    }

    static Context getSystemContext() {
        try {
            Method method = activityThreadClass.getDeclaredMethod("getSystemContext");
            Context context = (Context) method.invoke(activityThread);
            for (String name : new String[]{"mBasePackageName", "mOpPackageName", "mPackageName"}) {
                try {
                    Field field = context.getClass().getDeclaredField(name);
                    field.setAccessible(true);
                    field.set(context, FakeContext.PACKAGE_NAME);
                } catch (Throwable ignored) {
                }
            }
            return context;
        } catch (Throwable error) {
            throw new RuntimeException(error);
        }
    }

    static DisplayManager displayManager() {
        return displayManager;
    }

    static InputManager inputManager() {
        return inputManager;
    }

    static PackageManager packageManager() {
        return FakeContext.get().getPackageManager();
    }

    static IContentProvider getContentProviderExternal(String name, IBinder token) {
        try {
            if (getContentProviderExternalMethod == null) {
                try {
                    getContentProviderExternalMethod = activityManager.getClass()
                            .getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class);
                } catch (NoSuchMethodException old) {
                    getContentProviderExternalMethod = activityManager.getClass()
                            .getMethod("getContentProviderExternal", String.class, int.class, IBinder.class);
                    getContentProviderExternalNewVersion = false;
                }
            }
            Object holder;
            if (getContentProviderExternalNewVersion) {
                holder = getContentProviderExternalMethod.invoke(activityManager, name, 0, token, null);
            } else {
                holder = getContentProviderExternalMethod.invoke(activityManager, name, 0, token);
            }
            if (holder == null) {
                return null;
            }
            Field providerField = holder.getClass().getDeclaredField("provider");
            providerField.setAccessible(true);
            return (IContentProvider) providerField.get(holder);
        } catch (Throwable error) {
            System.err.println(TAG + ": content provider failed: " + error);
            return null;
        }
    }

    static JSONArray listApps() throws Exception {
        PackageManager pm = packageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> results = pm.queryIntentActivities(intent, 0);
        JSONArray apps = new JSONArray();
        for (ResolveInfo info : results) {
            ActivityInfo activity = info.activityInfo;
            if (activity == null || activity.packageName == null || activity.name == null) {
                continue;
            }
            JSONObject app = new JSONObject();
            app.put("package", activity.packageName);
            app.put("activity", activity.name);
            CharSequence label = info.loadLabel(pm);
            app.put("label", label == null ? activity.packageName : label.toString());
            try {
                Drawable drawable = info.loadIcon(pm);
                if (drawable != null) {
                    int size = 64;
                    Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(bitmap);
                    drawable.setBounds(0, 0, size, size);
                    drawable.draw(canvas);
                    ByteArrayOutputStream png = new ByteArrayOutputStream(4096);
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, png);
                    bitmap.recycle();
                    app.put("icon", android.util.Base64.encodeToString(png.toByteArray(), android.util.Base64.NO_WRAP));
                }
            } catch (Throwable error) {
                if (apps.length() < 3) {
                    System.err.println(TAG + ": icon failed for " + activity.packageName + ": " + error);
                }
            }
            apps.put(app);
        }
        return apps;
    }

    static synchronized void acquireWakeLock() {
        try {
            PowerManager power = (PowerManager) FakeContext.get().getSystemService(Context.POWER_SERVICE);
            if (wakeLock == null) {
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vokit:workspace");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Throwable error) {
            System.err.println(TAG + ": wake lock failed: " + error);
        }
    }

    static synchronized void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    static boolean isInteractive() {
        try {
            PowerManager power = (PowerManager) FakeContext.get().getSystemService(Context.POWER_SERVICE);
            return power.isInteractive();
        } catch (Throwable error) {
            return false;
        }
    }

    static boolean isForcedPanelOff() {
        return forcedPanelOff;
    }

    static synchronized boolean enterOffscreenInteractive() {
        try {
            PowerManager power = (PowerManager) FakeContext.get().getSystemService(Context.POWER_SERVICE);
            if (screenWakeLock == null) {
                int flags = PowerManager.FULL_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP;
                screenWakeLock = power.newWakeLock(flags, "vokit:workspace-offscreen");
                screenWakeLock.setReferenceCounted(false);
            }
            if (!screenWakeLock.isHeld()) {
                screenWakeLock.acquire();
            }
            for (int i = 0; i < 20 && !power.isInteractive(); i++) {
                Thread.sleep(50);
            }
            boolean off = setPhysicalDisplayPower(false);
            if (off) {
                forcedPanelOff = true;
            }
            return off;
        } catch (Throwable error) {
            System.err.println(TAG + ": offscreen interactive failed: " + error);
            return false;
        }
    }

    static synchronized void leaveOffscreenInteractive() {
        boolean restore = forcedPanelOff;
        forcedPanelOff = false;
        try {
            if (screenWakeLock != null && screenWakeLock.isHeld()) {
                screenWakeLock.release();
            }
        } catch (Throwable ignored) {
        }
        if (restore) {
            setPhysicalDisplayPower(true);
        }
    }

    private static IBinder physicalDisplayToken() {
        try {
            Class<?> surfaceControl = Class.forName("android.view.SurfaceControl");
            try {
                Method internal = surfaceControl.getDeclaredMethod("getInternalDisplayToken");
                internal.setAccessible(true);
                IBinder token = (IBinder) internal.invoke(null);
                if (token != null) {
                    return token;
                }
            } catch (Throwable ignored) {
            }
            try {
                Method ids = surfaceControl.getDeclaredMethod("getPhysicalDisplayIds");
                ids.setAccessible(true);
                long[] list = (long[]) ids.invoke(null);
                if (list != null && list.length > 0) {
                    Method tokenMethod = surfaceControl.getDeclaredMethod("getPhysicalDisplayToken", long.class);
                    tokenMethod.setAccessible(true);
                    IBinder token = (IBinder) tokenMethod.invoke(null, list[0]);
                    if (token != null) {
                        return token;
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                Method builtIn = surfaceControl.getDeclaredMethod("getBuiltInDisplay", int.class);
                builtIn.setAccessible(true);
                IBinder token = (IBinder) builtIn.invoke(null, 0);
                if (token != null) {
                    return token;
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
        if (!displayControlTried) {
            displayControlTried = true;
            try {
                Class<?> factory = Class.forName("com.android.internal.os.ClassLoaderFactory");
                Method create = factory.getDeclaredMethod("createClassLoader", String.class, String.class, String.class,
                        ClassLoader.class, int.class, boolean.class, String.class);
                create.setAccessible(true);
                String classpath = android.system.Os.getenv("SYSTEMSERVERCLASSPATH");
                ClassLoader loader = (ClassLoader) create.invoke(null, classpath, null, null,
                        ClassLoader.getSystemClassLoader(), 0, true, null);
                displayControlClass = loader.loadClass("com.android.server.display.DisplayControl");
                Method load = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
                load.setAccessible(true);
                load.invoke(Runtime.getRuntime(), displayControlClass, "android_servers");
            } catch (Throwable error) {
                System.err.println(TAG + ": display control init failed: " + error);
                displayControlClass = null;
            }
        }
        if (displayControlClass != null) {
            try {
                long[] list = (long[]) displayControlClass.getMethod("getPhysicalDisplayIds").invoke(null);
                if (list != null && list.length > 0) {
                    return (IBinder) displayControlClass.getMethod("getPhysicalDisplayToken", long.class)
                            .invoke(null, list[0]);
                }
            } catch (Throwable error) {
                System.err.println(TAG + ": display control token failed: " + error);
            }
        }
        return null;
    }

    static boolean setPhysicalDisplayPower(boolean on) {
        try {
            Class<?> surfaceControl = Class.forName("android.view.SurfaceControl");
            IBinder token = physicalDisplayToken();
            if (token == null) {
                System.err.println(TAG + ": no physical display token");
                return false;
            }
            Method set = surfaceControl.getDeclaredMethod("setDisplayPowerMode", IBinder.class, int.class);
            set.setAccessible(true);
            set.invoke(null, token, on ? 2 : 0);
            return true;
        } catch (Throwable error) {
            System.err.println(TAG + ": physical display power failed: " + error);
            return false;
        }
    }

    static boolean requestDisplayPower(int displayId, boolean on) {
        try {
            Class<?> cls = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Method getInstance = cls.getDeclaredMethod("getInstance");
            Object global = getInstance.invoke(null);
            try {
                Method request = cls.getMethod("requestDisplayPower", int.class, int.class);
                int state = on ? android.view.Display.STATE_ON : android.view.Display.STATE_OFF;
                return (Boolean) request.invoke(global, displayId, state);
            } catch (NoSuchMethodException old) {
                Method request = cls.getMethod("requestDisplayPower", int.class, boolean.class);
                return (Boolean) request.invoke(global, displayId, on);
            }
        } catch (Throwable error) {
            System.err.println(TAG + ": display power failed: " + error);
            return false;
        }
    }

    static VirtualDisplay createMirrorDisplay(String name, int width, int height, int sourceDisplayId, Surface surface) throws Exception {
        Method method = DisplayManager.class.getMethod("createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class);
        return (VirtualDisplay) method.invoke(null, name, width, height, sourceDisplayId, surface);
    }

    static int[] displayRealSize(int displayId) {
        try {
            android.view.Display display = displayManager.getDisplay(displayId);
            if (display != null) {
                Point point = new Point();
                display.getRealSize(point);
                return new int[]{point.x, point.y};
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static boolean launchHomeActivity(int displayId) {
        try {
            PackageManager pm = packageManager();
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo info = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (info == null || info.activityInfo == null) {
                return false;
            }
            return launchActivity(displayId, info.activityInfo.packageName, info.activityInfo.name);
        } catch (Throwable error) {
            System.err.println(TAG + ": home launch failed: " + error);
            return false;
        }
    }

    static boolean launchActivity(int displayId, String packageName, String activityName) {
        try {
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            if (activityName != null && !activityName.isEmpty()) {
                intent.setComponent(new ComponentName(packageName, activityName));
            } else {
                intent.setPackage(packageName);
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Bundle options = null;
            if (Build.VERSION.SDK_INT >= 26) {
                android.app.ActivityOptions launch = android.app.ActivityOptions.makeBasic();
                launch.setLaunchDisplayId(displayId);
                options = launch.toBundle();
            }
            startActivityAsUser.invoke(activityManager, null, FakeContext.PACKAGE_NAME, intent, null,
                    null, null, 0, 0, null, options, -2);
            return true;
        } catch (Throwable error) {
            System.err.println(TAG + ": launch failed: " + error);
            return false;
        }
    }

    static boolean inject(InputEvent event, int displayId) {
        try {
            setDisplayId.invoke(event, displayId);
            boolean result = (Boolean) injectInputEvent.invoke(inputManager, event, 0);
            if (!result) {
                System.err.println(TAG + ": input injection returned false");
            }
            return result;
        } catch (Throwable error) {
            System.err.println(TAG + ": input failed: " + error);
            if (error.getCause() != null) {
                System.err.println(TAG + ": cause: " + error.getCause());
            }
            return false;
        }
    }

    static boolean key(int displayId, int action, int keyCode, int metaState) {
        long now = SystemClock.uptimeMillis();
        KeyEvent event = new KeyEvent(now, now, action, keyCode, 0, metaState, 0, 0, 0, 0);
        return inject(event, displayId);
    }

    static boolean text(int displayId, String value) {
        KeyCharacterMap map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        KeyEvent[] events = map.getEvents(value.toCharArray());
        if (events == null) {
            return false;
        }
        for (KeyEvent event : events) {
            if (!inject(event, displayId)) {
                return false;
            }
        }
        return true;
    }
}
