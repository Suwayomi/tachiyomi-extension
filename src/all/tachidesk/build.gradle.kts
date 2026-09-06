import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
    alias(suwa.plugins.apollo)
}

keiyoushi {
    name = "Suwayomi"
    versionCode = 29
    contentWarning = ContentWarning.SAFE
    libVersion = "1.6"

    source {
        name = "Suwayomi"
        lang = "all"
        baseUrl = "https://127.0.0.1:4567"
        id = 3100117499901280806L
    }
}

apollo {
    service("service") {
        packageName.set("eu.kanade.tachiyomi.extension.all.tachidesk.apollo")
        srcDir("graphql")
        mapScalar("LongString", "kotlin.Long", "eu.kanade.tachiyomi.extension.all.tachidesk.LongStringScalar")

        introspection {
            endpointUrl.set("http://localhost:4567/api/graphql")
            schemaFile.set(file("graphql/schema.graphqls"))
        }
    }
}

dependencies {
    implementation(suwa.apollo.runtime) {
        exclude(group = "com.squareup.okhttp3")
        exclude(group = "com.squareup.okio")
        exclude(group = "org.jetbrains.kotlin")
        exclude(group = "org.jetbrains.kotlinx")
    }
}

// configurations.configureEach {
//    resolutionStrategy.eachDependency { DependencyResolveDetails details ->
//        if (details.requested.group == 'com.squareup.okhttp3' && details.requested.name == 'okhttp' && details.requested.version == '4.9.3') {
//            details.useVersion libs.okhttp.get().version
//        }
//    }
// }
