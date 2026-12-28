plugins { alias(libs.plugins.kotlin.jvm) }

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

dependencies { testImplementation(libs.junit) }

// The camera's saved answers are the test data; they stay in docs/a6600.
tasks.test {
    val saved = rootProject.layout.projectDirectory.dir("docs/a6600")
    inputs.dir(saved)
    systemProperty("a6600", saved.asFile.path)
}
