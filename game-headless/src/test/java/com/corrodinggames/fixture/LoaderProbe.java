package com.corrodinggames.fixture;

public final class LoaderProbe {
    static {
        // 加载类时不应执行；只供验证 initialize=false 的边界。
        if (Boolean.parseBoolean("true")) {
            throw new IllegalStateException("probe initialized");
        }
    }
}
