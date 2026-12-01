package com.z.tgpurify;



import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;

/**
 * 模块入口，由 META-INF/xposed/java_init.list 登记。
 */
public class ModuleMain extends XposedModule {

    static final String TAG = TgAccel.TAG;

    static final String PKG_WEB = "org.telegram.messenger.web";   // 官网版
    static final String PKG_PLAY = "org.telegram.messenger";      // Play 版

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log(4, TAG, "模块加载 process=" + param.getProcessName()
                + " framework=" + getFrameworkName() + " " + getFrameworkVersion()
                + " api=" + getApiVersion());
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        String pkg = param.getPackageName();
        if (!PKG_WEB.equals(pkg) && !PKG_PLAY.equals(pkg)) {
            return;
        }
        long versionCode = versionCodeOf(param.getApplicationInfo());
        log(4, TAG, "命中 " + pkg + " versionCode=" + versionCode);
        TgAccel.install(this, param.getDefaultClassLoader(), pkg, versionCode);
        UiPurify.install(this, param.getDefaultClassLoader(), pkg);
    }

    /** 编译用的 android.jar 里没有这两个成员，运行时反射取，避免编译期依赖。 */
    private static long versionCodeOf(android.content.pm.ApplicationInfo ai) {
        if (ai == null) return 0;
        try {
            Object v = ai.getClass().getMethod("getLongVersionCode").invoke(ai);
            if (v instanceof Number) return ((Number) v).longValue();
        } catch (Throwable ignore) {
        }
        try {
            Object v = ai.getClass().getField("versionCode").get(ai);
            if (v instanceof Number) return ((Number) v).longValue();
        } catch (Throwable ignore) {
        }
        return 0;
    }
}
