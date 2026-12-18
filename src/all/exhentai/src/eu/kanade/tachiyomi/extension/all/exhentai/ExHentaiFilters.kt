package eu.kanade.tachiyomi.extension.all.exhentai

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList

internal fun buildExHentaiFilterList(): FilterList = FilterList(
    SortFilter(),
    CategoryGroup(),
    RatingFilter(),
    MinPagesFilter(),
    MaxPagesFilter(),
    AdvancedGroup(),
)

internal class SelectOption(
    val label: String,
    val value: String,
) {
    override fun toString(): String = label
}

internal class SortFilter :
    Filter.Select<SelectOption>(
        "Sort",
        arrayOf(
            SelectOption("Latest", "latest"),
            SelectOption("Popular", "popular"),
            SelectOption("Watched", "watched"),
        ),
    ) {
    val selectedValue: String
        get() = values[state].value
}

internal class CategoryFilter(
    name: String,
    val bitmask: Int,
) : Filter.CheckBox(name, true)

internal class CategoryGroup :
    Filter.Group<CategoryFilter>(
        "Categories",
        listOf(
            CategoryFilter("Doujinshi", 2),
            CategoryFilter("Manga", 4),
            CategoryFilter("Artist CG", 8),
            CategoryFilter("Game CG", 16),
            CategoryFilter("Western", 512),
            CategoryFilter("Non-H", 256),
            CategoryFilter("Image Set", 32),
            CategoryFilter("Cosplay", 64),
            CategoryFilter("Asian Porn", 128),
            CategoryFilter("Misc", 1),
        ),
    ) {
    fun disabledMask(): Int = state.filterNot { it.state }.sumOf { it.bitmask }
}

internal class RatingFilter :
    Filter.Select<SelectOption>(
        "Minimum Rating",
        arrayOf(
            SelectOption("Any Rating", "0"),
            SelectOption("2 Stars", "2"),
            SelectOption("3 Stars", "3"),
            SelectOption("4 Stars", "4"),
            SelectOption("5 Stars", "5"),
        ),
    ) {
    val selectedValue: String
        get() = values[state].value
}

internal class MinPagesFilter : Filter.Text("Minimum Pages")

internal class MaxPagesFilter : Filter.Text("Maximum Pages")

internal class AdvancedOption(
    name: String,
    val param: String,
) : Filter.CheckBox(name, false)

internal class AdvancedGroup :
    Filter.Group<AdvancedOption>(
        "Advanced Options",
        listOf(
            AdvancedOption("Browse Expunged Galleries", "f_sh"),
            AdvancedOption("Require Gallery Torrent", "f_sto"),
            AdvancedOption("Disable Language Filters", "f_sfl"),
            AdvancedOption("Disable Uploader Filters", "f_sfu"),
            AdvancedOption("Disable Tag Filters", "f_sft"),
        ),
    )
