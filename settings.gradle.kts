rootProject.name = "agents-kmp"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    repositories {
        mavenCentral()
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        maven { url = uri("chat-kmp/gradle/local-repo") }
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
    versionCatalogs {
        create("libs") {
            from(files("chat-kmp/gradle/libs.versions.toml"))
            library("mcp-kotlin-sdk-server", "io.modelcontextprotocol:kotlin-sdk-server:0.14.0")
            library("slf4j-nop", "org.slf4j:slf4j-nop:2.0.17")
            library("onnxruntime", "com.microsoft.onnxruntime:onnxruntime:1.31.1")
        }
    }
}

// chat-kmp modules chat-agent needs, built from the submodule source.
listOf(
    "homebase-api",
    "homebase-chat",
    "homebase-common",
    "homebase-upload",
    "homebase-notifshared",
    "homebase-imageresize",
    "homebase-blake3",
    "image-editor-core",
    "image-editor-ui",
).forEach { name ->
    include(":$name")
    project(":$name").projectDir = file("chat-kmp/$name")
}

// homebase-api's build script reads :webApp's projectDir for its wasm test assets; an empty
// project there satisfies that without dragging in the whole app.
include(":webApp")
project(":webApp").projectDir = file("chat-kmp/webApp")
project(":webApp").buildFileName = "none.gradle.kts"

include(":chat-agent")
