package eu.kanade.tachiyomi.extension.all.nhentai

import eu.kanade.tachiyomi.source.model.Filter

internal class SortFilter :
    Filter.Select<String>(
        "Sort By",
        SORT_OPTIONS.map { it.first }.toTypedArray(),
    ) {
    val selected: String
        get() = SORT_OPTIONS[state].second

    companion object {
        private val SORT_OPTIONS = listOf(
            "Date Added" to "date",
            "Popular: Today" to "popular-today",
            "Popular: Week" to "popular-week",
            "Popular: Month" to "popular-month",
            "Popular: All Time" to "popular",
        )
    }
}

internal class LanguageFilter(defaultLabel: String) :
    Filter.Select<String>(
        "Language",
        (listOf(defaultLabel to null) + LANGUAGES).map { it.first }.toTypedArray(),
    ) {
    val selected: String?
        get() = if (state == 0) null else LANGUAGES[state - 1].second

    companion object {
        val LANGUAGES = listOf(
            "All Languages" to "all",
            "English" to "english",
            "Japanese" to "japanese",
            "Chinese" to "chinese",
        )
    }
}

internal class CategoryFilter :
    Filter.Select<String>(
        "Category",
        CATEGORIES.map { it.first }.toTypedArray(),
    ) {
    val selected: String?
        get() = CATEGORIES[state].second

    companion object {
        private val CATEGORIES = listOf(
            "All" to null,
            "Doujinshi" to "doujinshi",
            "Manga" to "manga",
            "Artist CG" to "artistcg",
            "Game CG" to "gamecg",
            "Image Set" to "imageset",
            "Western" to "western",
            "Non-H" to "non-h",
            "Misc" to "misc",
        )
    }
}

internal class TagsFilter : Filter.Text("Tags (comma-separated, prefix - to exclude)")

internal class PagesFilter : Filter.Text("Pages (e.g. >20 or <=50)")

internal class FavoritesFilter : Filter.Text("Minimum Favorites")
