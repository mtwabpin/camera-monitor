plugins { alias(libs.plugins.kotlin.jvm) }

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

dependencies {
    api(project(":ptp"))
    testImplementation(libs.junit)
}

// The simulated camera answers with the real camera's saved bytes: /a6600/extinfo.bin, props.bin, header.bin.
val savedAnswers = tasks.register<Sync>("savedAnswers") {
    from(rootProject.layout.projectDirectory.dir("docs/a6600")) { include("*.bin"); into("a6600") }
    into(layout.buildDirectory.dir("savedAnswers"))
}
sourceSets.main { resources.srcDir(savedAnswers) }
