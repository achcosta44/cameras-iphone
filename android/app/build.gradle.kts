plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "br.cameras"
    compileSdk = 35
    defaultConfig {
        applicationId = "br.cameras.yoosee"
        minSdk = 26
        targetSdk = 34
        versionCode = (System.getenv("NUMERO") ?: "1").toInt()
        versionName = "1.$versionCode"
    }
    signingConfigs {
        create("chave") {
            storeFile = file(System.getenv("CHAVE_ARQUIVO") ?: "sem-chave.p12")
            storePassword = System.getenv("CHAVE_SENHA")
            keyAlias = "cameras"
            keyPassword = System.getenv("CHAVE_SENHA")
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.getByName("chave") }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false }
}
