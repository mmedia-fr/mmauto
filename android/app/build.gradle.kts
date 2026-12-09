plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "fr.mmedia.claudevoiture"
    compileSdk = 34

    defaultConfig {
        applicationId = "fr.mmedia.claudevoiture"
        minSdk = 29
        targetSdk = 34
        // Minutes depuis 1970 : chaque construction remplace la précédente sans calcul à la main.
        versionCode = (System.currentTimeMillis() / 60000).toInt()
        versionName = "0.5.0"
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
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // CarConnection (accueil, début et fin des trajets du carnet de route) et, depuis la 0.4.0,
    // l'écran à gabarits de la messagerie : conversation, relecture, « Parler » (CarAudioRecord).
    implementation("androidx.car.app:app:1.7.0")
    // Micro de la voiture sous Android Auto (0.4.2) : CarAudioRecord.create() charge par réflexion
    // ProjectedCarAudioRecord, qui n'est que dans cet artefact. Sans lui, « Parler » lève
    // IllegalStateException (« CarAudioRecord not configured ») avant toute capture : le bouton
    // micro des 0.4.0 et 0.4.1 ne pouvait pas capter le son (relevé le 2026-12-08).
    implementation("androidx.car.app:app-projected:1.7.0")

    testImplementation("junit:junit:4.13.2")
    // org.json d'Android n'existe pas hors du téléphone : la vraie bibliothèque pour les essais.
    testImplementation("org.json:json:20240303")
}
