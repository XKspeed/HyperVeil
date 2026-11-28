package com.hyperautodim.hook;

/** 版本信息单点定义，模块 app 与 Hook 侧共用（app 侧无 Hook 类依赖，故单独放置） */
public final class BuildInfo {
    public static final String VERSION = "1.1.3";
    public static final int VERSION_CODE = 113;

    private BuildInfo() {
    }
}
