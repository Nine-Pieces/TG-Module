package com.z.tgpurify;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;

/**
 * Telegram 下载加速核心。
 *
 * 原理（已对照 Telegram 13.4.0 官方 APK 反编译确认）：
 *  Telegram 的免费账号在客户端侧被两道限制卡住：
 *    1) downloadConnectionsCount = 2       —— 只用 2 条下载连接，带宽跑不满
 *    2) 下载字节预算 = 2MB（会员 16MB）     —— currentMaxDownloadRequests = 预算 / 分片大小
 *  加上分片只有 128KB，单次 upload.getFile 只能拿 128KB，高延迟链路上往返浪费极大。
 *
 *  本模块做的三件事：
 *    - 分片提到 1MB（Telegram 单次 RPC 上限）
 *    - 并发连接池提到 8（ConnectionsManager.DownloadConnectionsCount 的硬上限）
 *    - 关掉字节预算，把在途请求数提到 16
 *
 * 类名/字段名均为该版本 R8 混淆后的真实名字，见下方常量。
 */
final class TgAccel {

    static final String TAG = "电报净化";

    // ==== Telegram 13.4.0 (org.telegram.messenger.web, versionCode 73719) 的混淆映射 ====
    // 原始类：org.telegram.messenger.FileLoadOperation
    static final String FLO_CLASS = "j44";

    static final String F_CHUNK_BIG   = "n";   // int    downloadChunkSizeBig
    static final String F_REQ         = "o";   // byte   maxDownloadRequests
    static final String F_REQ_BIG     = "p";   // byte   maxDownloadRequestsBig
    static final String F_USE_BUDGET  = "f";   // bool   useDownloadByteBudget
    static final String F_CONNECTIONS = "g";   // byte   downloadConnectionsCount
    static final String F_INFLIGHT    = "k0";  // int    currentMaxDownloadRequests

    static final String M_UPDATE_PARAMS = "r"; // ()V  updateParams
    static final String M_UPDATE_BUDGET = "q"; // ()V  updateDownloadByteBudget

    static final int  CHUNK_SIZE    = 1024 * 1024;  // 1 MiB，upload.getFile 单次上限
    static final byte MAX_REQUESTS  = 8;
    static final byte CONNECTIONS   = 8;            // = ConnectionsManager.DownloadConnectionsCount
    static final int  MAX_INFLIGHT  = 16;

    static final long MAPPED_VERSION_CODE = 73719L;

    private static boolean sInstalled;
    private static int sApplied;

    private TgAccel() {
    }

    static void install(XposedModule m, ClassLoader cl, String pkg, long versionCode) {
        if (sInstalled) return;
        sInstalled = true;

        if (versionCode != MAPPED_VERSION_CODE) {
            m.log(5, TAG, "⚠ 版本 " + versionCode + " 与映射基准 " + MAPPED_VERSION_CODE
                    + " 不一致，尝试按同结构 hook，失败会打印原因");
        }

        Class<?> flo;
        try {
            flo = Class.forName(FLO_CLASS, false, cl);
        } catch (Throwable t) {
            m.log(6, TAG, "✗ 找不到混淆类 " + FLO_CLASS + "，该 Telegram 版本需要重新映射");
            return;
        }

        Field fChunk = field(flo, F_CHUNK_BIG);
        Field fReq = field(flo, F_REQ);
        Field fReqBig = field(flo, F_REQ_BIG);
        Field fBudget = field(flo, F_USE_BUDGET);
        Field fConn = field(flo, F_CONNECTIONS);
        Field fInflight = field(flo, F_INFLIGHT);

        if (fChunk == null || fReq == null || fReqBig == null
                || fBudget == null || fConn == null || fInflight == null) {
            m.log(6, TAG, "✗ 字段映射不完整（" + F_CHUNK_BIG + "/" + F_REQ + "/" + F_REQ_BIG
                    + "/" + F_USE_BUDGET + "/" + F_CONNECTIONS + "/" + F_INFLIGHT + "），跳过加速");
            return;
        }

        try {
            // 1) updateParams()：分片与请求数默认值
            Method r = flo.getDeclaredMethod(M_UPDATE_PARAMS);
            m.hook(r).intercept(chain -> {
                Object ret = chain.proceed();
                try {
                    applyParams(chain.getThisObject(), fChunk, fReq, fReqBig);
                } catch (Throwable ignore) {
                }
                return ret;
            });

            // 2) updateDownloadByteBudget()：关预算、拉高并发与在途数
            Method q = flo.getDeclaredMethod(M_UPDATE_BUDGET);
            m.hook(q).intercept(chain -> {
                Object ret = chain.proceed();
                try {
                    applyBudget(chain.getThisObject(), fBudget, fConn, fInflight);
                    noteApplied(m);
                } catch (Throwable ignore) {
                }
                return ret;
            });

            // 3) 构造函数：实例一建好就把默认值改掉，覆盖没走到上面两条的路径
            for (Constructor<?> ctor : flo.getDeclaredConstructors()) {
                m.hook(ctor).intercept(chain -> {
                    Object ret = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        applyParams(self, fChunk, fReq, fReqBig);
                        applyBudget(self, fBudget, fConn, fInflight);
                    } catch (Throwable ignore) {
                    }
                    return ret;
                });
            }

            m.log(4, TAG, "✓ 加速已挂载 pkg=" + pkg
                    + " 分片=" + (CHUNK_SIZE / 1024) + "KB 并发=" + CONNECTIONS
                    + " 在途=" + MAX_INFLIGHT);
        } catch (Throwable t) {
            m.log(6, TAG, "✗ hook 失败: " + t);
        }
    }

    private static Field field(Class<?> c, String name) {
        try {
            Field f = c.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void applyParams(Object self, Field fChunk, Field fReq, Field fReqBig)
            throws IllegalAccessException {
        fChunk.setInt(self, CHUNK_SIZE);
        fReq.setByte(self, MAX_REQUESTS);
        fReqBig.setByte(self, MAX_REQUESTS);
    }

    private static void applyBudget(Object self, Field fBudget, Field fConn, Field fInflight)
            throws IllegalAccessException {
        fBudget.setBoolean(self, false);
        fConn.setByte(self, CONNECTIONS);
        fInflight.setInt(self, MAX_INFLIGHT);
    }

    private static void noteApplied(XposedModule m) {
        if (sApplied < 3) {
            sApplied++;
            m.log(4, TAG, "加速生效 #" + sApplied + " 分片=1MB 连接=8 在途=16 预算=关");
        }
    }
}
