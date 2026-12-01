package com.z.tgpurify;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.libxposed.api.XposedModule;

/**
 * 界面净化。
 *
 * 关键思路：不再「先建出来再删」（那样必然闪一帧），而是在它进入视图树的
 * 那一刻（ViewGroup.addView）就掐断，让它从来没存在过。
 *
 * Telegram 13.4.0 混淆映射（1264x2780 / density 560）：
 *
 *   ed3                聊天列表根容器（extends tba）
 *   ├── kd3 ×2         每页容器（一个是文件夹页）
 *   │   └── hd3        会话 RecyclerListView（extends yh0）
 *   │       ├── f93    会话行（左滑手势在这一层）
 *   │       └── td3    列表底部「点击以开始新聊天」footer
 *   ├── v10            ActionBar（extends org.telegram.ui.ActionBar.a）
 *   │   ├── q6         菜单容器（a.F），三点菜单项 q7 往这里加
 *   │   └── z5         标题区（a.G0），里面是 bba
 *   ├── yc3            顶部搜索框
 *   ├── fi4 ×2         右下角悬浮球（发帖/相机）
 *   └── ...
 *
 *   yh0 的三种内边距：
 *     g3  列表项起点（item 屏幕 y 就等于 g3）
 *     f3  A1() 给的让位高度，同时 topMargin = -f3
 *     onMeasure 里 super.setPadding(l, g3 + f3, r, bottom)
 *   → 只调 g3 就能决定第一条落在哪
 */
final class UiPurify {

    static final String TAG = TgAccel.TAG;

    /** true = 只 dump 不改（探针模式） */
    static final boolean PROBE_ONLY = false;
    /** true = 每次视图树变化都 dump 一份到 logcat */
    static final boolean DUMP_TREE = false;
    /** true = 打印候选控件的触摸事件（定位左滑到底是谁在处理） */
    static final boolean TOUCH_PROBE = false;

    private static final long TICK_FAST = 120L;
    private static final long TICK_SLOW = 600L;
    private static final int FAST_TICKS = 12;
    private static final int MAX_TICKS = 800;

    // ==== 混淆类名（Telegram 13.4.0 / 73719）====
    private static final String C_ED3 = "ed3";   // 聊天列表根
    private static final String C_V10 = "v10";   // ActionBar
    private static final String C_YC3 = "yc3";   // 顶部搜索框
    private static final String C_FI4 = "fi4";   // 悬浮球
    private static final String C_Q6 = "q6";     // ActionBarMenu
    private static final String C_HD3 = "hd3";   // 会话 RecyclerListView
    private static final String C_TD3 = "td3";   // 列表底部 footer
    private static final String C_F93 = "f93";   // 会话行
    private static final String C_TAB_BG = "na6";
    private static final String C_TAB_PILL = "sa6";
    private static final String C_TAB_SPACER = "uyb";
    private static final String C_TABS = "xt0";   // 底部 tab 栏容器（ActionBarLayout.F）

    // ==== 设置页（b1a）====
    //   t41  页面根（b1a.b）
    //   faa  新版顶栏（b1a.simpleActionBar）
    //   maa  顶栏右侧那枚胶囊，里面装着 naa(=q7) 搜索 + 三点
    //   caa  顶栏左上角返回按钮（extends View）
    //   u0a  顶部大头像的折叠容器（b1a.F），浮在列表之上
    //   b1a.I 头像右下角的拍照徽章：34dp 见方的 FrameLayout，祖先 t41
    private static final String C_FAA = "faa";
    private static final String C_MAA = "maa";
    private static final String C_CAA = "caa";
    private static final String C_U0A = "u0a";
    private static final String C_T41 = "t41";
    /** 设置页的列表本体（yxb extends RecyclerListView） */
    private static final String C_YXB = "yxb";

    /** 设置页要从行目录里删掉的标题（中英双语） */
    private static final String[] BLOCK_TITLES = {
            "Telegram 高级版", "Telegram 星星", "Telegram 企业版", "发送礼物",
            "帮助",
            "向我们提问", "Telegram 常见问题", "Telegram 功能", "隐私政策",
            "Telegram Premium", "Telegram Stars", "Telegram Business", "Send a Gift",
            "Help",
            "Ask a Question", "Telegram FAQ", "Telegram Features", "Privacy Policy",
    };

    // ==== 缓存的 Class 引用，用 == 比较，避免每次 addView 都做字符串比较 ====
    private static Class<?> K_ED3, K_V10, K_YC3, K_FI4, K_Q6, K_HD3, K_TD3, K_F93, K_YH0, K_ND3, K_OD3, K_DC3,
            K_Y0A, K_U75, K_Y9B, K_TABS, K_TABB, K_TABP, K_TABSP, K_FAA, K_MAA, K_CAA, K_U0A, K_T41, K_YXB;

    private static XposedModule sMod;
    private static final Handler H = new Handler(Looper.getMainLooper());
    private static final List<WeakReference<Activity>> sActs = new ArrayList<>();

    /** 主界面 ActionBar 的菜单容器 */
    private static final Set<Object> MAIN_MENUS = Collections.newSetFromMap(new IdentityHashMap<>());
    /** 已经处理过的会话列表 */
    private static final Set<Object> MAIN_LISTS = Collections.newSetFromMap(new IdentityHashMap<>());
    /** 已经摘过进场动画的会话列表 */
    private static final Set<Object> MAIN_ANIM = Collections.newSetFromMap(new IdentityHashMap<>());
    /** f93 实例 → 按下时的 x / y（用来抹平横向位移） */
    private static final Map<Object, Float> DOWN_X = new IdentityHashMap<>();
    private static final Map<Object, Float> DOWN_Y = new IdentityHashMap<>();
    /** 正在被「左滑吃掉」的会话列表（一次手势周期内有效） */
    private static final Set<Object> LIST_EAT = Collections.newSetFromMap(new IdentityHashMap<>());
    /** 正在被「左滑吃掉」的会话行（一次手势周期内有效） */
    private static final Set<Object> ROW_EAT = Collections.newSetFromMap(new IdentityHashMap<>());
    /** 设置主页顶栏上的 caa（左上角「我的二维码」键），只对这几枚停止绘制 */
    private static final Set<Object> SETTINGS_KEYS = Collections.newSetFromMap(new IdentityHashMap<>());
    /** 带「搜索+三点」胶囊的那一台顶栏 = 设置主页顶栏（子页面没有胶囊） */
    private static final Set<Object> SETTINGS_BARS = Collections.newSetFromMap(new IdentityHashMap<>());

    /** 设置主页那台顶栏 → 我们补的「设置」标题 */
    private static final Map<Object, View> SET_TITLES = new IdentityHashMap<>();
    /** 底栏「设置」tab，用来跳设置页 */
    private static View sSettingsTab;
    /** 设置 tab 自己的点击监听器（tab 被删后仍可调用它的 onClick 触发本体导航） */
    private static View.OnClickListener sSettingsClick;
    private static boolean sTopIconsDone;
    /** ActionBar 高度，会话列表的起点 */
    private static int sBarH;
    private static Field sF_f3;
    private static Field sF_b3;
    private static Field sF_p;
    private static Field sF_menu;
    private static Field sF_backIcon;
    private static int sDbgBack;
    private static int sOverLog;
    private static ClassLoader sModCl;
    private static Method sSetItemAnimator;
    private static Method sSetMeasured;
    private static int sAnimLog;

    /** 列表顶部到第一条会话之间留的呼吸间距（dp）：0 = 第一条紧贴标题栏下方 */
    private static final float TOP_GAP_DP = 0f;
    private static int sDbg;
    private static int sMoveLog;
    private static int sTicks;
    private static int sDumps;
    private static int sPurified;
    private static String sLastSig = "";

    private UiPurify() {
    }

    static void install(XposedModule m, ClassLoader cl, String pkg) {
        sMod = m;
        sModCl = cl;

        K_ED3 = load(cl, C_ED3);
        K_V10 = load(cl, C_V10);
        K_YC3 = load(cl, C_YC3);
        K_FI4 = load(cl, C_FI4);
        K_Q6 = load(cl, C_Q6);
        K_HD3 = load(cl, C_HD3);
        K_TD3 = load(cl, C_TD3);
        K_F93 = load(cl, C_F93);
        K_YH0 = load(cl, "yh0");
        K_ND3 = load(cl, "nd3");
        K_OD3 = load(cl, "od3");
        K_DC3 = load(cl, "dc3");
        K_Y0A = load(cl, "y0a");
        K_U75 = load(cl, "u75");
        K_Y9B = load(cl, "y9b");
        K_TABS = load(cl, C_TABS);
        K_TABB = load(cl, C_TAB_BG);
        K_TABP = load(cl, C_TAB_PILL);
        K_TABSP = load(cl, C_TAB_SPACER);
        K_FAA = load(cl, C_FAA);
        K_MAA = load(cl, C_MAA);
        K_CAA = load(cl, C_CAA);
        K_U0A = load(cl, C_U0A);
        K_T41 = load(cl, C_T41);
        K_YXB = load(cl, C_YXB);

        // ===== 一、兜底净化（Activity 生命周期 + 视图树巡检） =====
        hookActivity(m);

        // ===== 二、主界面顶部 + 列表（搜索框、标题、底栏、footer 等根源拦截） =====
        hookAddView(m);
        hookVersionText(m);
        hookListMeasure(m);
        hookFooter(m);
        hookPageClip(m);
        hookTopInset(m);
        hookTopGlow(m, cl);
        hookGlass(m, cl);
        hookB1(m, cl);
        hookBottomInset(m, cl);

        // ===== 三、设置页（顶部整块删除 + 左上角键 + 标题） =====
        hookKeyDraw(m);

        // ===== 四、左滑手势（聊天列表左滑「已读」截断） =====
        hookSwipe(m);

        // —— 临时诊断：看清横向拖动到底被谁接走了 ——
        if (TOUCH_PROBE) {
            probeTouch(m, K_ED3, "dispatchTouchEvent");
            probeTouch(m, K_ED3, "onInterceptTouchEvent");
            probeTouch(m, K_ED3, "onTouchEvent");
            Class<?> kd3 = load(cl, "kd3");
            probeTouch(m, kd3, "onInterceptTouchEvent");
            probeTouch(m, kd3, "dispatchTouchEvent");
            probeTouch(m, K_HD3, "dispatchTouchEvent");
            probeTouch(m, K_F93, "onTouchEvent");
        }

        // ===== 五、设置页行目录过滤（删掉 Premium/帮助 等入口） =====
        hookSettings(m, cl);

        // ===== 六、功能增强（翻译解锁） =====
        hookPremium(m, cl);

        // ===== 七、底栏（底部导航栏隐藏，保留「设置」tab 供齿轮点击） =====
        hookTabContainer(m, cl);

        if (TOUCH_PROBE) {
            probeTouch(m, load(cl, "fu0"), "dispatchTouchEvent");
            probeTouch(m, K_ED3, "dispatchTouchEvent");
            probeTouch(m, K_ED3, "onInterceptTouchEvent");
            probeTouch(m, K_ED3, "onTouchEvent");
            for (String cn : new String[]{"s6c", "th8", "t41", "rk3", "wt5", "kd3"}) {
                Class<?> k = load(cl, cn);
                probeTouch(m, k, "onInterceptTouchEvent");
                probeTouch(m, k, "onTouchEvent");
            }
        }

        m.log(4, TAG, "✓ UI 净化已挂载 pkg=" + pkg + (PROBE_ONLY ? " 模式=只读" : " 模式=根源净化"));
    }

    // ================= 反射 / 工具函数 =================

    private static Class<?> load(ClassLoader cl, String name) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable t) {
            sMod.log(5, TAG, "⚠ 类未找到: " + name);
            return null;
        }
    }

    // ================= 主界面根源拦截（顶部 + 底栏 + 设置页顶部整块） =================

    /**
     * 所有「闪一下」的根源都在这里解决：
     * ed3 加子视图时，搜索框 / 悬浮球直接不放进去；ActionBar 放进去的同一刻就登记好、
     * 接管菜单，后面 addItem 的菜单项一律丢弃。底栏（容器/背景/胶囊/占位条）压成 0 尺寸；
     * 设置页顶部整块（右上胶囊、大头像容器、拍照徽章、版本号行）在这里从不进视图树。
     */
    private static void hookAddView(XposedModule m) {
        try {
            Method av = ViewGroup.class.getDeclaredMethod(
                    "addView", View.class, int.class, ViewGroup.LayoutParams.class);
            m.hook(av).intercept(chain -> {
                Object self = chain.getThisObject();
                View child = (View) chain.getArg(0);
                if (child == null) return chain.proceed();
                Class<?> sc = self.getClass();
                Class<?> cc = child.getClass();

                // 底部 tab 栏：容器 + 背景 + 药丸 + 占位条。
                // 注意不能直接 return null —— Telegram 之后会对这些视图下发窗口边距
                // (tvb.z0 里读 getLayoutParams().height)，没进过树就没有 LayoutParams → 必崩。
                // 所以保留 LayoutParams，只把它压成 0 尺寸 + GONE：一帧都不会画出来。
                if ((K_TABS != null && cc == K_TABS)
                        || (K_TABB != null && cc == K_TABB)
                        || (K_TABP != null && cc == K_TABP)
                        || (K_TABSP != null && cc == K_TABSP)) {
                    ViewGroup.LayoutParams lp = (ViewGroup.LayoutParams) chain.getArg(2);
                    if (lp != null) {
                        lp.width = 0;
                        lp.height = 0;
                    }
                    child.setVisibility(View.GONE);
                    sPurified++;
                    m.log(4, TAG, "✓ 底栏[" + cc.getSimpleName() + "] 压成 0 尺寸 + GONE");
                    return chain.proceed();
                }

                // ===== 设置页 =====
                // 1) 顶栏右侧那枚胶囊（搜索 + 三个点）：整条不落地。
                //    顺手把「哪一台顶栏是设置主页」记下来 —— 只有它带这枚胶囊，
                //    语言/账号这些子页面的顶栏没有，用这个特征区分不会误伤它们的返回键。
                if (K_FAA != null && sc == K_FAA && cc == K_MAA) {
                    SETTINGS_BARS.add(self);
                    addSettingsTitle((ViewGroup) self);
                    keepParams(child, (ViewGroup.LayoutParams) chain.getArg(2));
                    sPurified++;
                    m.log(4, TAG, "✓ 已在入口拦下设置页顶栏胶囊[搜索+三点]，从不进视图树");
                    return null;
                }
                // 2) 顶栏左上角那枚键（设置主页是「我的二维码」，子页面是返回箭头）。
                //    这里不动手：真正的处理在 hookSettings 里 —— 那时才拿得到 b1a 的 simpleActionBar，
                //    可以精确只对「设置主页」这一台顶栏下手，语言/账号等子页面的返回键照常保留。
                // 3) 顶部大头像的折叠容器（u0a）：整块不落地。
                //    它的所有动画都是对自身 setAlpha/setScale/setTranslation，不在树里一样跑，不会崩。
                if (K_T41 != null && sc == K_T41 && K_U0A != null && cc == K_U0A) {
                    keepParams(child, (ViewGroup.LayoutParams) chain.getArg(2));
                    sPurified++;
                    m.log(4, TAG, "✓ 已在入口拦下设置页大头像容器，从不进视图树");
                    return null;
                }
                // 4) 头像右下角的拍照徽章：34dp 见方的 FrameLayout，祖先 t41。
                //    大头像已经没了，这枚徽章本身也不会再出现；这里保留拦截作为硬保险。
                if (K_T41 != null && sc == K_T41 && cc == FrameLayout.class
                        && isSquare(child, (ViewGroup.LayoutParams) chain.getArg(2), 34f)) {
                    keepParams(child, (ViewGroup.LayoutParams) chain.getArg(2));
                    sPurified++;
                    m.log(4, TAG, "✓ 已在入口拦下头像拍照徽章，从不进视图树");
                    return null;
                }
                // 5) 最底部那行版本号 / 编译信息
                if (child instanceof TextView && isVersionText((TextView) child)) {
                    keepParams(child, (ViewGroup.LayoutParams) chain.getArg(2));
                    sPurified++;
                    m.log(4, TAG, "✓ 已在入口拦下设置页底部版本号行");
                    return null;
                }

                if (sc == K_ED3) {
                    if (cc == K_YC3 || cc == K_FI4 || cc == K_ND3 || cc == K_OD3 || cc == K_DC3) {
                        sPurified++;
                        m.log(4, TAG, "✓ 已在入口拦下[" + cc.getSimpleName() + "] 从不进视图树");
                        return null;
                    }
                    if (cc == K_V10) {
                        onMainBar(child);
                    }
                } else if (sc == K_V10 && cc == K_Q6) {
                    // createMenu() 里 addView(q6) —— 菜单容器一挂上就接管
                    MAIN_MENUS.add(child);
                    m.log(4, TAG, "✓ 已接管主界面菜单容器，后续菜单项全部不落地");
                } else if (sc == K_Q6 && MAIN_MENUS.contains(self)) {
                    m.log(4, TAG, "✓ 已在入口拦下主界面菜单项 " + cc.getSimpleName());
                    return null;
                } else if (sc == K_HD3 && cc == K_TD3) {
                    ViewGroup.LayoutParams lp = (ViewGroup.LayoutParams) chain.getArg(2);
                    if (lp != null) lp.height = 0;
                    m.log(4, TAG, "✓ 列表底部「点击以开始新聊天」高度归零");
                }
                return chain.proceed();
            });
            m.log(4, TAG, "✓ 已挂 ViewGroup.addView → 根源拦截");
        } catch (Throwable t) {
            m.log(6, TAG, "✗ 挂 addView 失败: " + t);
        }
    }

    /**
     * 拒绝落地之前先把 LayoutParams 塞回去。
     * Telegram 之后仍可能读 getLayoutParams()（踩过一次空指针闪退），
     * 只要 LP 在手上就不会崩，而视图不在树里就永远不会被绘制 —— 一帧都不闪。
     */
    private static void keepParams(View child, ViewGroup.LayoutParams lp) {
        if (lp != null) child.setLayoutParams(lp);
    }

    /**
     * 设置页左上角返回键 caa 是纯自绘 View：onDraw 画的就是字段 b 里那个 Drawable。
     * 把 b 置 null，图形源直接消失；faa.onMeasure 里 getSearchPillLeft() 也会因此
     * 从 58dp 回落到 6dp，标题自然贴左边，不会留一条空带。
     */
    private static void stripBackKey(View child) {
        try {
            if (sF_backIcon == null) {
                Field f = K_CAA.getDeclaredField("b");
                f.setAccessible(true);
                sF_backIcon = f;
            }
            sF_backIcon.set(child, null);
        } catch (Throwable t) {
            if (sDbgBack++ < 2) sMod.log(5, TAG, "⚠ 摘返回键图形失败: " + t);
        }
    }

    /** lp 是不是 dp 见方的正方形（±2px 容差，取整误差）。 */
    private static boolean isSquare(View v, ViewGroup.LayoutParams lp, float dp) {
        if (lp == null || lp.width <= 0 || lp.height <= 0) return false;
        int px = Math.round(dp * v.getResources().getDisplayMetrics().density);
        return Math.abs(lp.width - px) <= 2 && Math.abs(lp.height - px) <= 2;
    }

    /** 设置页最底部那行「Telegram Android 客户端 v13.4.0 (7371) direct arm64-v8a」。 */
    private static boolean isVersionText(TextView tv) {
        CharSequence t = tv.getText();
        if (t == null || t.length() < 18 || t.length() > 200) return false;
        return t.toString().startsWith("Telegram Android");
    }

    /**
     * 版本号那行不一定走 addView 时就已经有字（有的是先 addView 再 setText），
     * 所以再挂一层 setText：匹配到的字根本不写进去，行高自然塌成 0。
     * 先做长度判断，绝大多数字符串在这里就被挡掉了，开销可以忽略。
     */
    private static void hookVersionText(XposedModule m) {
        try {
            Method st = TextView.class.getDeclaredMethod("setText", CharSequence.class);
            m.hook(st).intercept(chain -> {
                Object a0 = chain.getArg(0);
                if (a0 instanceof CharSequence) {
                    CharSequence t = (CharSequence) a0;
                    if (t.length() >= 18 && t.length() <= 200
                            && t.toString().startsWith("Telegram Android")) {
                        View self = (View) chain.getThisObject();
                        self.setVisibility(View.GONE);
                        sPurified++;
                        m.log(4, TAG, "✓ 设置页底部版本号文字被拦住，不写入");
                        return null;
                    }
                }
                return chain.proceed();
            });
            m.log(4, TAG, "✓ 已挂 TextView.setText → 版本号文字永不落地");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 挂 setText 失败: " + t);
        }
    }

    /** ActionBar 一进树就处理：接管菜单容器、放齿轮、同步列表起点高度。 */
    private static void onMainBar(View bar) {
        try {
            Object menu = menuOf(bar);
            if (menu != null) MAIN_MENUS.add(menu);
            sTopIconsDone = false;
            ensureTopIcons(bar);
            bar.post(() -> {
                int h = bar.getHeight();
                if (h > 0 && h != sBarH) {
                    sBarH = h;
                    for (Object o : MAIN_LISTS) {
                        if (o instanceof View) ((View) o).requestLayout();
                    }
                    sMod.log(4, TAG, "✓ ActionBar 高度 " + h + "，会话列表起点同步");
                }
            });
        } catch (Throwable t) {
            sMod.log(6, TAG, "✗ 处理 ActionBar 失败: " + t);
        }
    }

    /** a.F 就是菜单容器 q6。 */
    private static Object menuOf(View bar) {
        try {
            if (sF_menu == null) {
                Class<?> a = Class.forName("org.telegram.ui.ActionBar.a", false,
                        bar.getClass().getClassLoader());
                Field f = a.getDeclaredField("F");
                f.setAccessible(true);
                sF_menu = f;
            }
            return sF_menu.get(bar);
        } catch (Throwable t) {
            return null;
        }
    }

    // ================= 会话列表内边距 =================

    /**
     * 搜索框被拦在门外之后，Telegram 仍然按「ActionBar + 搜索框」给列表算内边距。
     * 这里在每次 onMeasure 之前把 g3 压回 ActionBar 高度、bottom 归零，
     * 第一条会话就紧贴标题栏，底部也不会留那一片空白。
     */
    private static void hookListMeasure(XposedModule m) {
        if (K_HD3 == null) return;
        try {
            Method om = K_HD3.getDeclaredMethod("onMeasure", int.class, int.class);
            m.hook(om).intercept(chain -> {
                View v = (View) chain.getThisObject();
                try {
                    MAIN_LISTS.add(v);
                    killSearchInset(m, v);
                    clipListToPadding(v);
                    if (MAIN_ANIM.add(v)) killItemAnimator(m, v);
                } catch (Throwable t) {
                    if (sDbg++ < 3) m.log(5, TAG, "⚠ 列表内边距处理失败: " + t);
                }
                return chain.proceed();
            });
            m.log(4, TAG, "✓ 已挂会话列表 onMeasure → 顶部紧贴标题、底部无空白");
        } catch (Throwable t) {
            m.log(6, TAG, "✗ 挂会话列表 onMeasure 失败: " + t);
        }
    }

    /**
     * 列表底部那条「点击以开始新聊天」(td3) —— 它是个会跑马灯的 FrameLayout。
     * 以前是"先建出来再压平"，手指一滑它就重新量一次、闪一帧再消失。
     * 直接在 FrameLayout.onMeasure 里按类精确匹配，量出来就是 0×0：从头到尾没机会画。
     */
    private static void hookFooter(XposedModule m) {
        if (K_TD3 == null) return;
        try {
            Method om = FrameLayout.class.getDeclaredMethod("onMeasure", int.class, int.class);
            m.hook(om).intercept(chain -> {
                Object self = chain.getThisObject();
                if (self.getClass() != K_TD3) return chain.proceed();
                try {
                    if (sSetMeasured == null) {
                        Method s = View.class.getDeclaredMethod(
                                "setMeasuredDimension", int.class, int.class);
                        s.setAccessible(true);
                        sSetMeasured = s;
                    }
                    sSetMeasured.invoke(self, 0, 0);
                } catch (Throwable ignore) {
                }
                return null;
            });
            m.log(4, TAG, "✓ 已挂列表 footer td3.onMeasure → 永远量成 0×0，滑动时不再闪");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 挂 footer 失败: " + t);
        }
    }

    /**
     * 设置主页顶栏中间补一个「设置」标题。
     *
     * Telegram 新版把大标题放在内容区（跟着大头像一起滚动淡出），头像删掉之后
     * 顶栏就成了一条空带。这里直接挂一枚自己的 TextView，位置交给 faa.onLayout ——
     * 它对非内建子视图按 gravity 居中，不受它自己那套滚动 alpha 控制，永远稳定显示。
     */
    private static void addSettingsTitle(ViewGroup bar) {
        if (SET_TITLES.containsKey(bar)) return;
        try {
            Context ctx = bar.getContext();
            float d = ctx.getResources().getDisplayMetrics().density;
            TextView tv = new TextView(ctx);
            tv.setText("设置");
            tv.setTextSize(20);
            tv.setGravity(android.view.Gravity.CENTER);
            tv.setTypeface(null, android.graphics.Typeface.BOLD);
            try {
                android.util.TypedValue t = new android.util.TypedValue();
                if (ctx.getTheme().resolveAttribute(android.R.attr.textColorPrimary, t, true)) {
                    tv.setTextColor(t.resourceId != 0 ? ctx.getColor(t.resourceId) : t.data);
                }
            } catch (Throwable ignore) {
            }
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, (int) (56 * d));
            lp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
            bar.addView(tv, lp);
            SET_TITLES.put(bar, tv);
            // 给标题自己挂 preDraw（attach 后一定生效）：每到绘制前，检查父 faa 上
            // 有没有「可见的返回箭头 ImageView」—— 有（子页面）就把自己藏掉，
            // 没有（设置主页，左上角是自绘的二维码 caa，不是 ImageView）就显示。
            final ViewGroup parent = bar;
            tv.getViewTreeObserver().addOnPreDrawListener(
                    new android.view.ViewTreeObserver.OnPreDrawListener() {
                        @Override
                        public boolean onPreDraw() {
                            try {
                                int want = hasLeftArrow(parent) ? View.GONE : View.VISIBLE;
                                if (tv.getVisibility() != want) tv.setVisibility(want);
                            } catch (Throwable ignore) {
                            }
                            return true;
                        }
                    });
            sMod.log(4, TAG, "✓ 设置页顶栏已补上「设置」标题");
        } catch (Throwable t) {
            sMod.log(5, TAG, "⚠ 补设置页标题失败: " + t);
        }
    }

    /**
     * 设置页左上角那枚键（Telegram 13.4 里它是「我的二维码」，不是返回箭头）。
     * caa 是自绘 View，图形分在 b / c / d 三个 Drawable 里（起始图标 + 过渡图标 + 指示层），
     * 只把 b 置空还会剩下一层残影。这里对登记过的实例直接不画：
     * 视觉上彻底没有，但它仍留在子视图列表里 —— faa.onMeasure / indexOfChild 都还要用它。
     */
    private static void hookKeyDraw(XposedModule m) {
        if (K_CAA == null) return;
        for (String n : new String[]{"onDraw", "dispatchDraw"}) {
            try {
                Method mm = K_CAA.getDeclaredMethod(n, android.graphics.Canvas.class);
                mm.setAccessible(true);
                m.hook(mm).intercept(chain -> {
                    if (SETTINGS_KEYS.contains(chain.getThisObject())) return null;
                    return chain.proceed();
                });
                m.log(4, TAG, "✓ 已挂 caa." + n + " → 设置页左上角键不再绘制");
            } catch (Throwable t) {
                m.log(5, TAG, "⚠ 挂 caa." + n + " 失败: " + t);
            }
        }
    }

    /**
     * 会话列表原本 setClipToPadding(false)：内容会画进顶部标题栏那一块（等于穿过标题区）。
     * 现在标题区里放了头像，内容一滚上去就从头像底下挤出来 —— 就是"错位/占位"的来源。
     * 改回 true，内容严格从标题栏下沿开始被裁，顶部永远是干净的。
     */
    private static void clipListToPadding(View v) {
        if (!(v instanceof ViewGroup)) return;
        try {
            ViewGroup g = (ViewGroup) v;
            if (!g.getClipToPadding()) g.setClipToPadding(true);
        } catch (Throwable ignore) {
        }
    }

    /**
     * 会话列表的行进场动画（kb3）会给第一行设 topClip/bottomClip + alpha 淡入，
     * 启动时第一行就是这样被裁掉半截、并且一直是残缺的。
     * 直接把 ItemAnimator 摘掉：行一次性画完整，不淡入、不裁切、不闪。
     */
    private static void killItemAnimator(XposedModule m, View list) {
        try {
            if (sSetItemAnimator == null) {
                for (Method mm : list.getClass().getMethods()) {
                    if ("setItemAnimator".equals(mm.getName()) && mm.getParameterTypes().length == 1) {
                        sSetItemAnimator = mm;
                        break;
                    }
                }
            }
            if (sSetItemAnimator == null) {
                if (sAnimLog++ < 3) m.log(5, TAG, "⚠ 没找到 setItemAnimator");
                return;
            }
            sSetItemAnimator.invoke(list, new Object[]{null});
            if (sAnimLog++ < 3) m.log(4, TAG, "✓ 已摘掉会话列表进场动画 → 第一行不再被裁半截");
        } catch (Throwable t) {
            if (sAnimLog++ < 3) m.log(5, TAG, "⚠ 摘进场动画失败: " + t);
        }
    }

    /**
     * ed3.drawChild 在画每个页面(kd3)之前会裁剪：
     *   canvas.clipRect(0, Y() + Z(), w, h)
     * 而 Y() = 标题栏高度 + (1-z1)(1-w3)*48dp —— 那 48dp 还是给搜索框留的，
     * 搜索框既然被我们从入口拦掉了，这条裁剪线就比列表内容起点低 48dp，
     * 于是第一条会话的上一半被裁掉，看着就像"搜索框位置一片空白"。
     * 把 Y() 直接压回标题栏底边，裁剪线就和内容起点对齐了。
     */
    private static void hookPageClip(XposedModule m) {
        if (K_ED3 == null) return;
        try {
            Method y = K_ED3.getDeclaredMethod("Y");
            m.hook(y).intercept(chain -> {
                int h = sBarH;
                if (h <= 0) {
                    try {
                        h = calcBarH(((View) chain.getThisObject()).getContext());
                    } catch (Throwable ignore) {
                        h = 0;
                    }
                }
                return h > 0 ? h : chain.proceed();
            });
            m.log(4, TAG, "✓ 已挂 ed3.Y() → 页面裁剪线压到标题栏底边");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 挂 ed3.Y 失败: " + t);
        }
    }

    /** 状态栏高度 + 56dp 标题栏 = ActionBar 高度，布局前就能确定。 */
    private static int calcBarH(Context ctx) {
        return statusBarHeight(ctx) + (int) (56 * ctx.getResources().getDisplayMetrics().density);
    }

    /**
     * Telegram 在 hd3.onMeasure 里自己算顶部内边距：
     *   i3 = ActionBar 高度；if (!ld3.P) i3 += 48dp（给搜索框留的位置）
     * 搜索框已经被我们挡在门外了，这里把 ld3.P 设 true，那 48dp 就不会再加，
     * 第一条会话自然贴到标题栏下面，不需要事后硬改 padding（也就不存在闪）。
     */
    private static void killSearchInset(XposedModule m, View list) {
        try {
            if (sF_b3 == null) {
                Field f = K_HD3.getDeclaredField("B3");
                f.setAccessible(true);
                sF_b3 = f;
            }
            Object ld3 = sF_b3.get(list);
            if (ld3 == null) return;
            if (sF_p == null) {
                Field f = ld3.getClass().getDeclaredField("P");
                f.setAccessible(true);
                sF_p = f;
            }
            if (!sF_p.getBoolean(ld3)) {
                sF_p.setBoolean(ld3, true);
                m.log(4, TAG, "✓ 已关掉搜索框占位 → 列表顶部不再多算 48dp");
            }
        } catch (Throwable t) {
            if (sDbg++ < 3) m.log(5, TAG, "⚠ 关搜索框占位失败: " + t);
        }
    }

    /**
     * A1() 是列表为「透明状态栏 + 顶部渐隐」让出的高度（48dp），同时 topMargin = -A1()。
     * 顶部已经没有搜索框也没有渐变带，这段让位只会把内容顶到标题栏下面，直接归零。
     */
    private static void hookTopInset(XposedModule m) {
        if (K_HD3 == null) return;
        try {
            Method a1 = K_HD3.getDeclaredMethod("A1");
            m.hook(a1).intercept(chain -> {
                View v = (View) chain.getThisObject();
                return (int) (TOP_GAP_DP * v.getResources().getDisplayMetrics().density);
            });
            m.log(4, TAG, "✓ 已挂 hd3.A1() → 顶部让位改成 " + TOP_GAP_DP + "dp 的呼吸间距");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 挂 A1 失败: " + t);
        }
    }

    /**
     * RecyclerView 顶部的渐隐遮罩：hd3.onMeasure 里 setTopGlowOffset(L3)，
     * L3 正好是列表顶部，于是列表第一条被这层白色渐变吃掉半行。
     * 会话列表不需要它（上面已经没有搜索框要淡出了），直接不设置。
     */
    private static void hookTopGlow(XposedModule m, ClassLoader cl) {
        if (K_HD3 == null) return;
        try {
            Class<?> rv = Class.forName("androidx.recyclerview.widget.RecyclerView", false, cl);
            Method sg = rv.getDeclaredMethod("setTopGlowOffset", int.class);
            m.hook(sg).intercept(chain -> {
                if (chain.getThisObject().getClass() == K_HD3) return null;
                return chain.proceed();
            });
            m.log(4, TAG, "✓ 已挂 setTopGlowOffset → 会话列表顶部渐隐关闭");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 挂 topGlow 失败: " + t);
        }
    }

    /** z3a.f() = 全局「玻璃/模糊」开关。关掉后 ActionBar 底下那层白到灰的渐变也一起消失。 */
    private static void hookGlass(XposedModule m, ClassLoader cl) {
        try {
            Class<?> z = Class.forName("z3a", false, cl);
            Method f = z.getDeclaredMethod("f");
            m.hook(f).intercept(chain -> Boolean.FALSE);
            m.log(4, TAG, "✓ 已关掉玻璃/模糊 z3a.f() → false");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 关玻璃失败: " + t);
        }
    }

    /**
     * B1() 原本是：f3 = A1(); topMargin = -f3。
     * 这里把 f3 和 topMargin 一起归零：列表顶部 padding 只剩 Telegram 自己算的
     * g3（= 标题栏底边），第一条会话直接贴在标题栏下面，搜索框位置不再留白。
     */
    private static void hookB1(XposedModule m, ClassLoader cl) {
        if (K_HD3 == null || K_YH0 == null) return;
        try {
            Method b1 = K_YH0.getDeclaredMethod("B1");
            m.hook(b1).intercept(chain -> {
                Object self = chain.getThisObject();
                if (self.getClass() != K_HD3) return chain.proceed();
                if (sF_f3 == null) resolveFields(self.getClass());
                if (sF_f3 != null) {
                    sF_f3.setInt(self, (int) (TOP_GAP_DP * ((View) self).getResources().getDisplayMetrics().density));
                }
                try {
                    ViewGroup.LayoutParams lp = ((View) self).getLayoutParams();
                    if (lp instanceof ViewGroup.MarginLayoutParams) {
                        ((ViewGroup.MarginLayoutParams) lp).topMargin = 0;
                    }
                } catch (Throwable ignore) {
                }
                return null;
            });
            m.log(4, TAG, "✓ 已挂 yh0.B1() → f3/topMargin 归零，第一条紧贴标题栏");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 挂 B1 失败: " + t);
        }
    }

    /** 底部留白来自 ld3.F2()，会话列表已经不需要给它让位了。 */
    private static void hookBottomInset(XposedModule m, ClassLoader cl) {
        try {
            Class<?> ld3 = Class.forName("ld3", false, cl);
            Method f2 = ld3.getDeclaredMethod("F2");
            m.hook(f2).intercept(chain -> 0);
            m.log(4, TAG, "✓ 已挂 ld3.F2() → 列表底部不再留白");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 挂 F2 失败: " + t);
        }
    }

    private static void resolveFields(Class<?> cls) {
        Class<?> c = cls;
        while (c != null && sF_f3 == null) {
            try {
                Field f = c.getDeclaredField("f3");
                f.setAccessible(true);
                sF_f3 = f;
            } catch (NoSuchFieldException ignore) {
            }
            c = c.getSuperclass();
        }
    }

    // ================= 触摸探针（诊断专用） =================

    private static void probeTouch(XposedModule m, Class<?> k, String name) {
        if (k == null) return;
        try {
            Method t = null;
            for (Method me : k.getDeclaredMethods()) {
                if (name.equals(me.getName()) && me.getParameterCount() == 1
                        && me.getParameterTypes()[0] == MotionEvent.class) {
                    t = me;
                    break;
                }
            }
            if (t == null) {
                m.log(5, TAG, "⚠ 探针未找到 " + k.getName() + "." + name);
                return;
            }
            final String label = k.getName() + "." + name;
            m.hook(t).intercept(chain -> {
                MotionEvent ev = (MotionEvent) chain.getArg(0);
                Object r = chain.proceed();
                if (ev != null) {
                    int a = ev.getActionMasked();
                    if (a == MotionEvent.ACTION_MOVE && sMoveLog++ > 40) return r;
                    m.log(4, TAG, "TCH " + label + " a=" + a + " x=" + (int) ev.getX()
                            + " y=" + (int) ev.getY() + " → " + r);
                }
                return r;
            });
            m.log(4, TAG, "✓ 触摸探针 " + label);
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 触摸探针失败 " + k.getName() + "." + name + ": " + t);
        }
    }

    // ================= 左滑手势（聊天列表左滑「已读」截断） =================

    /**
     * 左滑做在三处，缺一处就会从别的地方漏出来：
     * 1. setRightFragmentOpenedProgress(float) 是唯一的开合进度入口，直接吞掉，进度永远是 0；
     * 2. 行的 dispatchTouchEvent 里把 x 锁死在按下的位置，任何基于横向位移的判断都失效；
     * 3. 列表的 onInterceptTouchEvent —— 会话行的左滑动作（那个「已读」标记）是列表这一层
     *    的 ItemTouchHelper 在接管，行自己抹平 x 拦不住它，必须让列表先别拦。
     * 点击（位移小于 slop）不受影响，垂直滚动照常。
     */
    private static void hookSwipe(XposedModule m) {
        hookListLeftSwipe(m);
        if (K_F93 == null) return;
        try {
            Method p = K_F93.getDeclaredMethod("setRightFragmentOpenedProgress", float.class);
            m.hook(p).intercept(chain -> null);
            m.log(4, TAG, "✓ 左滑开合进度已锁死为 0");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 锁左滑进度失败: " + t);
        }
        try {
            Method dt = K_F93.getDeclaredMethod("dispatchTouchEvent", MotionEvent.class);
            m.hook(dt).intercept(chain -> {
                MotionEvent ev = (MotionEvent) chain.getArg(0);
                if (ev == null) return chain.proceed();
                Object self = chain.getThisObject();
                int act = ev.getActionMasked();
                if (act == MotionEvent.ACTION_DOWN) {
                    DOWN_X.put(self, ev.getX());
                    DOWN_Y.put(self, ev.getY());
                    return chain.proceed();
                }
                Float dx = DOWN_X.get(self);
                if (dx == null) return chain.proceed();
                Float dy = DOWN_Y.get(self);
                if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                    DOWN_X.remove(self);
                    DOWN_Y.remove(self);
                    boolean eat = ROW_EAT.remove(self);
                    return eat ? Boolean.TRUE : chain.proceed();
                }
                // 已经判成左滑的这一段：直接吞掉，一个事件都不再往下发
                if (ROW_EAT.contains(self)) return Boolean.TRUE;
                // 只在「明显是横向拖动」时才动手，纵向滚动 / 点击原样放行
                View v = (View) self;
                float slop = 10 * v.getResources().getDisplayMetrics().density;
                float mx = Math.abs(ev.getX() - dx);
                float my = dy == null ? 0f : Math.abs(ev.getY() - dy);
                if (mx < slop || mx < my * 1.5f) return chain.proceed();
                // 光改 x 没用：行里的滑动判断走的是 getRawX/getRawY（原始坐标不受 setLocation 影响）。
                // 所以这里改成「发一个 CANCEL，然后整段吞掉」——行的开合状态会立刻回弹到 0。
                ROW_EAT.add(self);
                MotionEvent cancel = MotionEvent.obtain(ev);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                Object r;
                try {
                    r = chain.proceedWith(new Object[]{cancel});
                } finally {
                    cancel.recycle();
                }
                return r;
            });
            m.log(4, TAG, "✓ 已挂会话行 dispatchTouchEvent → 横向拖动直接 CANCEL");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 挂行手势失败: " + t);
        }
    }

    /** 给手指底下的那些子视图各补一发 CANCEL，把按下态和长按计时器清掉。 */
    private static void cancelChildren(View list, MotionEvent ev) {
        if (!(list instanceof ViewGroup) || ev == null) return;
        ViewGroup g = (ViewGroup) list;
        float x = ev.getX();
        float y = ev.getY();
        for (int i = 0; i < g.getChildCount(); i++) {
            View ch = g.getChildAt(i);
            if (ch == null) continue;
            if (y < ch.getTop() || y > ch.getBottom()) continue;
            if (x < ch.getLeft() || x > ch.getRight()) continue;
            try {
                MotionEvent c = MotionEvent.obtain(ev);
                c.setAction(MotionEvent.ACTION_CANCEL);
                ch.dispatchTouchEvent(c);
                c.recycle();
                ch.cancelLongPress();
                ch.setPressed(false);
            } catch (Throwable ignore) {
            }
        }
    }

    /** 沿父类链找方法（触摸方法不一定声明在子类自己身上）。 */
    private static Method methodOf(Class<?> k, String name, Class<?> arg) {
        for (Class<?> c = k; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method mm = c.getDeclaredMethod(name, arg);
                mm.setAccessible(true);
                return mm;
            } catch (NoSuchMethodException ignore) {
            }
        }
        return null;
    }

    /**
     * 会话行的左滑（露出「已读」）在列表的 dispatchTouchEvent 里就被接管了 ——
     * 探针实测：按下之后 MOVE 只到 hd3.dispatchTouchEvent，行和 hd3.onInterceptTouchEvent
     * 都收不到，说明手势在列表的 dispatch 里被就地吃掉。既然拦不住"谁吃掉的"，
     * 就在这一层把它截断：第一下明显向左的 MOVE 之后，后续事件一个都不再往下发。
     *
     * 只截断还不够，必须同时做两件事，否则手势会变成"误选会话"：
     *   · 列表自己的长按计时器要取消 —— 否则 500ms 后弹进多选模式（这个踩过）；
     *   · 手指底下那一行要收到 CANCEL —— 否则已经翻出去的那几像素会卡住不回弹。
     */
    private static void hookListLeftSwipe(XposedModule m) {
        if (K_HD3 == null) return;
        Method dt = methodOf(K_HD3, "dispatchTouchEvent", MotionEvent.class);
        if (dt == null) {
            m.log(5, TAG, "⚠ 列表没有 dispatchTouchEvent");
            return;
        }
        try {
            m.hook(dt).intercept(chain -> {
                Object self = chain.getThisObject();
                MotionEvent ev = (MotionEvent) chain.getArg(0);
                if (ev == null || !(self instanceof View)) return chain.proceed();
                int act = ev.getActionMasked();
                if (act == MotionEvent.ACTION_DOWN) {
                    DOWN_X.put(self, ev.getX());
                    DOWN_Y.put(self, ev.getY());
                    LIST_EAT.remove(self);
                    return chain.proceed();
                }
                Float x0 = DOWN_X.get(self);
                Float y0 = DOWN_Y.get(self);
                if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                    boolean eat = LIST_EAT.remove(self);
                    DOWN_X.remove(self);
                    DOWN_Y.remove(self);
                    return eat ? Boolean.TRUE : chain.proceed();
                }
                if (LIST_EAT.contains(self)) return Boolean.TRUE;
                if (x0 == null) return chain.proceed();
                float dx = ev.getX() - x0;
                float dy = y0 == null ? 0f : Math.abs(ev.getY() - y0);
                float slop = 8f * ((View) self).getResources().getDisplayMetrics().density;
                if (dx < -slop && Math.abs(dx) > dy * 1.5f) {
                    LIST_EAT.add(self);
                    sMod.log(4, TAG, "· 左滑已截断（不露「已读」、不进多选）");
                    View lv = (View) self;
                    lv.cancelLongPress();
                    cancelChildren(lv, ev);
                    return Boolean.TRUE;
                }
                return chain.proceed();
            });
            m.log(4, TAG, "✓ 已挂列表 dispatchTouchEvent → 左滑整段截断");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 挂列表左滑拦截失败: " + t);
        }
    }

    // ================= 顶部图标（右上角设置齿轮） =================

    private static void ensureTopIcons(View bar) {
        if (sTopIconsDone || !(bar instanceof ViewGroup)) return;
        try {
            Context ctx = bar.getContext();
            float d = ctx.getResources().getDisplayMetrics().density;
            int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
            int sb = statusBarHeight(ctx);
            int barH = (int) (56 * d);

            // 左：不再自己造 logo。Telegram 主界面顶部本来就没有 logo，
            // 之前是模块自己画了一个，现在按用户要求拿掉，恢复原生空标题栏。
            // （右侧齿轮保留，作为进设置的唯一入口。）

            // 右：官方设置齿轮（drawable/msg_settings，底栏那枚），按主题前景色染色
            android.widget.ImageView gear = new android.widget.ImageView(ctx);
            Drawable gearD = appDrawable(ctx, "msg_settings");
            int gsz = (int) (40 * d);
            if (gearD != null) {
                gearD.setTint(themeForeground(ctx));
                gear.setImageDrawable(gearD);
                gear.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                int pad = (int) (7 * d);
                gear.setPadding(pad, pad, pad, pad);
            } else {
                gear.setVisibility(View.GONE);
            }
            gear.setOnClickListener(v -> {
                sMod.log(4, TAG, "· 齿轮被点击");
                openSettings();
            });
            android.widget.FrameLayout.LayoutParams lp2 =
                    new android.widget.FrameLayout.LayoutParams(gsz, gsz);
            lp2.gravity = android.view.Gravity.TOP | android.view.Gravity.LEFT;
            lp2.leftMargin = screenW - gsz - (int) (4 * d);
            lp2.topMargin = sb + (barH - gsz) / 2;
            ((ViewGroup) bar).addView(gear, lp2);

            sTopIconsDone = true;
            sMod.log(4, TAG, "✓ 顶栏右侧齿轮已就位（左 logo 已按需移除）");
        } catch (Throwable t) {
            sMod.log(6, TAG, "✗ 放顶栏图标失败: " + t);
        }
    }

    /** 按名字取本体里的 drawable（资源表里名字没被混淆，直接用）。 */
    private static Drawable appDrawable(Context ctx, String name) {
        try {
            int id = ctx.getResources().getIdentifier(name, "drawable", ctx.getPackageName());
            if (id == 0) {
                sMod.log(5, TAG, "⚠ 找不到资源 drawable/" + name);
                return null;
            }
            Drawable d = ctx.getResources().getDrawable(id, ctx.getTheme());
            if (d != null) d.mutate();
            return d;
        } catch (Throwable t) {
            sMod.log(5, TAG, "⚠ 取资源 drawable/" + name + " 失败 " + t);
            return null;
        }
    }

    /** 主题里的主文字色：浅色主题是黑，深色主题是白。 */
    private static int themeForeground(Context ctx) {
        try {
            android.util.TypedValue tv = new android.util.TypedValue();
            if (ctx.getTheme().resolveAttribute(android.R.attr.textColorPrimary, tv, true)) {
                if (tv.resourceId != 0) {
                    android.content.res.ColorStateList csl = ctx.getColorStateList(tv.resourceId);
                    if (csl != null) return csl.getDefaultColor();
                }
                if (tv.data != 0) return tv.data;
            }
        } catch (Throwable ignore) {
        }
        return 0xFF000000;
    }

    /**
     * 顶栏左上角有没有「返回箭头」。
     *
     * 设置主页左上角是自绘的二维码键（caa，一个普通 View，图形在它自己的 onDraw 里），
     * 子页面（聊天设置 / 语言 …）左上角换成本体的返回箭头 ImageView。所以判别方式就是：
     * 顶栏左上角那块区域里，有没有一个可见的、带 drawable 的 ImageView。
     * 返回箭头通常在左边 60dp 内、垂直居中。
     */
    private static boolean hasLeftArrow(ViewGroup bar) {
        // 左上角那枚键在设置主页和子页面都是 caa（自绘 View），
        // 区别在它的图形源字段 b：设置主页的二维码键被我们 stripBackKey 置成 null 了，
        // 子页面的返回箭头 b 是有值的。所以只要 faa 上还有一枚 caa 的 b 非空，
        // 就说明当前是子页面（有返回箭头），我们的「设置」标题该让位。
        if (K_CAA == null) return false;
        try {
            for (int i = 0; i < bar.getChildCount(); i++) {
                View c = bar.getChildAt(i);
                if (c == null || c.getVisibility() != View.VISIBLE) continue;
                if (c.getClass() != K_CAA) continue;
                if (SETTINGS_KEYS.contains(c)) continue;  // 已被我们摘掉的二维码键
                Field f = K_CAA.getDeclaredField("b");
                f.setAccessible(true);
                Object v = f.get(c);
                if (v != null) return true;
            }
        } catch (Throwable ignore) {
        }
        return false;
    }

    private static int statusBarHeight(Context ctx) {
        try {
            int id = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) return ctx.getResources().getDimensionPixelSize(id);
        } catch (Throwable ignore) {
        }
        return (int) (24 * ctx.getResources().getDisplayMetrics().density);
    }

    private static void openSettings() {
        try {
            // 1) 首选：底栏「设置」tab 现在一直在树上（tabs 容器只隐藏不移除），
            //    performClick 是最稳的本体导航，等价于「用户自己点了一次设置」。
            if (sSettingsTab != null && sSettingsTab.isAttachedToWindow()) {
                sSettingsTab.performClick();
                sMod.log(4, TAG, "· 走底栏 tab 进设置");
                return;
            }
            // 2) 次选：tab 暂时 detached 时，退回到摘出来的点击回调
            if (sSettingsClick != null) {
                sSettingsClick.onClick(sSettingsTab);
                sMod.log(4, TAG, "· 走设置 tab 点击回调进设置");
                return;
            }
            sMod.log(5, TAG, "⚠ 设置入口还没拿到（无 tab、无回调）");
        } catch (Throwable t) {
            sMod.log(6, TAG, "✗ 打开设置页失败: " + t);
        }
    }

    // ================= 设置页 =================

    /** b1a(BaseFragment) 的 b0(ArrayList) 负责把设置页所有行塞进列表，在这里筛掉就是根源删除。 */
    private static void hookSettings(XposedModule m, ClassLoader cl) {
        try {
            Class<?> b1a = Class.forName("b1a", false, cl);
            Method target = null;
            for (Method mm : b1a.getDeclaredMethods()) {
                if (!"b0".equals(mm.getName())) continue;
                Class<?>[] ps = mm.getParameterTypes();
                if (ps.length == 1 && ps[0] == ArrayList.class) {
                    target = mm;
                    break;
                }
            }
            if (target == null) {
                m.log(5, TAG, "⚠ 设置页 b0(ArrayList) 未找到");
                return;
            }
            final Class<?> kwbCls = Class.forName("kwb", false, cl);
            final Field fm = kwbCls.getField("m");
            final Field fView = kwbCls.getField("c");
            final Method kwbD = kwbCls.getDeclaredMethod("D", int.class);
            // b1a.x = 顶部那块给大头像让位 120dp 的 FrameLayout，列表第一行拿它当内容视图
            final Field fHeader = b1a.getDeclaredField("x");
            fHeader.setAccessible(true);
            final Method barHeight;
            Method barHm = null;
            try {
                Method mm = Class.forName("org.telegram.ui.ActionBar.a", false, cl)
                        .getDeclaredMethod("getCurrentActionBarHeight");
                mm.setAccessible(true);
                barHm = mm;
            } catch (Throwable t) {
                m.log(5, TAG, "⚠ 取 ActionBar 高度方法失败（顶部占位改为直接删行）: " + t);
            }
            barHeight = barHm;

            m.hook(target).intercept(chain -> {
                Object ret = chain.proceed();
                Object arg = chain.getArg(0);
                if (!(arg instanceof List)) return ret;
                List<Object> list = castList(arg);

                // 0) 设置主页顶栏左上角那枚键：摘图形源 + 压 0 + 隐藏。
                //    b 置 null 之后 faa.onMeasure 里 getSearchPillLeft() 会从 58dp 回落到 6dp，
                //    标题自然贴左边，左上角不会留一条空带。
                try {
                    for (Object ob : SETTINGS_BARS) {
                        if (!(ob instanceof ViewGroup)) continue;
                        ViewGroup g = (ViewGroup) ob;
                        for (int i = 0; i < g.getChildCount(); i++) {
                            View c = g.getChildAt(i);
                            if (K_CAA == null || c.getClass() != K_CAA) continue;
                            if (SETTINGS_KEYS.contains(c)) continue;
                            stripBackKey(c);
                            ViewGroup.LayoutParams lp = c.getLayoutParams();
                            if (lp != null) {
                                lp.width = 0;
                                lp.height = 0;
                                c.setLayoutParams(lp);
                            }
                            c.setVisibility(View.GONE);
                            SETTINGS_KEYS.add(c);
                            m.log(4, TAG, "✓ 设置主页左上角二维码键已摘掉图形源并压成 0 尺寸");
                        }
                    }
                } catch (Throwable t) {
                    if (sDbg++ < 3) m.log(5, TAG, "⚠ 处理设置页左上角键失败: " + t);
                }

                // 1) 大头像已经不在树里了，给它让位的 120dp 空白行也没有意义。
                //    换成一条正好等于顶栏高度的占位 —— 这和 Telegram 自己在搜索模式下的做法一致，
                //    列表第一行就落在顶栏下沿，页面也从这里开始正常滚动。
                try {
                    Object header = fHeader.get(chain.getThisObject());
                    if (header != null) {
                        int barH = 0;
                        if (barHeight != null) {
                            try {
                                Object hv = barHeight.invoke(null);
                                if (hv instanceof Number) barH = ((Number) hv).intValue();
                            } catch (Throwable ignore) {
                            }
                        }
                        // 顶栏标题已经补上了，这条占位只需要让开状态栏：卡片直接顶到状态栏下沿，
                        // 上方不再留一条 56dp 的空带。
                        int want = barH;
                        try {
                            Object hdr = fHeader.get(chain.getThisObject());
                            if (hdr instanceof View) {
                                int sb = statusBarHeight(((View) hdr).getContext());
                                if (sb > 0) want = sb;
                            }
                        } catch (Throwable ignore) {
                        }
                        barH = want;
                        for (int i = 0; i < list.size(); i++) {
                            Object it = list.get(i);
                            if (!kwbCls.isInstance(it)) continue;
                            if (fView.get(it) != header) continue;
                            if (barH > 0) {
                                list.set(i, kwbD.invoke(null, barH));
                                m.log(4, TAG, "✓ 设置页大头像占位行已换成顶栏高度 " + barH + "px");
                            } else {
                                list.remove(i);
                                m.log(4, TAG, "✓ 设置页大头像占位行已删除");
                            }
                            break;
                        }
                    }
                } catch (Throwable t) {
                    if (sDbg++ < 3) m.log(5, TAG, "⚠ 处理头部占位行失败: " + t);
                }

                // 2) 黑名单行
                StringBuilder sb = new StringBuilder();
                int removed = 0;
                for (int i = list.size() - 1; i >= 0; i--) {
                    Object it = list.get(i);
                    if (!kwbCls.isInstance(it)) continue;
                    Object t;
                    try {
                        t = fm.get(it);
                    } catch (Throwable e) {
                        continue;
                    }
                    if (t == null) continue;
                    String title = t.toString().trim();
                    if (blocked(title)) {
                        sb.append('[').append(title).append(']');
                        list.remove(i);
                        removed++;
                    }
                }
                if (removed > 0) {
                    m.log(4, TAG, "✓ 设置页行目录已删 " + removed + " 项 " + sb);
                }
                return ret;
            });
            m.log(4, TAG, "✓ 已挂设置页行目录过滤 (b1a.b0) → 行从不被创建");
        } catch (Throwable t) {
            m.log(6, TAG, "✗ 挂设置行过滤失败: " + t);
        }
    }

    // ================= 功能增强（翻译解锁） =================

    /**
     * 翻译是 Telegram 的 Premium 功能，门控点是 izb.p()(isPremium)。
     * 让它恒返回 true 即可解锁翻译。这是第一版验证过能生效的方式。
     */
    private static void hookPremium(XposedModule m, ClassLoader cl) {
        try {
            Class<?> izb = Class.forName("izb", false, cl);
            Method p = izb.getDeclaredMethod("p");
            m.hook(p).intercept(chain -> Boolean.TRUE);
            m.log(4, TAG, "✓ 翻译已解锁 (izb.p → true)");
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 翻译解锁失败: " + t);
        }
    }

    // ================= 设置页行目录过滤辅助 =================

    @SuppressWarnings("unchecked")
    private static List<Object> castList(Object o) {
        return (List<Object>) o;
    }

    /** 标题命中 BLOCK_TITLES 黑名单即为要删的行。 */
    private static boolean blocked(String title) {
        if (title == null) return false;
        String t = title.trim();
        for (String b : BLOCK_TITLES) {
            if (b.equalsIgnoreCase(t)) return true;
        }
        return false;
    }

    // ================= 底栏 =================

    /** ActionBarLayout.setFragmentStack 里 new xt0，建完立刻摘掉。 */
    private static void hookTabContainer(XposedModule m, ClassLoader cl) {
        try {
            Class<?> abl = Class.forName("org.telegram.ui.ActionBar.ActionBarLayout", false, cl);
            final Field fTabs = abl.getDeclaredField("F");
            fTabs.setAccessible(true);
            for (Method meth : abl.getDeclaredMethods()) {
                if (!"setFragmentStack".equals(meth.getName())) continue;
                m.hook(meth).intercept(chain -> {
                    Object ret = chain.proceed();
                    try {
                        Object tabs = fTabs.get(chain.getThisObject());
                        if (tabs instanceof View) {
                            View v = (View) tabs;
                            // 底栏已经在 addView 入口压成 0 + GONE 了，这里不要再 removeView：
                            // remove 之后底栏「设置」tab 就彻底 detached，齿轮点它 performClick 会失效
                            // （这正是齿轮进设置时好时坏的原因）。只再兜底 GONE 一次即可，tab 留在树上。
                            if (v.getVisibility() != View.GONE) {
                                v.setVisibility(View.GONE);
                            }
                        }
                    } catch (Throwable ignore) {
                    }
                    return ret;
                });
                m.log(4, TAG, "✓ 已挂 setFragmentStack → tabs 容器只隐藏不移除");
                return;
            }
        } catch (Throwable t) {
            m.log(5, TAG, "⚠ 挂 setFragmentStack 失败: " + t);
        }
    }

    // ================= Activity / 兜底 =================

    private static void hookActivity(XposedModule m) {
        try {
            Method d = Application.class.getDeclaredMethod("dispatchActivityResumed", Activity.class);
            m.hook(d).intercept(chain -> {
                Object ret = chain.proceed();
                try {
                    onResumed((Activity) chain.getArg(0));
                } catch (Throwable ignore) {
                }
                return ret;
            });
        } catch (Throwable t) {
            try {
                Method c = Class.forName("android.app.Instrumentation", false, null)
                        .getDeclaredMethod("callActivityOnResume", Activity.class);
                m.hook(c).intercept(chain -> {
                    Object ret = chain.proceed();
                    try {
                        onResumed((Activity) chain.getArg(0));
                    } catch (Throwable ignore) {
                    }
                    return ret;
                });
            } catch (Throwable t2) {
                m.log(6, TAG, "✗ Activity hook 失败: " + t2);
            }
        }
    }

    private static void onResumed(Activity a) {
        if (a == null) return;
        for (WeakReference<Activity> w : sActs) {
            if (w.get() == a) return;
        }
        sActs.add(new WeakReference<>(a));
        sMod.log(4, TAG, "▶ Activity 可见: " + a.getClass().getName());
        if (sTicks == 0) H.postDelayed(UiPurify::tick, 300);
    }

    private static void tick() {
        try {
            if (sTicks++ > MAX_TICKS) return;
            Activity a = topActivity();
            if (a != null) {
                View root = a.getWindow() == null ? null : a.getWindow().getDecorView();
                if (root != null && root.getWidth() > 0) {
                    if (!PROBE_ONLY) purifyTree(root);
                    if (DUMP_TREE) {
                        StringBuilder sig = new StringBuilder();
                        collectSig(root, sig, 0);
                        String s = sig.toString();
                        if (!s.equals(sLastSig)) {
                            sLastSig = s;
                            dump(a, root);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            sMod.log(6, TAG, "净化异常: " + t);
        }
        long delay = sTicks < FAST_TICKS ? TICK_FAST : TICK_SLOW;
        if (sTicks <= MAX_TICKS) H.postDelayed(UiPurify::tick, delay);
    }

    private static Activity topActivity() {
        for (int i = sActs.size() - 1; i >= 0; i--) {
            Activity a = sActs.get(i).get();
            if (a == null) {
                sActs.remove(i);
            } else if (!a.isFinishing()) {
                return a;
            }
        }
        return null;
    }

    /** 兜底：底栏、头像、ActionBar 高度这些依赖布局时机的，用低频轮询补齐。 */
    private static void purifyTree(View v) {
        if (!(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;

        // 设置页列表：内容不满一屏时也要保留"拖到底"的那一下回弹（Android 12 的拉伸动画）。
        if (K_YXB != null && g.getClass() == K_YXB) {
            if (g.getOverScrollMode() != View.OVER_SCROLL_ALWAYS) {
                g.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
                if (sOverLog++ < 2) sMod.log(4, TAG, "✓ 设置页列表已允许越界回弹");
            }
        }

        // 设置页的行：按要求从视图层直接抹平（数据来自 qi8.H，视图仍会重建，这里兜底）
        if ((K_Y0A != null && g.getClass() == K_Y0A) || (K_U75 != null && g.getClass() == K_U75)) {
            collapseSettingRow(g);
            return;
        }

        // 「点击以开始新聊天」是列表 footer(td3)，不走 ed3.addView，这里兜底压平
        if (K_TD3 != null && g.getClass() == K_TD3) {
            if (g.getChildCount() > 0) {
                g.removeAllViews();
                g.setBackground(null);
                sMod.log(4, TAG, "✓ 「点击以开始新聊天」内容已清空");
            }
            ViewGroup.LayoutParams lp = g.getLayoutParams();
            if (lp != null && lp.height > 0) {
                lp.height = 0;
                g.setLayoutParams(lp);
            }
            return;
        }

        View bar = hasChildOfClass(g, C_V10) ? findChildOfClass(g, C_V10) : null;
        boolean isChatRoot = bar != null;
        if (isChatRoot) {
            if (!sTopIconsDone) ensureTopIcons(bar);
            View list = findDescendantOfClass(g, C_HD3, 4);
            if (list != null) clipListToPadding(list);
        } else if (hasChildOfClass(g, C_TAB_PILL) || hasChildOfClass(g, C_TAB_BG)) {
            purifyTabBar(g);
        }

        for (int i = g.getChildCount() - 1; i >= 0; i--) {
            purifyTree(g.getChildAt(i));
        }
    }

    /** 设置行标题在黑名单里就把这一行压成 0 高并隐藏，不留空洞。 */
    private static void collapseSettingRow(ViewGroup row) {
        String title = cellTitle(row);
        if (title == null || !blocked(title)) return;
        ViewGroup.LayoutParams lp = row.getLayoutParams();
        if (lp != null && lp.height == 0 && row.getVisibility() == View.GONE) return;
        if (lp != null) {
            lp.height = 0;
            row.setLayoutParams(lp);
        }
        row.setVisibility(View.GONE);
        sMod.log(4, TAG, "✓ 设置行已抹平 " + title);
    }

    private static String cellTitle(ViewGroup row) {
        for (int i = 0; i < row.getChildCount(); i++) {
            View c = row.getChildAt(i);
            String t = textOf(c);
            if (t != null) return t;
            if (c instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) c;
                for (int j = 0; j < vg.getChildCount(); j++) {
                    String t2 = textOf(vg.getChildAt(j));
                    if (t2 != null) return t2;
                }
            }
        }
        return null;
    }

    private static String textOf(View v) {
        if (!(v instanceof TextView)) return null;
        CharSequence cs = ((TextView) v).getText();
        if (cs == null) return null;
        String s = cs.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static void purifyTabBar(ViewGroup root) {
        View pill = findDescendantOfClass(root, C_TAB_PILL, 2);
        if (pill instanceof ViewGroup) {
            ViewGroup pg = (ViewGroup) pill;
            if (sSettingsTab == null && pg.getChildCount() > 3) {
                sSettingsTab = pg.getChildAt(3);
                // 把设置 tab 的点击回调摘出来存着：tab 稍后会被 removeView，
                // 但 onClick 里走的是本体 DialogActivity 导航，跟 view 是否 attached 无关，
                // 之后齿轮点击直接调它，等于「本体自己点了一次设置」。
                try {
                    java.lang.reflect.Field lf = View.class.getDeclaredField("mListenerInfo");
                    lf.setAccessible(true);
                    Object li = lf.get(sSettingsTab);
                    if (li != null) {
                        java.lang.reflect.Field of = li.getClass().getDeclaredField("mOnClickListener");
                        of.setAccessible(true);
                        Object l = of.get(li);
                        if (l instanceof View.OnClickListener) {
                            sSettingsClick = (View.OnClickListener) l;
                            sMod.log(4, TAG, "· 已摘取设置 tab 的点击回调");
                        }
                    }
                } catch (Throwable t) {
                    sMod.log(5, TAG, "⚠ 摘取设置 tab 点击回调失败: " + t);
                }
            }
        }
        List<View> kill = new ArrayList<>();
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            String cn = c.getClass().getName();
            // 只删背景和占位条。pill 胶囊（sa6，里面是 4 个 tab，含「设置」）不能删 ——
            // 齿轮进设置靠的是设置 tab 的 performClick，pill 一 remove 就 detached、点击失效。
            // pill 的视觉隐藏已经在 addView 入口压 0 + GONE 了，这里留着它不影响外观。
            if (C_TAB_BG.equals(cn) || C_TAB_SPACER.equals(cn)) {
                kill.add(c);
            }
        }
        removeAll(kill, "底栏");
    }

    // ================= 工具 =================

    private static void removeAll(List<View> views, String what) {
        List<ViewGroup> parents = new ArrayList<>();
        for (View v : views) {
            ViewParent p = v.getParent();
            if (p instanceof ViewGroup) {
                parents.add((ViewGroup) p);
                ((ViewGroup) p).removeView(v);
                sPurified++;
                sMod.log(4, TAG, "✓ 已删除[" + what + "] " + v.getClass().getName() + " #" + sPurified);
            }
        }
        for (ViewGroup p : parents) p.requestLayout();
    }

    private static boolean hasChildOfClass(View v, String cls) {
        if (!(v instanceof ViewGroup)) return false;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            if (cls.equals(g.getChildAt(i).getClass().getName())) return true;
        }
        return false;
    }

    private static View findChildOfClass(ViewGroup g, String cls) {
        for (int i = 0; i < g.getChildCount(); i++) {
            if (cls.equals(g.getChildAt(i).getClass().getName())) return g.getChildAt(i);
        }
        return null;
    }

    private static View findDescendantOfClass(View v, String cls, int depth) {
        if (depth <= 0 || !(v instanceof ViewGroup)) return null;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (cls.equals(c.getClass().getName())) return c;
            View r = findDescendantOfClass(c, cls, depth - 1);
            if (r != null) return r;
        }
        return null;
    }

    // ================= 探针 =================

    private static void collectSig(View v, StringBuilder sb, int depth) {
        if (depth > 32) return;
        sb.append(v.getClass().getName());
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null) sb.append('#').append(t);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int n = g.getChildCount();
            sb.append('[').append(n).append(']');
            for (int i = 0; i < n; i++) collectSig(g.getChildAt(i), sb, depth + 1);
        }
        sb.append(';');
    }

    private static void dump(Activity a, View root) {
        StringBuilder sb = new StringBuilder(64 * 1024);
        int[] c = new int[1];
        walk(root, 0, sb, c);
        sMod.log(4, TAG, "===== DUMP #" + (++sDumps) + " " + a.getClass().getName() + " nodes=" + c[0] + " =====");
        for (String line : sb.toString().split("\n")) sMod.log(4, TAG, line);
        sMod.log(4, TAG, "===== END #" + sDumps + " =====");
    }

    private static void walk(View v, int depth, StringBuilder sb, int[] counter) {
        if (depth > 30 || counter[0] > 900) return;
        counter[0]++;
        sb.append("T").append(depth).append(' ');
        sb.append(v.getClass().getName());
        try {
            int id = v.getId();
            if (id != View.NO_ID) {
                String en;
                try {
                    en = v.getResources().getResourceEntryName(id);
                } catch (Throwable t) {
                    en = "0x" + Integer.toHexString(id);
                }
                sb.append(" id=").append(en);
            }
        } catch (Throwable ignore) {
        }
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        sb.append(' ').append(v.getWidth()).append('x').append(v.getHeight())
                .append(" @").append(loc[0]).append(',').append(loc[1])
                .append(" top=").append(v.getTop())
                .append(" pad=").append(v.getPaddingTop()).append('/').append(v.getPaddingBottom())
                .append(" ty=").append((int) v.getTranslationY());
        if (v.getVisibility() != View.VISIBLE) sb.append(" vis=").append(v.getVisibility());
        if (v.isClickable()) sb.append(" clickable");
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null && t.length() > 0) {
                String s = t.toString().replace('\n', ' ');
                sb.append(" text=\"").append(s.length() > 40 ? s.substring(0, 40) + "…" : s).append('"');
            }
        }
        sb.append('\n');
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) walk(g.getChildAt(i), depth + 1, sb, counter);
        }
    }
}
