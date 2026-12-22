plugins {
    id("com.android.library") version "8.5.2"
    kotlin("android") version "1.9.24"
    `maven-publish`
}

group = "com.keke.catrtc"
version = "1.7.0"

android {
    namespace = "com.keke.catrtc"
    compileSdk = 34
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 26
        buildConfigField("String", "SDK_VERSION", "\"${project.version}\"")
        consumerProguardFiles("consumer-rules.pro")

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-O3", "-ffast-math")
                arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildFeatures {
        prefab = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    implementation("io.livekit:livekit-android:2.32.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.oboe:oboe:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                groupId = "com.keke.catrtc"
                artifactId = "catrtc-android-sdk"
                version = project.version.toString()

                pom {
                    name.set("CatRTC Android SDK")
                    description.set("Android voice rooms with LiveKit, media audio and real RTP telemetry.")
                    url.set("https://github.com/qssisok/catrtc-android-sdk")
                    licenses {
                        license {
                            name.set("MIT License")
                            url.set("https://opensource.org/licenses/MIT")
                        }
                    }
                }
            }
        }
        repositories {
            maven {
                name = "Distribution"
                url = uri(layout.buildDirectory.dir("distribution"))
            }
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/qssisok/catrtc-android-sdk")
                credentials {
                    username = System.getenv("GITHUB_ACTOR") ?: "qssisok"
                    password = System.getenv("GITHUB_TOKEN") ?: ""
                }
            }
        }
    }
}
