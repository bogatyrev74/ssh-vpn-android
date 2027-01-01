import java.util.Properties

plugins { id("com.android.application") }

android {
    namespace = "dev.sshvpn"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "dev.sshvpn"
        minSdk = 26
        targetSdk = 36
        versionCode = 110213
        versionName = "11.2.13"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        externalNativeBuild {
            ndkBuild {
                targets += "hev-socks5-tunnel"
                // Keeps local source paths out of the library. -O3 repeats the flag from
                // the library's Application.mk, which this setting overrides.
                cFlags += listOf("-O3", "-ffile-prefix-map=$rootDir=.")
            }
        }
    }
    externalNativeBuild { ndkBuild { path = file("../third_party/hev-socks5-tunnel/Android.mk") } }

    buildFeatures { buildConfig = true }
    // keystore.properties and the keystore are git-ignored; without them release stays unsigned.
    val signing = rootProject.file("keystore.properties").takeIf { it.exists() }
        ?.let { f -> Properties().apply { f.inputStream().use(::load) } }
    if (signing != null) signingConfigs.create("release") {
        storeFile = rootProject.file(signing.getProperty("storeFile"))
        keyAlias = signing.getProperty("keyAlias")
        storePassword = signing.getProperty("password")
        keyPassword = signing.getProperty("password")
    }
    buildTypes {
        // test-config.json (git-ignored) seeds the server list of debug builds only.
        val seed = rootProject.file("test-config.json").takeIf { it.exists() }?.readText().orEmpty()
        fun literal(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "\\n") + "\""
        debug { buildConfigField("String", "SEED_CONFIG", literal(seed)) }
        release {
            buildConfigField("String", "SEED_CONFIG", "\"\"")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources { excludes += listOf("META-INF/versions/**", "META-INF/*.md", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES") } }
}

dependencies {
    implementation("com.hierynomus:sshj:0.50.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87") // same version sshj uses
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.apache.sshd:sshd-core:2.21.0")
}
