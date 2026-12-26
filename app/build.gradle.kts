import com.google.firebase.appdistribution.gradle.firebaseAppDistribution

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.android)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.google.services)
  alias(libs.plugins.firebase.appdistribution)
  alias(libs.plugins.devtools.ksp)
}

android {
    namespace = "com.example.nailnutri"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.example.nailnutri"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("debugSign") {
            storeFile = file(
                System.getenv("ANDROID_KEYSTORE_PATH") 
                ?: "${System.getProperty("user.home")}/.android/debug.keystore"
            )
            storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: "android"
            keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: "androiddebugkey"
            keyPassword = System.getenv("ANDROID_KEY_PASSWORD") ?: "android"
        }
        create("releaseSign") {
            val debugKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH") 
                ?: "${System.getProperty("user.home")}/.android/debug.keystore"
            val debugKeystorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: "android"
            val debugKeyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: "androiddebugkey"
            val debugKeyPassword = System.getenv("ANDROID_KEY_PASSWORD") ?: "android"
            
            val ksPath = System.getenv("RELEASE_KEYSTORE_PATH")
            val ksPassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
            val kAlias = System.getenv("RELEASE_KEY_ALIAS")
            val kPassword = System.getenv("RELEASE_KEY_PASSWORD")
            
            val keystoreFile = if (!ksPath.isNullOrEmpty()) file(ksPath) else null
            
            if (keystoreFile != null && keystoreFile.exists() && !ksPassword.isNullOrEmpty() && !kAlias.isNullOrEmpty() && !kPassword.isNullOrEmpty()) {
                storeFile = keystoreFile
                storePassword = ksPassword
                keyAlias = kAlias
                keyPassword = kPassword
            } else {
                storeFile = file(debugKeystorePath)
                storePassword = debugKeystorePassword
                keyAlias = debugKeyAlias
                keyPassword = debugKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs["releaseSign"]
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            firebaseAppDistribution {
                artifactType = "APK"
                testers = "tester@example.com"
            }
        }
        debug {
            signingConfig = signingConfigs["debugSign"]
            firebaseAppDistribution {
                artifactType = "APK"
                testers = "tester@example.com"
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
      compose = true
      aidl = false
      buildConfig = false
      shaders = false
    }

    packaging {
      resources {
        excludes += "/META-INF/{AL2.0,LGPL2.1}"
      }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation("androidx.compose.material:material-icons-core")
  implementation("androidx.compose.material:material-icons-extended")
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  // Navigation
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.lifecycle.viewmodel.navigation3)

  // CameraX
  implementation(libs.androidx.camera.core)
  implementation(libs.androidx.camera.camera2)
  implementation(libs.androidx.camera.lifecycle)
  implementation(libs.androidx.camera.view)

  // Google Generative AI (Gemini)
  implementation(libs.google.generativeai)

  // MediaPipe GenAI Tasks (Gemma)
  implementation(libs.mediapipe.tasks.genai)

  // TFLite runtime + GPU delegate (includes native .so libs required on device)
  implementation("org.tensorflow:tensorflow-lite:2.17.0")
  implementation("org.tensorflow:tensorflow-lite-gpu:2.17.0")

// The guice dependency pulled by TFLite requires minSdk 26
configurations.all {
    exclude(group = "com.google.inject")
}

  // Kotlinx Serialization JSON
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")

  // WorkManager
  implementation(libs.work.runtime.ktx)

  // Security Crypto
  implementation("androidx.security:security-crypto:1.1.0-alpha06")

  // Room DB
  implementation(libs.room.runtime)
  implementation(libs.room.ktx)
  ksp(libs.room.compiler)
}

// ---------------------------------------------------------------------------
// Build-time task: train nail classifier model from Kaggle dataset
// ---------------------------------------------------------------------------
val nailModelTask = tasks.register("trainNailModel") {
    description = "Download nail dataset from Kaggle and train TFLite model"
    group = "build"
    notCompatibleWithConfigurationCache("runs external Python script for ML model training")
    doLast {
        val projectDir = project.projectDir
        val v3File = File(projectDir, "src/main/assets/model_v3.tflite")
        val legacyFile = File(projectDir, "src/main/assets/nail_classifier.tflite")
        val scriptFile = File(projectDir.parentFile, "model_training/train_nail_classifier.py")
        val dataCsv = File(projectDir.parentFile, "datasets/all_nail_data.csv")
        if (v3File.exists() || legacyFile.exists()) {
            logger.lifecycle("Bundled nail model already exists (${if (v3File.exists()) v3File.name else legacyFile.name}), skipping build-time training.")
            logger.lifecycle("  To retrain, run model_training/train_nail_classifier.py directly.")
        } else if (!dataCsv.exists()) {
            logger.warn("Dataset CSV not found at $dataCsv. Skipping build-time training (run scripts/download_nail_datasets.py & preprocess_nail_data.py first).")
        } else {
            logger.lifecycle("Training nail classifier model via model_training/train_nail_classifier.py...")
            val pythonCmd = if (System.getProperty("os.name").lowercase().contains("windows")) "python" else "python3"
            val proc = ProcessBuilder(
                pythonCmd, scriptFile.absolutePath,
                "--data_csv", dataCsv.absolutePath,
                "--output_dir", File(projectDir, "src/main/assets").absolutePath,
                "--model_name", "model_v3.tflite"
            )
                .directory(projectDir.parentFile)
                .inheritIO()
                .start()
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                logger.warn("Model training exited with code $exitCode.")
                logger.warn("  The app will fall back to the rule-based classifier.")
            } else if (v3File.exists()) {
                logger.lifecycle("Nail classifier model_v3.tflite trained successfully!")
            }
        }
    }
}

// Run training before merging assets so the .tflite is packaged into the APK
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(nailModelTask)
}

