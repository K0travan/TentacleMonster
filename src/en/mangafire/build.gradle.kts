import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "MangaFire"
    versionCode = 2
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://mangafire.to"
    }

    deeplink {
        path("/title/..*")
    }
}
