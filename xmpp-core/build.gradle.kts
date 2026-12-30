// Ядро jabberX: замінює нативний TDLib, зберігаючи інтерфейс org.drinkless.tdlib.Client і модель TdApi.
plugins {
    id("java-toolchain-convention")
    id(libs.plugins.android.library.get().pluginId)
    id("tgx-module")
}

dependencies {
    implementation(libs.androidx.annotation)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
}

android {
    namespace = "jabberx.core"

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}
