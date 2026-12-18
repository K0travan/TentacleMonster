import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Hitomi"
    versionCode = 1
    contentWarning = ContentWarning.NSFW

    source {
        lang = "all"
        baseUrl = "https://hitomi.la"
    }

    deeplink {
        path("/galleries/..*")
        path("/manga/..*")
        path("/doujinshi/..*")
        path("/cg/..*")
        path("/gamecg/..*")
        path("/imageset/..*")
        path("/reader/..*")
    }
}
