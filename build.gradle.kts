// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
// The build of Lumen OS Live: one app, built with the tools of the Android SDK by build.sh and tested by test/run.sh.
//   ./gradlew assemble    the APK without a signature: build/LumenInstaller-unsigned.apk
//   ./gradlew check       the tests on this computer (test/run.sh)
//   ./gradlew mutants     breaks the code on purpose and asks whether the tests see it (test/mutate.py), hours
// Needs JDK 21 and an Android SDK with platforms;android-34 and build-tools;36.0.0 (ANDROID_HOME). An APK that installs
// is signed by build.sh with a key (README.md, For developers).
plugins { base }

val jdk: String = System.getProperty("java.home")
val unsigned = layout.buildDirectory.file("LumenInstaller-unsigned.apk")

val apk = tasks.register<Exec>("apk") {
    group = "build"
    description = "the APK without a signature: build/LumenInstaller-unsigned.apk"
    inputs.files("AndroidManifest.xml", "R_EXTRA_PACKAGES", "build.sh", "tools/build_apk.sh").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(fileTree("src"), fileTree("res"), fileTree("assets"), fileTree("contrib-off")).withPathSensitivity(PathSensitivity.RELATIVE)
    for (name in listOf("LI_CONTRIB", "LI_VERSION_CODE", "LI_VERSION_NAME")) inputs.property(name, providers.environmentVariable(name).orElse(""))
    outputs.file(unsigned)
    environment("JAVA_HOME", jdk)
    environment("LI_UNSIGNED", "1")
    commandLine("sh", "build.sh")
}
tasks.assemble { dependsOn(apk) }

val hostTest = tasks.register<Exec>("hostTest") {
    group = "verification"
    description = "the tests on this computer (test/run.sh)"
    dependsOn(apk)
    environment("JAVA_HOME", jdk)
    commandLine("sh", "test/run.sh", unsigned.get().asFile.path)
}
tasks.check { dependsOn(hostTest) }

tasks.register<Exec>("mutants") {
    group = "verification"
    description = "breaks the code on purpose and asks whether the tests see it (test/mutate.py, -Pjobs=4)"
    dependsOn(apk)
    environment("JAVA_HOME", jdk)
    commandLine("python3", "-B", "test/mutate.py", "-j", providers.gradleProperty("jobs").getOrElse("4"))
}
