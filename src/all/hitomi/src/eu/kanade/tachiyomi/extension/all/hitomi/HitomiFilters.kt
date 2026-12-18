package eu.kanade.tachiyomi.extension.all.hitomi

import eu.kanade.tachiyomi.source.model.Filter

internal class SortFilter :
    Filter.Select<String>(
        "Order By",
        SORT_MODES.map { it.first }.toTypedArray(),
    ) {
    val selected: HitomiNozomi.SortMode
        get() = SORT_MODES[state].second

    companion object {
        private val SORT_MODES = listOf(
            "Date Added" to HitomiNozomi.SortMode.DATE_ADDED,
            "Popular: Today" to HitomiNozomi.SortMode.POPULAR_TODAY,
            "Popular: Week" to HitomiNozomi.SortMode.POPULAR_WEEK,
            "Popular: Month" to HitomiNozomi.SortMode.POPULAR_MONTH,
            "Popular: Year" to HitomiNozomi.SortMode.POPULAR_YEAR,
            "Date Published" to HitomiNozomi.SortMode.DATE_PUBLISHED,
            "Random" to HitomiNozomi.SortMode.RANDOM,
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
            "Korean" to "korean",
            "Spanish" to "spanish",
            "Indonesian" to "indonesian",
            "Russian" to "russian",
            "French" to "french",
            "German" to "german",
            "Portuguese" to "portuguese",
            "Italian" to "italian",
            "Thai" to "thai",
            "Vietnamese" to "vietnamese",
            "Arabic" to "arabic",
            "Polish" to "polish",
            "Turkish" to "turkish",
            "Dutch" to "dutch",
            "Czech" to "czech",
            "Ukrainian" to "ukrainian",
        )
    }
}

internal class TypeFilter :
    Filter.Select<String>(
        "Type",
        TYPES.map { it.first }.toTypedArray(),
    ) {
    val selected: String
        get() = TYPES[state].second

    companion object {
        private val TYPES = listOf(
            "All" to "all",
            "Doujinshi" to "doujinshi",
            "Manga" to "manga",
            "Artist CG" to "artistcg",
            "Game CG" to "gamecg",
            "Image Set" to "imageset",
        )
    }
}

internal class TagsFilter : Filter.Text("Tags (e.g. female:sole_female -male:yaoi artist:...)")
