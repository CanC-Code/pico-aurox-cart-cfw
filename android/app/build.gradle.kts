plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
}

android {
  namespace = "com.auroxaddon.app"
  compileSdk = 34

  buildFeatures {
    aidl = true
    buildConfig = true
  }

  defaultConfig {
    applicationId = "com.auroxaddon.app"
    minSdk = 26
    targetSdk = 34
    versionCode = 2
    versionName = "0.3.0-rc1"
  }

  signingConfigs {
    create("release") {
      val ksPath = System.getenv("AUROX_KEYSTORE_PATH")
      if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
        storeFile = file(ksPath)
        storePassword = System.getenv("AUROX_KEYSTORE_PASSWORD")
        keyAlias = System.getenv("AUROX_KEY_ALIAS")
        keyPassword = System.getenv("AUROX_KEY_PASSWORD")
      }
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      val relCfg = signingConfigs.findByName("release")
      if (relCfg?.storeFile != null) {
        signingConfig = relCfg
      }
    }
  }

  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  kotlinOptions {
    jvmTarget = "17"
  }
}

dependencies {
  implementation("androidx.documentfile:documentfile:1.0.1")
  implementation("dev.rikka.shizuku:api:13.1.5")
  implementation("dev.rikka.shizuku:provider:13.1.5")
  implementation("androidx.appcompat:appcompat:1.7.0")
  implementation("androidx.core:core-ktx:1.13.1")
  implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
  implementation("com.google.android.material:material:1.12.0")
  implementation("androidx.viewpager2:viewpager2:1.1.0")
}
