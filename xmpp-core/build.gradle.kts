// Ядро jabberX: замінює нативний TDLib, зберігаючи інтерфейс org.drinkless.tdlib.Client і модель TdApi.
import tgx.gradle.task.BuildPqTask

plugins {
    id("java-toolchain-convention")
    id(libs.plugins.android.library.get().pluginId)
    id("tgx-config")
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
    val smack = libs.versions.smack.get()
    implementation("org.igniterealtime.smack:smack-android-extensions:$smack")
    implementation("org.igniterealtime.smack:smack-tcp:$smack")
    implementation("org.igniterealtime.smack:smack-experimental:$smack")
    // Подвійний храповик для OMEMO: чиста Java, той самий код, що й у Conversations
    implementation("org.whispersystems:signal-protocol-java:${libs.versions.signal.protocol.get()}")
    // Потокове шифрування файлів: системний AES-GCM тримає в пам'яті весь файл
    implementation("org.bouncycastle:bcprov-jdk18on:${libs.versions.bouncycastle.get()}")
    // OpenPGP: лише формат і шифри, ключі зберігає ядро
    implementation("org.bouncycastle:bcpg-jdk18on:${libs.versions.bouncycastle.get()}")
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

// PQ-OMEMO2: Java-версії libsignal із постквантовими ключами немає, тож це єдиний нативний код ядра
fun registerPq(name: String, output: String, wanted: Provider<out Collection<String>>) = tasks.register<BuildPqTask>(name) {
    group = "Setup"
    directory.set(layout.projectDirectory.dir("pq"))
    sources.from(fileTree("pq") {
        exclude("target", "libsignal/.git", "libsignal/java", "libsignal/node", "libsignal/swift", "libsignal/target")
    })
    abis.set(wanted.map { it.toList() })
    sdkDir.set(tgxConfig.config.map { it.sdkDir })
    ndkVersion.set(tgxConfig.config.map { it.build.primaryNdkVersion })
    rustDir.set(tgxConfig.config.map { it.rustDir })
    rustVersion.set(tgxConfig.config.map { it.build.rustVersion })
    targetDir.set(layout.buildDirectory.dir("pq-target"))
    outputDir.set(layout.buildDirectory.dir(output))
}
val buildPq = registerPq("buildPq", "generated/pq/android", tgxConfig.abiFilters)
val buildPqHost = registerPq("buildPqHost", "generated/pq/host", provider { listOf("host") })

android.sourceSets["main"].jniLibs.directories.add(layout.buildDirectory.dir("generated/pq/android").get().asFile.path)
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach { dependsOn(buildPq) }
tasks.withType<Test>().configureEach {
    dependsOn(buildPqHost)
    maxParallelForks = 3
    // Живий співрозмовник для ручних випробувань: див. LivePeer
    providers.gradleProperty("peer").orNull?.let {
        systemProperty("jabberx.peer", it)
        systemProperty("jabberx.peer.data", providers.gradleProperty("peerData").get())
        systemProperty("jabberx.peer.log", providers.gradleProperty("peerLog").get())
    }
    systemProperty("jabberx.pq", layout.buildDirectory.file("generated/pq/host/host/${System.mapLibraryName("jabberx_pq")}").get().asFile.path)
}
