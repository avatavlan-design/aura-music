package org.anmon.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.anmon.data.ListeningStatsSnapshot
import org.anmon.data.MusicRepository
import org.anmon.model.Track

/** Filterable leaderboard tabs shown on [StatsScreen]. */
enum class StatsCategory(
    val label: String,
    val icon: ImageVector,
    val tag: String
) {
    SONGS("Songs", Icons.Default.MusicNote, "stats_category_songs"),
    ARTISTS("Artists", Icons.Default.Person, "stats_category_artists"),
    ALBUMS("Albums", Icons.Default.Album, "stats_category_albums"),
    GENRES("Genres", Icons.Default.Category, "stats_category_genres")
}

/**
 * Listening statistics dashboard displaying live/lifetime listening time, #1 spotlights,
 * genre spectrum breakdown, and interactive leaderboards across songs, artists, albums,
 * and genres. Sub-sections live in [StatsOverviewCards] and [StatsLeaderboardSection].
 */
@Composable
fun StatsScreen(
    stats: ListeningStatsSnapshot,
    allTracks: List<Track>,
    onPlayTrackContext: (Track, List<Track>, Int) -> Unit,
    onResetStats: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedCategory by remember { mutableStateOf(StatsCategory.SONGS) }
    var showResetConfirm by remember { mutableStateOf(false) }

    val trackById = remember(allTracks) {
        allTracks.associateBy { it.id }
    }

    val activeEntries = when (selectedCategory) {
        StatsCategory.SONGS -> stats.songs
        StatsCategory.ARTISTS -> stats.artists
        StatsCategory.ALBUMS -> stats.albums
        StatsCategory.GENRES -> stats.genres
    }

    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondary
    val tertiaryColor = MaterialTheme.colorScheme.tertiary

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("stats_screen_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Live Listening Time Hero Card
        item {
            ListeningTimeHeroCard(
                stats = stats,
                onRequestReset = { showResetConfirm = true }
            )
        }

        // 2. Top #1 Spotlights across Songs, Artists, Albums, and Genres
        item {
            TopSpotlightsGrid(
                stats = stats,
                onSelectCategory = { selectedCategory = it }
            )
        }

        // 3. Genre Sonic Spectrum Breakdown Bar
        if (stats.genres.isNotEmpty()) {
            item {
                GenreSpectrumCard(
                    genres = stats.genres.take(5),
                    palette = listOf(
                        primaryColor,
                        secondaryColor,
                        tertiaryColor,
                        primaryColor.copy(alpha = 0.65f),
                        secondaryColor.copy(alpha = 0.65f)
                    )
                )
            }
        }

        // 4. Category Selector Chips
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Listening Breakdown",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${activeEntries.size} tracked",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatsCategory.entries.forEach { category ->
                        val isSelected = selectedCategory == category
                        val count = when (category) {
                            StatsCategory.SONGS -> stats.songs.size
                            StatsCategory.ARTISTS -> stats.artists.size
                            StatsCategory.ALBUMS -> stats.albums.size
                            StatsCategory.GENRES -> stats.genres.size
                        }
                        FilterChip(
                            selected = isSelected,
                            onClick = { selectedCategory = category },
                            label = {
                                Text(
                                    text = "${category.label} ($count)",
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = category.icon,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                selectedLeadingIconColor = MaterialTheme.colorScheme.primary
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.testTag(category.tag)
                        )
                    }
                }
            }
        }

        // 5. Ranked Leaderboard Entries or Empty State
        if (activeEntries.isEmpty()) {
            item { EmptyStatsPlaceholder(category = selectedCategory) }
        } else {
            val maxPlays = activeEntries.maxOfOrNull { it.playCount }?.coerceAtLeast(1) ?: 1
            val maxTimeMs = activeEntries.maxOfOrNull { it.listeningTimeMs }?.coerceAtLeast(1L) ?: 1L

            itemsIndexed(activeEntries, key = { _, entry -> "${selectedCategory.name}_${entry.key}" }) { index, entry ->
                val sampleTrack = entry.trackId?.let { trackById[it] }
                StatLeaderboardItemCard(
                    rank = index + 1,
                    entry = entry,
                    category = selectedCategory,
                    sampleTrack = sampleTrack,
                    maxPlays = maxPlays,
                    maxTimeMs = maxTimeMs,
                    onClick = {
                        when (selectedCategory) {
                            StatsCategory.SONGS -> {
                                val target = sampleTrack ?: allTracks.find {
                                    it.title.equals(entry.title, ignoreCase = true)
                                }
                                if (target != null) {
                                    val idx = allTracks.indexOfFirst { it.id == target.id }.coerceAtLeast(0)
                                    onPlayTrackContext(target, allTracks, idx)
                                }
                            }
                            StatsCategory.ARTISTS -> {
                                val artistTracks = allTracks.filter {
                                    it.artist.equals(entry.title, ignoreCase = true)
                                }
                                if (artistTracks.isNotEmpty()) {
                                    onPlayTrackContext(artistTracks.first(), artistTracks, 0)
                                }
                            }
                            StatsCategory.ALBUMS -> {
                                val albumTracks = MusicRepository.sortAlbumTracks(
                                    allTracks.filter { it.album.equals(entry.title, ignoreCase = true) }
                                )
                                if (albumTracks.isNotEmpty()) {
                                    onPlayTrackContext(albumTracks.first(), albumTracks, 0)
                                }
                            }
                            StatsCategory.GENRES -> {
                                val genreTracks = allTracks.filter {
                                    it.genre.equals(entry.title, ignoreCase = true)
                                }
                                if (genreTracks.isNotEmpty()) {
                                    onPlayTrackContext(genreTracks.first(), genreTracks, 0)
                                }
                            }
                        }
                    }
                )
            }
        }

        item { Spacer(modifier = Modifier.height(16.dp)) }
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            icon = {
                Icon(
                    imageVector = Icons.Default.DeleteSweep,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text(text = "Reset Listening Stats?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = "This will clear all recorded play counts and listening time for songs, artists, albums, and genres.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetConfirm = false
                        onResetStats()
                    },
                    modifier = Modifier.testTag("confirm_reset_stats_button")
                ) {
                    Text(
                        text = "Reset",
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) { Text("Cancel") }
            }
        )
    }
}
