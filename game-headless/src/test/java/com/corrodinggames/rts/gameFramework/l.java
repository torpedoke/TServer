package com.corrodinggames.rts.gameFramework;

import android.content.Context;

/** 最小签名替身。若检查过程意外初始化或调用工厂，测试必须失败。 */
public abstract class l {
    static {
        if (Boolean.parseBoolean("true")) {
            throw new IllegalStateException("engine initialized during inspection");
        }
    }

    public static synchronized l a(Context context, n callback) {
        throw new AssertionError("factory invoked during inspection");
    }

    public static l B() {
        throw new AssertionError("singleton accessed during inspection");
    }
}
