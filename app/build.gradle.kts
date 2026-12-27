plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

ksp {
    // Room writes the database schema here on every build; commit these files so migrations can be checked.
    arg("room.schemaLocation", "$projectDir/schemas")
}

// An OAuth client ID of type "Android" from Google Cloud. Blank hides Google sign-in.
val googleClientId: String = System.getenv("GOOGLE_CLIENT_ID").orEmpty().trim()

val keystorePath: String? = System.getenv("SIGNING_KEYSTORE_PATH")

android {
    namespace = "app.imapmail"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.imapmail"
        minSdk = 30
        targetSdk = 34
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 4
        versionName = "2.3"
        // "owner/name" of the public GitHub repository that holds released APKs. Editable in Settings.
        buildConfigField("String", "UPDATE_REPO", "\"${System.getenv("UPDATE_REPO").orEmpty()}\"")
        buildConfigField("String", "GOOGLE_CLIENT_ID", "\"$googleClientId\"")
        manifestPlaceholders["oauthScheme"] = if (googleClientId.isBlank()) "app.imapmail.oauth"
        else "com.googleusercontent.apps." + googleClientId.removeSuffix(".apps.googleusercontent.com")
    }

    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("SIGNING_PASSWORD")
                keyAlias = "patronora"
                keyPassword = System.getenv("SIGNING_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.15"
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/LICENSE.md",
                "META-INF/NOTICE.md",
                "META-INF/LICENSE",
                "META-INF/NOTICE",
                "META-INF/DEPENDENCIES",
            )
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.foundation:foundation")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.fragment:fragment-ktx:1.8.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Encrypted storage for accounts and settings
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Offline cache, outbox, snoozes, contacts
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Background sync, scheduled send, snooze
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // App lock
    implementation("androidx.biometric:biometric:1.1.0")

    // IMAP + SMTP (JavaMail port for Android)
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")
}
