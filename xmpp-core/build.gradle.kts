// Ядро jabberX: замінює нативний TDLib, зберігаючи інтерфейс org.drinkless.tdlib.Client і модель TdApi.
plugins {
    id("java-toolchain-convention")
    id(libs.plugins.android.library.get().pluginId)
    id("tgx-module")
}

// XmlPullParser вбудований в Android; його копія в APK ламає R8
configurations.configureEach {
    exclude(group = "xpp3")
    exclude(group = "org.codelibs", module = "xpp3")
}

dependencies {
    implementation(libs.androidx.annotation)
    // XMPP
    val smack = "4.5.0"
    implementation("org.igniterealtime.smack:smack-android-extensions:$smack")
    implementation("org.igniterealtime.smack:smack-tcp:$smack")
    implementation("org.igniterealtime.smack:smack-experimental:$smack")
    // Подвійний храповик для OMEMO: чиста Java, той самий код, що й у Conversations
    implementation("org.whispersystems:signal-protocol-java:2.8.1")
    // Потокове шифрування файлів: системний AES-GCM тримає в пам'яті весь файл
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.16")
}

android {
    namespace = "jabberx.core"

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}
