package com.xcloudtv.ui

import com.xcloudtv.api.CloudTitle
import org.junit.Assert.assertEquals
import org.junit.Test

class TitleLibraryFilterTest {
    private val sample = listOf(
        CloudTitle("T1", "P1", "Halo Infinite", isRecent = false),
        CloudTitle("T2", "P2", "Battlefield 6", isRecent = true),
        CloudTitle("T3", "P3", "Forza Horizon 5", isRecent = false),
        CloudTitle("T4", "P4", "Apex Legends", isRecent = false),
    )

    @Test
    fun sortsFavoritesThenRecentThenAlphabetical() {
        val result = TitleLibraryFilter.filterAndSort(
            titles = sample,
            favoriteProductIds = setOf("P3"),
            mode = LibraryFilterMode.ALL,
            query = "",
        )
        assertEquals(listOf("P3", "P2", "P4", "P1"), result.map { it.productId })
    }

    @Test
    fun filtersByModeAndCaseInsensitiveQuery() {
        val favOnly = TitleLibraryFilter.filterAndSort(
            titles = sample,
            favoriteProductIds = setOf("P3", "P1"),
            mode = LibraryFilterMode.FAVORITES,
            query = "forza",
        )
        assertEquals(listOf("P3"), favOnly.map { it.productId })

        val recentOnly = TitleLibraryFilter.filterAndSort(
            titles = sample,
            favoriteProductIds = emptySet(),
            mode = LibraryFilterMode.RECENT,
            query = "",
        )
        assertEquals(listOf("P2"), recentOnly.map { it.productId })
    }
}
