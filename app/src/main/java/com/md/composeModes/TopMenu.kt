package com.md.composeModes

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.md.DbNoteEditor
import com.md.FocusedQueueStateModel
import com.md.RestoreFromIncrementalDirectoryManager
import com.md.modesetters.TtsSpeaker
import com.md.viewmodel.TopModeFlowProvider
import com.md.workers.AiSuggestionEvents
import com.md.workers.BackupPasswordStore
import com.md.workers.IncrementalBackupManager
import com.md.workers.IncrementalBackupPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun TopMenu(
    onPracticeMode: () -> Unit,
    onDeckChooseMode: () -> Unit,
    topModeFlowProvider: TopModeFlowProvider,
    focusedQueueStateModel: FocusedQueueStateModel,
    ) {
    val mode = topModeFlowProvider.modeModel.collectAsState()
    var showMenu by remember { mutableStateOf(false) }
    val dbVersion by AiSuggestionEvents.dbChangedVersion.collectAsState()
    var markedAiCount by remember { mutableStateOf(0) }
    var pendingAiCount by remember { mutableStateOf(0) }

    LaunchedEffect(dbVersion, mode.value) {
        val counts = withContext(Dispatchers.IO) {
            val editor = DbNoteEditor.instance
            (editor?.getMarkedForReviewCount() ?: 0) to (editor?.getPendingAiReviewCount() ?: 0)
        }
        markedAiCount = counts.first
        pendingAiCount = counts.second
    }
    val totalAiBadgeCount = markedAiCount + pendingAiCount

    data class NavItem(
        val mode: Mode?,
        val label: String,
        val icon: ImageVector,
        val onClick: () -> Unit,
    )

    val navItems = listOf(
        NavItem(Mode.NewNote, "Create", Icons.Default.Add) {
            topModeFlowProvider.modeModel.value = Mode.NewNote
        },
        NavItem(Mode.Practice, "Practice", Icons.Outlined.School) {
            onPracticeMode()
        },
        NavItem(Mode.DeckChooser, "Decks", Icons.Outlined.LibraryBooks) {
            onDeckChooseMode()
        },
        NavItem(Mode.Search, "Search", Icons.Outlined.Search) {
            topModeFlowProvider.modeModel.value = Mode.Search
        },
    )

    val activity = LocalContext.current as Activity

    Column {
        NavigationBar(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            for (item in navItems) {
                NavigationBarItem(
                    selected = item.mode == mode.value,
                    onClick = item.onClick,
                    icon = {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = item.label,
                        )
                    },
                    label = { Text(item.label) },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        selectedTextColor = MaterialTheme.colorScheme.primary,
                        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                )
            }
            // More / overflow item
            NavigationBarItem(
                selected = mode.value == Mode.AiNoteReview || mode.value == Mode.RecentlyPostponed || mode.value == Mode.Settings,
                onClick = { showMenu = !showMenu },
                icon = {
                    @OptIn(ExperimentalMaterial3Api::class)
                    BadgedBox(
                        badge = {
                            if (totalAiBadgeCount > 0) {
                                Badge { Text(totalAiBadgeCount.toString()) }
                            }
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreHoriz,
                            contentDescription = "More",
                        )
                    }
                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = {
                                val suffix = buildList {
                                    if (markedAiCount > 0) add("$markedAiCount marked")
                                    if (pendingAiCount > 0) add("$pendingAiCount pending")
                                }.joinToString(", ")
                                Text(if (suffix.isNotEmpty()) "AI Notes ($suffix)" else "AI Notes")
                            },
                            onClick = {
                                topModeFlowProvider.modeModel.value = Mode.AiNoteReview
                                showMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Recently Postponed") },
                            onClick = {
                                topModeFlowProvider.modeModel.value = Mode.RecentlyPostponed
                                showMenu = false
                            }
                        )
                        DropdownMenuItem({ Text("Backup") }, onClick = {
                            topModeFlowProvider.modeModel.value = Mode.Backup
                            showMenu = false
                        })
                        DropdownMenuItem({ Text("Settings") }, onClick = {
                            topModeFlowProvider.modeModel.value = Mode.Settings
                            showMenu = false
                        })
                        DropdownMenuItem({ Text("Manual Transcription Logger") }, onClick = {
                            topModeFlowProvider.modeModel.value = Mode.ManualTranscription
                            showMenu = false
                        })
                        DropdownMenuItem({ Text("Transcription Stats") }, onClick = {
                            topModeFlowProvider.modeModel.value = Mode.TranscriptionStats
                            showMenu = false
                        })
                        DropdownMenuItem({ Text("Download High-Fidelity STT Model") }, onClick = {
                            topModeFlowProvider.modeModel.value = Mode.HighFidelityModel
                            showMenu = false
                        })
                        DropdownMenuItem({ Text("Restore from incremental directory") }, onClick = {
                            RestoreFromIncrementalDirectoryManager.openZipFileDocument(activity)
                            showMenu = false
                        })
                        DropdownMenuItem({ Text("Encrypted backup") }, onClick = {
                            showMenu = false
                            if (!BackupPasswordStore.isPasswordSet(activity)) {
                                TtsSpeaker.error(
                                    "Set an encrypted backup password in settings first")
                            } else if (IncrementalBackupPreferences
                                    .getEncryptedBackupLocationsFromPrefs(activity).isEmpty()) {
                                // No encrypted locations configured at all — open the picker
                                // for the first slot. Persisting kicks off the backup from
                                // onActivityResult.
                                IncrementalBackupManager.openEncryptedBackupDir(
                                    activity, startBackupAfterPick = true)
                            } else {
                                topModeFlowProvider.modeModel.value = Mode.EncryptedBackup
                            }
                        })
                        DropdownMenuItem({ Text("Restore encrypted") }, onClick = {
                            showMenu = false
                            if (!BackupPasswordStore.isPasswordSet(activity)) {
                                TtsSpeaker.error(
                                    "Set the encrypted backup password in settings first")
                            } else {
                                RestoreFromIncrementalDirectoryManager
                                    .openEncryptedZipDirectory(activity)
                            }
                        })
                    }
                },
                label = { Text("More") },
                colors = NavigationBarItemDefaults.colors(
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            )
        }

        // Deck name below nav
        val deck = focusedQueueStateModel.deck.collectAsState().value
        if (deck != null) {
            Text(
                text = "Deck: " + deck.name,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }
    }
}