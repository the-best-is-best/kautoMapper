plugins {
    alias(libs.plugins.kotlinMultiplatform)
}

kotlin {
    jvm()
    mingwX64()
    linuxX64()
    linuxArm64()
    macosArm64()
    jvmToolchain(21)
    sourceSets.commonTest.dependencies { implementation(kotlin("test")) }
}
