plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.maven.publish)
}

description = "Unofficial Kotlin client for the ComfyUI server API: queue workflows, follow progress over the websocket, fetch outputs and upload images. OkHttp and coroutines."

dependencies {
    api(libs.okhttp)
    api(libs.coroutines.core)
    api(libs.serialization.json)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit5.jupiter)
    testImplementation(libs.mockwebserver)
    testRuntimeOnly(libs.junit5.launcher)
}

tasks.test {
    useJUnitPlatform()
    // The integration test only runs when COMFYUI_URL points at a live server.
    environment("COMFYUI_URL", System.getenv("COMFYUI_URL") ?: "")
}
