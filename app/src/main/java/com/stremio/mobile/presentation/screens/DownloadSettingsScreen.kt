package com.stremio.mobile.presentation.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stremio.mobile.core.theme.AccentPurple
import com.stremio.mobile.core.theme.MutedText
import com.stremio.mobile.data.model.DownloadTriggerMode
import com.stremio.mobile.data.model.StorageStats
import com.stremio.mobile.data.model.formatBytesHuman

@Composable
fun DownloadSettingsScreen(
    wifiOnly: Boolean,
    triggerMode: DownloadTriggerMode,
    preferredDownloadQuality: String,
    smartAutoDeleteWatched: Boolean,
    smartDownloadNextEpisode: Boolean,
    storageStats: StorageStats,
    onSetWifiOnly: (Boolean) -> Unit,
    onSetTriggerMode: (DownloadTriggerMode) -> Unit,
    onSetPreferredDownloadQuality: (String) -> Unit,
    onSetSmartAutoDeleteWatched: (Boolean) -> Unit,
    onSetSmartDownloadNextEpisode: (Boolean) -> Unit,
    onClearAllDownloads: () -> Unit,
    onBack: () -> Unit,
) {
    var showClearConfirm by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SettingsHeader(title = "Downloads & Offline", onBack = onBack)

        Text(
            text = "QUALITY & STREAM SELECTION",
            color = MutedText,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 4.dp, top = 8.dp),
        )

        SettingsDropdownRow(
            title = "Download Button Behavior",
            selectedValue = triggerMode,
            options = listOf(
                DownloadTriggerMode.QUICK_DOWNLOAD to "Quick Download",
                DownloadTriggerMode.ASK_EVERY_TIME to "Ask Every Time",
            ),
            onSelect = onSetTriggerMode,
            description = "Quick Download prompts once to choose your preferred torrent family, then uses it automatically",
        )

        SettingsDropdownRow(
            title = "Preferred Download Quality",
            selectedValue = preferredDownloadQuality,
            options = listOf(
                "2160p" to "4K (2160p)",
                "1080p" to "1080p (Full HD)",
                "720p" to "720p (HD)",
                "480p" to "480p (SD)",
            ),
            onSelect = onSetPreferredDownloadQuality,
            description = "Target video resolution for Quick Downloads and batch season downloads",
        )

        Text(
            text = "NETWORK & SMART DOWNLOADS",
            color = MutedText,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 4.dp, top = 8.dp),
        )

        SettingsToggleRow(
            title = "Download on Wi-Fi Only",
            checked = wifiOnly,
            onCheckedChange = onSetWifiOnly,
            description = "Pause offline downloads automatically when on mobile data",
        )

        SettingsToggleRow(
            title = "Smart Auto-Delete Watched",
            checked = smartAutoDeleteWatched,
            onCheckedChange = onSetSmartAutoDeleteWatched,
            description = "Automatically remove downloaded episodes 24 hours after you finish watching them",
        )

        SettingsToggleRow(
            title = "Auto-Download Next Episode",
            checked = smartDownloadNextEpisode,
            onCheckedChange = onSetSmartDownloadNextEpisode,
            description = "When an offline episode finishes and internet is available, queue the next episode",
        )

        Text(
            text = "STORAGE MANAGEMENT",
            color = MutedText,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 4.dp, top = 8.dp),
        )

        SettingsClickRow(
            title = "Delete All Offline Downloads",
            onClick = { showClearConfirm = true },
            description = "Currently using ${formatBytesHuman(storageStats.usedByDownloadsBytes)} (${formatBytesHuman(storageStats.freeSpaceBytes)} free) • ${storageStats.storagePath}",
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = {
                Text(
                    text = "Delete All Downloads?",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Text(
                    text = "This will permanently remove all downloaded movies, episodes, and cached subtitles (${formatBytesHuman(storageStats.usedByDownloadsBytes)}) from your device.",
                    color = MutedText,
                    fontSize = 14.sp,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onClearAllDownloads()
                    }
                ) {
                    Text(text = "Delete All", color = Color(0xFFFF5252), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text(text = "Cancel", color = MutedText)
                }
            },
            containerColor = Color(0xFF2A2935),
            shape = RoundedCornerShape(20.dp),
        )
    }
}

