plugins {
    id("com.android.application")
}

android {
    namespace = "com.hyperautodim"

    // libxposed api 102 的 AAR 元数据声明需要 compileSdk>=37（预览平台）。
    // 公开 SDK 最高为 36，此处用 36 编译并关闭 AAR 元数据校验；
    // 模块只用到 XposedModule / XposedInterface 的稳定签名，不依赖 37 的新 API。
    compileSdk = 36

    defaultConfig {
        applicationId = "com.hyperautodim"
        minSdk = 29
        targetSdk = 34
        versionCode = 113
        versionName = "1.1.3"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 不混淆：Hook 目标为宿主混淆名，混淆本模块只会增加排查难度
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = false
    }
}

// 关闭 AAR 元数据校验（见上）
tasks.configureEach {
    if (name.startsWith("check") && name.endsWith("AarMetadata")) {
        enabled = false
    }
}

dependencies {
    // 现代 libxposed API（102）。compileOnly：运行时实现由 LSPosed 注入
    compileOnly("io.github.libxposed:api:102.0.0")
}
