package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow

enum class PersonalRouteSort(val label: String) {
    RECENTLY_UPDATED("最近修改"), RECENTLY_IMPORTED("最近导入"), NAME("名称升序"),
}

/** The repository supplies updatedAtMs DESC,id; stable alternatives keep that order for ties. */
internal fun sortPersonalRoutes(rows: List<PersonalRouteRow>, sort: PersonalRouteSort): List<PersonalRouteRow> =
    when (sort) {
        PersonalRouteSort.RECENTLY_UPDATED -> rows
        PersonalRouteSort.RECENTLY_IMPORTED -> rows.sortedByDescending { it.createdAtMs }
        PersonalRouteSort.NAME -> rows.sortedWith { a, b -> a.title.compareTo(b.title, ignoreCase = true) }
    }
