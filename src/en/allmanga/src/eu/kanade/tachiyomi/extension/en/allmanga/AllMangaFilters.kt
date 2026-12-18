package eu.kanade.tachiyomi.extension.en.allmanga

import eu.kanade.tachiyomi.source.model.Filter

internal class SortFilter :
    Filter.Select<String>(
        "Sort By",
        SORT_OPTIONS.map { it.first }.toTypedArray(),
        default = 0,
    ) {
    val selected: String?
        get() = SORT_OPTIONS[state].second

    companion object {
        private val SORT_OPTIONS = listOf(
            "Top" to "Top",
            "Latest Update" to null,
            "Popular" to "Popular",
            "Release Year" to "Release_Year",
            "Name (A-Z)" to "Name_ASC",
            "Name (Z-A)" to "Name_DESC",
        )
    }
}

internal class CountryOriginFilter :
    Filter.Select<String>(
        "Country of Origin",
        COUNTRIES.map { it.first }.toTypedArray(),
        default = 0,
    ) {
    val selected: String
        get() = COUNTRIES[state].second

    companion object {
        private val COUNTRIES = listOf(
            "All" to "ALL",
            "Japan" to "JP",
            "Korea" to "KR",
            "China" to "CN",
            "Other" to "OTHER",
        )
    }
}

internal class TranslationFilter :
    Filter.Select<String>(
        "Translation",
        listOf("Sub (English)", "Raw").toTypedArray(),
        default = 0,
    ) {
    val selected: String
        get() = if (state == 1) "raw" else "sub"
}

internal class YearFilter : Filter.Text("Release Year")

internal class GenreOption(name: String) : Filter.TriState(name)

internal class GenreFilter :
    Filter.Group<GenreOption>(
        "Genres",
        MANGA_GENRES.map { GenreOption(it) },
    ) {
    val included: List<String>
        get() = state.filter { it.isIncluded() }.map { it.name }

    val excluded: List<String>
        get() = state.filter { it.isExcluded() }.map { it.name }

    companion object {
        private val MANGA_GENRES = listOf(
            "4 Koma",
            "Action",
            "Adult",
            "Adventure",
            "Cars",
            "Comedy",
            "Cooking",
            "Crossdressing",
            "Dementia",
            "Demons",
            "Doujinshi",
            "Drama",
            "Ecchi",
            "Fantasy",
            "Game",
            "Gender Bender",
            "Gyaru",
            "Harem",
            "Historical",
            "Horror",
            "Isekai",
            "Josei",
            "Kids",
            "Loli",
            "Magic",
            "Manhua",
            "Manhwa",
            "Martial Arts",
            "Mature",
            "Mecha",
            "Medical",
            "Military",
            "Monster Girls",
            "Music",
            "Mystery",
            "One Shot",
            "Parody",
            "Police",
            "Post Apocalyptic",
            "Psychological",
            "Reincarnation",
            "Reverse Harem",
            "Romance",
            "Samurai",
            "School",
            "Sci-Fi",
            "Seinen",
            "Shota",
            "Shoujo",
            "Shoujo Ai",
            "Shounen",
            "Shounen Ai",
            "Slice of Life",
            "Smut",
            "Space",
            "Sports",
            "Super Power",
            "Supernatural",
            "Suspense",
            "Thriller",
            "Tragedy",
            "Unknown",
            "Vampire",
            "Webtoons",
            "Yaoi",
            "Youkai",
            "Yuri",
            "Zombies",
        )
    }
}
