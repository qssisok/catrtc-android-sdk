plugins {
    id("com.android.library") version "8.5.2"
    kotlin("android") version "1.9.24"
    `maven-publish`
}

group = "com.keke.catrtc"
version = "1.9.5"

// Resolve the two original binaries only as inputs to the SDK build.
// Neither must enter the consumer's dependency graph.
val liveKitAar by configurations.creating { isCanBeConsumed = false; isTransitive = false }
val liteJar by configurations.creating { isCanBeConsumed = false; isTransitive = false }
val mediaDir = layout.buildDirectory.dir("generated/isolated-livekit")
val isolateMedia by tasks.registering(Exec::class) {
    inputs.files(liveKitAar, liteJar)
    inputs.dir("tools/isolated_livekit")
    outputs.dir(mediaDir)
    doFirst {
        commandLine("python3", "-B", "tools/isolated_livekit/build.py",
            mediaDir.get().asFile, liveKitAar.singleFile, liteJar.singleFile)
    }
}
fun mediaFile(path: String) = files(mediaDir.map { it.file(path) }).builtBy(isolateMedia)


android {
    namespace = "com.keke.catrtc"
    compileSdk = 34
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 26
        buildConfigField("String", "SDK_VERSION", "\"${project.version}\"")
        consumerProguardFiles("consumer-rules.pro", mediaDir.get().file("consumer.pro").asFile)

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

    sourceSets["main"].assets.srcDir(mediaDir.get().dir("assets"))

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

tasks.named("preBuild") { dependsOn(isolateMedia) }

dependencies {
    liveKitAar("io.livekit:livekit-android:2.32.0@aar")
    liteJar("com.google.protobuf:protobuf-javalite:3.25.9@jar")
    implementation(mediaFile("catrtc-media.jar"))
    lintPublish(mediaFile("lint.jar"))

    // Retain LiveKit 2.32.0's transport and Android dependencies. OkHttp and
    // coroutines are shared with the SDK below. The Lite runtime is private.
    implementation("io.github.webrtc-sdk:android-prefixed:150.7871.10")
    implementation("com.github.davidliu:audioswitch:039a35aefab7747c557242fa216c9ea11743b604")
    implementation("com.vdurmont:semver4j:3.1.0")
    implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.9.25")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.5.0")
    implementation("io.livekit:livekit-ffi-android:0.13.2")
    implementation("com.auth0.android:jwtdecode:2.0.2")
    implementation("androidx.annotation:annotation:1.7.1")
    implementation("androidx.core:core:1.13.1")
    implementation("javax.sip:android-jain-sip-ri:1.3.0-91")
    implementation("com.google.dagger:dagger:2.46")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.oboe:oboe:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("com.google.protobuf:protobuf-java:3.22.3")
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
