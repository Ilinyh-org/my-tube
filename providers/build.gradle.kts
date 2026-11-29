// my-tube providers: cloud storage provider implementations (AGENTS.md §3.1).
// Phase 2 start — WebDAV per spec §5.1-5.3 over the shared Ktor HTTP stack.
// Providers are content-agnostic: encryption is applied by callers (:crypto),
// so nothing here knows about keys or plaintext.

plugins {
    alias(libs.plugins.kotlinMultiplatform)
}

kotlin {
    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation(project(":core"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.http)
        }
        jvmMain.dependencies {
            implementation(libs.ktor.client.cio)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
