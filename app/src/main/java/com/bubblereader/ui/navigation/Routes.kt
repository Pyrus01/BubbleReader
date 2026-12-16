package com.bubblereader.ui.navigation

object Routes {
    const val LIBRARY = "library"
    const val READER = "reader/{comicId}"

    fun reader(comicId: Long): String = "reader/$comicId"
}
