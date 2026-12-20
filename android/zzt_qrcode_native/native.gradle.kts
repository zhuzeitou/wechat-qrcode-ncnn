import com.android.build.api.dsl.LibraryExtension

// Applied Kotlin scripts do not inherit the caller's plugin classpath.
// Reuse the root's resolved plugins so LibraryExtension has the same class loader.
buildscript {
    dependencies {
        classpath(files(rootProject.buildscript.configurations.getByName("classpath")))
    }
}

val nativeDir = layout.projectDirectory.dir("../zzt_qrcode_native")
val usePrebuilt = providers.gradleProperty("ZZT_USE_PREBUILT").getOrElse("ON").uppercase()
require(usePrebuilt == "ON" || usePrebuilt == "OFF") { "ZZT_USE_PREBUILT must be ON or OFF" }

// AGP does not package a CMake project containing only IMPORTED targets.
// Stage complete pairs for jniLibs; CMake handles every other ABI.
val abis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
val coreLib = "libzzt_qrcode.so"
val jniLib = "libzzt_qrcode_jni.so"
fun prebuiltDir(abi: String) = nativeDir.dir("prebuilt/$abi/lib")
val coreAbis = abis.filter { usePrebuilt == "ON" && prebuiltDir(it).file(coreLib).asFile.isFile }
val prebuiltAbis = coreAbis.filter { prebuiltDir(it).file(jniLib).asFile.isFile }

extensions.configure<LibraryExtension> {
    ndkVersion = providers.gradleProperty("zztNdkVersion").get()
    if (prebuiltAbis.isNotEmpty()) {
        val staged = layout.buildDirectory.dir("jniLibs").get().asFile
        val stageJniLibs = tasks.register<Sync>("stageJniLibs") {
            into(staged)
            for (abi in prebuiltAbis) {
                from(prebuiltDir(abi)) {
                    include(coreLib, jniLib)
                    into(abi)
                }
            }
        }
        sourceSets["main"].jniLibs.directories.add(staged.absolutePath)
        tasks.named("preBuild") { dependsOn(stageJniLibs) }
    }

    if (prebuiltAbis.size < abis.size) {
        externalNativeBuild.cmake {
            path = nativeDir.file("CMakeLists.txt").asFile
            version = "4.1.2"
        }
        defaultConfig.externalNativeBuild.cmake {
            if (prebuiltAbis.isNotEmpty()) abiFilters += abis - prebuiltAbis
            // Changing the imported ABI set must invalidate AGP's cached CMake model.
            val coreOnlyAbis = (coreAbis - prebuiltAbis).joinToString(";")
            arguments(
                "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                "-DZZT_USE_PREBUILT=$usePrebuilt",
                "-DZZT_PREBUILT_CORE_ABIS:STRING=$coreOnlyAbis"
            )
        }
        buildTypes.named("release") {
            externalNativeBuild.cmake.arguments("-DCMAKE_BUILD_TYPE=Release")
        }
    }
}
