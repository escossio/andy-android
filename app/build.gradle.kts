plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

val attentionRouterBaseUrl = providers.gradleProperty("attentionRouterBaseUrl").orElse("").get()
val googleWebClientId = providers.gradleProperty("googleWebClientId").orElse("").get()
val labBaseUrl = providers.gradleProperty("labAttentionRouterBaseUrl").orElse("").get()
val labScopeRef = providers.gradleProperty("labMemoryScopeRef").orElse("").get()
val memoryScopeRef = providers.gradleProperty("memoryScopeRef").orElse("").get()
val labGoogleWebClientId = providers.gradleProperty("labGoogleWebClientId").orElse("").get()
fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""
val githubRunNumber = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toIntOrNull()
val githubVersionCode = githubRunNumber?.let { 1000 + it }
val andyVersionCode = providers.gradleProperty("andyVersionCode").orNull?.toIntOrNull()
    ?: githubVersionCode
    ?: 2
val andyVersionName = providers.gradleProperty("andyVersionName").orNull
    ?: githubVersionCode?.let { "0.2.0-beta.$it" }
    ?: "0.2.0-human-identity"

android {
    namespace = "io.github.escossio.andy"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "io.github.escossio.andy"
        minSdk = 28
        targetSdk = 36
        versionCode = andyVersionCode
        versionName = andyVersionName
        buildConfigField("String", "ATTENTION_ROUTER_BASE_URL", "\"$attentionRouterBaseUrl\"")
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"$googleWebClientId\"")
        buildConfigField("boolean", "MEMORY_LAB", "false")
        buildConfigField("String", "MEMORY_SCOPE_REF", quoted(memoryScopeRef))
        buildConfigField("String", "NON_LAB_BASE_URL", quoted(attentionRouterBaseUrl))
    }

    buildTypes {
        create("lab") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".lab"
            versionNameSuffix = "-lab"
            matchingFallbacks += listOf("debug")
            buildConfigField("boolean", "MEMORY_LAB", "true")
            buildConfigField("String", "ATTENTION_ROUTER_BASE_URL", quoted(labBaseUrl))
            buildConfigField("String", "MEMORY_SCOPE_REF", quoted(labScopeRef))
            buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", quoted(labGoogleWebClientId))
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Custom build types need an explicit host-test component with AGP 9.
androidComponents {
    beforeVariants(selector().withBuildType("lab")) { variant ->
        variant.hostTests.getValue(com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE).enable = true
    }
}

dependencies {
    implementation(project(":core:device-identity"))
    implementation(project(":data:device-identity"))
    implementation(project(":data:client-session"))
    implementation(project(":data:location"))
    implementation(project(":features:onboarding"))
    implementation(project(":features:approvals"))
    implementation(project(":features:command"))
    implementation(project(":sdk:client-api"))
    implementation(project(":integrations:google-identity"))
    implementation(project(":integrations:google-authorization"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation)

    testImplementation(libs.junit)
}

