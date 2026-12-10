plugins {
    id("com.android.application") version "9.2.1"
}

android {
    namespace = "com.nui.voicemock"
    compileSdk = 37

    defaultConfig {
        // 故意用与车机语音助手相同的包名，模拟器上就能真实走 NUI 的无障碍识别链路
        applicationId = "com.baidu.che.codriver"
        minSdk = 21
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}