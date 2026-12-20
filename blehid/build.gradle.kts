plugins {
    id("com.android.library")
}

// Open-Kindle-Click-Android's Kindle Click peripheral (Apache-2.0), shared by the phone and watch apps.
android {
    namespace = "jp.kshoji.blehid"
    compileSdk = 35
    defaultConfig { minSdk = 33 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api("androidx.annotation:annotation:1.9.1")
}
