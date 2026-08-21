package com.md.composeModes

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioDeviceInfo.TYPE_USB_HEADSET
import android.media.AudioManager
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.md.DbContants
import com.md.DefaultDeckToAddNewNotesToSharedPreference
import com.md.SpacedRepeaterActivity
import com.md.audio.AudioCompatibilityScanner
import com.md.modesetters.TtsSpeaker
import com.md.viewmodel.TopModeFlowProvider
import com.md.workers.BackupPasswordStore
import com.md.workers.IncrementalBackupManager
import com.md.workers.IncrementalBackupPreferences
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@ActivityScoped
class SettingsModeStateModel @Inject constructor() {
    val enableLookAhead = MutableStateFlow(false)
    val backupLocationName1 = MutableStateFlow<String?>(null)
    val backupLocationName2 = MutableStateFlow<String?>(null)
    val backupLocationName3 = MutableStateFlow<String?>(null)
    val backupLocationName4 = MutableStateFlow<String?>(null)

    val preferredMic = MutableStateFlow<AudioDeviceInfo?>(null)

    val speedUpPlayback = MutableStateFlow(false)

    val increaseLoudness = MutableStateFlow(false)

    /** Null when no scan has run; progress text while running; then the final report. */
    val audioScanReport = MutableStateFlow<String?>(null)
    val audioScanInProgress = MutableStateFlow(false)

    val encryptedBackupPasswordSet = MutableStateFlow(false)
    val encryptedBackupLocation1 = MutableStateFlow<String?>(null)
    val encryptedBackupLocation2 = MutableStateFlow<String?>(null)
    val encryptedBackupLocation3 = MutableStateFlow<String?>(null)
    val encryptedBackupLocation4 = MutableStateFlow<String?>(null)
    val encryptedBackupLocation5 = MutableStateFlow<String?>(null)
}

@ActivityScoped
class SettingsModeComposeManager @Inject constructor(
    @ActivityContext val context: Context,
    private val topModeFlowProvider: TopModeFlowProvider,
    private val stateModel: SettingsModeStateModel,
    private val workingModeSetter: dagger.Lazy<ComposeModeSetter> ,
    private val deckModeStateModel: DeckModeStateModel
) {
    val activity: SpacedRepeaterActivity by lazy {
        context as SpacedRepeaterActivity
    }

    init {
        activity.lifecycleScope.launch {
            topModeFlowProvider.modeModel.collect { mode ->
                if (mode == Mode.Settings) {
                    updateStateModel()
                }
            }
        }
    }

    fun updateStateModel() {
        val prefFile = context.getSharedPreferences(
            IncrementalBackupPreferences.BACKUP_LOCATION_FILE,
            Context.MODE_PRIVATE
        )
        stateModel.backupLocationName1.value =
            prefFile.getString(IncrementalBackupPreferences.BACKUP_LOCATION_KEY_1, null)
        stateModel.backupLocationName2.value =
            prefFile.getString(IncrementalBackupPreferences.BACKUP_LOCATION_KEY_2, null)
        stateModel.backupLocationName3.value =
            prefFile.getString(IncrementalBackupPreferences.BACKUP_LOCATION_KEY_3, null)
        stateModel.backupLocationName4.value =
            prefFile.getString(IncrementalBackupPreferences.BACKUP_LOCATION_KEY_4, null)

        stateModel.encryptedBackupLocation1.value =
            prefFile.getString(IncrementalBackupPreferences.ENCRYPTED_BACKUP_LOCATION_KEY, null)
        stateModel.encryptedBackupLocation2.value =
            prefFile.getString(IncrementalBackupPreferences.ENCRYPTED_BACKUP_LOCATION_KEY_2, null)
        stateModel.encryptedBackupLocation3.value =
            prefFile.getString(IncrementalBackupPreferences.ENCRYPTED_BACKUP_LOCATION_KEY_3, null)
        stateModel.encryptedBackupLocation4.value =
            prefFile.getString(IncrementalBackupPreferences.ENCRYPTED_BACKUP_LOCATION_KEY_4, null)
        stateModel.encryptedBackupLocation5.value =
            prefFile.getString(IncrementalBackupPreferences.ENCRYPTED_BACKUP_LOCATION_KEY_5, null)
        activity.lifecycleScope.launch(Dispatchers.IO) {
            // Keystore-backed prefs are slow to open the first time; keep it off the UI thread.
            stateModel.encryptedBackupPasswordSet.value = BackupPasswordStore.isPasswordSet(context)
        }
    }

    @Composable
    fun compose() {
        ShowUiForState()
    }

    @Composable
    fun SpaceBetweenSettings() {
        Spacer(modifier = Modifier.height(30.dp))
    }

    @Composable
    fun SpaceLabelAndValue() {
        Spacer(modifier = Modifier.height(2.dp))
    }

    @Composable
    private fun DefaultDeckPicker() {
        val currentDeckName = DefaultDeckToAddNewNotesToSharedPreference.getDeck(activity)?.name ?: "(no deck selected yet)"
        val currentDeckLabel = "Deck to add notes to: \'$currentDeckName\'"
        Text(
            text = currentDeckLabel,
        )
        SpaceLabelAndValue()
        Button(onClick = {
            deckModeStateModel.modeModel.value = DeckMode.ChooseDeckToAddNewItemsTo
            topModeFlowProvider.modeModel.value = Mode.DeckChooser
            workingModeSetter.get().switchMode(context = activity)
        }) {
            Text(
                text = "Choose a default deck to add notes to",
            )
        }
    }


    @Composable
    fun ShowUiForState() {
        Column(modifier = Modifier.verticalScroll(state = rememberScrollState())) {
            Text(text = "Settings", style = MaterialTheme.typography.headlineSmall)
            SpaceBetweenSettings()

            SectionHeading("Incremental backup locations")
            SpaceBetweenSettings()

            BackLocationForIndex(IncrementalBackupPreferences.location1) { stateModel.backupLocationName1 }
            BackLocationForIndex(IncrementalBackupPreferences.location2) { stateModel.backupLocationName2 }
            BackLocationForIndex(IncrementalBackupPreferences.location3) { stateModel.backupLocationName3 }
            BackLocationForIndex(IncrementalBackupPreferences.location4) { stateModel.backupLocationName4 }

            SpaceBetweenSettings()
            SectionHeading("Default deck")

            DefaultDeckPicker()


            SpaceBetweenSettings()

            SectionHeading("Activity lifetime settings")

            SpaceBetweenSettings()
            PlaybackSpeedSetting()

            SpaceBetweenSettings()
            PlaybackAudioIncreaseSetting()

            SpaceBetweenSettings()
            LookAheadSetting()

            SpaceBetweenSettings()
            MicrophoneSetting()

            SpaceBetweenSettings()
            SectionHeading("Encrypted backup")
            SpaceBetweenSettings()
            EncryptedBackupSetting()

            SpaceBetweenSettings()
            SectionHeading("Audio diagnostics")
            SpaceBetweenSettings()
            AudioCompatibilityScanSetting()
        }
    }

    @Composable
    private fun EncryptedBackupSetting() {
        val passwordSet = stateModel.encryptedBackupPasswordSet.collectAsState().value
        Text(
            text = if (passwordSet) {
                "Password is set. Encrypted backup and restore are available in the More menu."
            } else {
                "No password set. Set one to enable the encrypted backup and restore menu options."
            },
            style = MaterialTheme.typography.labelLarge
        )
        Text(
            text = "Remember this password! Encrypted backups cannot be restored without it, " +
                    "and you must re-enter it here after reinstalling before restoring.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SpaceLabelAndValue()

        var passwordInput by remember { mutableStateOf("") }
        var showPassword by remember { mutableStateOf(false) }
        androidx.compose.material3.OutlinedTextField(
            value = passwordInput,
            onValueChange = { passwordInput = it },
            label = { Text(if (passwordSet) "Change password" else "Set password") },
            singleLine = true,
            visualTransformation = if (showPassword) {
                androidx.compose.ui.text.input.VisualTransformation.None
            } else {
                androidx.compose.ui.text.input.PasswordVisualTransformation()
            },
            trailingIcon = {
                TextButton(onClick = { showPassword = !showPassword }) {
                    Text(if (showPassword) "Hide" else "Show")
                }
            },
            modifier = Modifier.fillMaxWidth()
        )
        SpaceLabelAndValue()
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Button(
                enabled = passwordInput.isNotBlank(),
                onClick = {
                    val newPassword = passwordInput
                    activity.lifecycleScope.launch(Dispatchers.IO) {
                        val saved = BackupPasswordStore.setPassword(context, newPassword)
                        stateModel.encryptedBackupPasswordSet.value = saved
                        TtsSpeaker.speak(if (saved) "Password saved" else "Password save failed")
                    }
                    passwordInput = ""
                }) {
                Text(text = "Save password")
            }
            if (passwordSet) {
                NTapButton(requiredTaps = 3, onNTap = {
                    activity.lifecycleScope.launch(Dispatchers.IO) {
                        BackupPasswordStore.clearPassword(context)
                        stateModel.encryptedBackupPasswordSet.value = false
                        TtsSpeaker.speak("Password cleared")
                    }
                }) {
                    Text(
                        text = "Triple Click to Clear password",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }

        SpaceBetweenSettings()

        // Show all 5 encrypted backup location slots.
        val encryptedLocationFlows = listOf(
            IncrementalBackupPreferences.encryptedLocation1 to stateModel.encryptedBackupLocation1,
            IncrementalBackupPreferences.encryptedLocation2 to stateModel.encryptedBackupLocation2,
            IncrementalBackupPreferences.encryptedLocation3 to stateModel.encryptedBackupLocation3,
            IncrementalBackupPreferences.encryptedLocation4 to stateModel.encryptedBackupLocation4,
            IncrementalBackupPreferences.encryptedLocation5 to stateModel.encryptedBackupLocation5,
        )
        for ((loc, flow) in encryptedLocationFlows) {
            EncryptedBackupLocationCard(loc, flow)
        }
    }

    @Composable
    private fun EncryptedBackupLocationCard(
        location: IncrementalBackupPreferences.EncryptedBackupLocation,
        locationFlow: MutableStateFlow<String?>
    ) {
        val locationValue = locationFlow.collectAsState().value
        androidx.compose.material3.ElevatedCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(text = location.labelForUi, style = MaterialTheme.typography.titleMedium)

                if (locationValue != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = IncrementalBackupPreferences.displayName(locationValue),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                } else {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "No location configured.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    androidx.compose.material3.FilledTonalButton(onClick = {
                        IncrementalBackupManager.openEncryptedBackupDir(activity, location.requestCode)
                    }) {
                        Text(
                            text = if (locationValue != null) "Change location" else "Choose location",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    if (locationValue != null) {
                        NTapButton(requiredTaps = 3, onNTap = {
                            val prefFile = context.getSharedPreferences(
                                IncrementalBackupPreferences.BACKUP_LOCATION_FILE,
                                Context.MODE_PRIVATE
                            )
                            prefFile.edit()
                                .remove(location.locationKey)
                                .apply()
                            updateStateModel()
                        }) {
                            Text(
                                text = "Triple Click to Clear",
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun AudioCompatibilityScanSetting() {
        Text(
            text = "Check recent recordings for playback compatibility (by codec)",
            style = MaterialTheme.typography.labelLarge
        )
        SpaceLabelAndValue()
        val scanInProgress = stateModel.audioScanInProgress.collectAsState().value
        Button(
            enabled = !scanInProgress,
            onClick = {
                stateModel.audioScanInProgress.value = true
                stateModel.audioScanReport.value = "Scanning..."
                activity.lifecycleScope.launch(Dispatchers.IO) {
                    val report = try {
                        AudioCompatibilityScanner.scan(
                            audioMemoRoot = File(DbContants.getAudioLocation()),
                            onProgress = { scanned, total ->
                                stateModel.audioScanReport.value = "Scanning $scanned of $total..."
                            }
                        ).summary()
                    } catch (e: Exception) {
                        "Scan failed: ${e.message}"
                    }
                    stateModel.audioScanReport.value = report
                    stateModel.audioScanInProgress.value = false
                    TtsSpeaker.speak("Audio scan done")
                }
            }) {
            Text(text = if (scanInProgress) "Scanning..." else "Scan recordings")
        }
        val report = stateModel.audioScanReport.collectAsState().value
        if (report != null) {
            SpaceLabelAndValue()
            Text(
                text = report,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }

    @Composable
    private fun SectionHeading(sectionText: String) {
        Text(
            text = sectionText,
            style = MaterialTheme.typography.titleLarge
        )
    }

    @Composable
    private fun LookAheadSetting() {
        val lookAhead = stateModel.enableLookAhead.collectAsState()
        Text(
            text = "Look ahead (not integrated yet)",
            style = MaterialTheme.typography.labelLarge
        )
        SpaceLabelAndValue()
        Switch(
            checked = lookAhead.value,
            onCheckedChange = {
                stateModel.enableLookAhead.value = it
            }
        )
    }

    @Composable
    private fun MicrophoneSetting() {
        val preferredMic = stateModel.preferredMic.collectAsState().value
        if (preferredMic == null) {
            Text(
                text = "Using DEFAULT mic",
                style = MaterialTheme.typography.labelLarge
            )
        } else if (preferredMic.type == TYPE_USB_HEADSET) {
            Text(
                text = "Using TYPE_USB_HEADSET mic",
                style = MaterialTheme.typography.labelLarge
            )
        }
        TextButton(onClick = {
            stateModel.preferredMic.value = null
        }) {
            Text(
                text = "Switch to DEFAULT mic",
                style = MaterialTheme.typography.labelLarge
            )
        }
        TextButton(onClick = {
            val audioManager =
                context.getSystemService(AppCompatActivity.AUDIO_SERVICE) as AudioManager
            val headset: AudioDeviceInfo? =
                audioManager.getDevices(
                    AudioManager.GET_DEVICES_INPUTS
                ).find { it.type == TYPE_USB_HEADSET }
            if (headset != null) {
                stateModel.preferredMic.value = headset
                TtsSpeaker.speak("Found TYPE_USB_HEADSET")
            } else {
                TtsSpeaker.speak("Fail")
            }
        }) {
            Text(
                text = "Switch to Mic TYPE_USB_HEADSET",
                style = MaterialTheme.typography.labelLarge
            )
        }
    }


    @Composable
    private fun PlaybackSpeedSetting() {
        Text(
            text = "Speed up playback",
            style = MaterialTheme.typography.labelLarge
        )
        SpaceLabelAndValue()
        val speedUpPlayback = stateModel.speedUpPlayback.collectAsState().value
        Switch(
            checked = speedUpPlayback,
            onCheckedChange = {
                stateModel.speedUpPlayback.value = it
            }
        )
    }

    @Composable
    private fun PlaybackAudioIncreaseSetting() {
        Text(
            text = "Increase audio loudness",
            style = MaterialTheme.typography.labelLarge
        )
        SpaceLabelAndValue()
        val speedUpPlayback = stateModel.increaseLoudness.collectAsState().value
        Switch(
            checked = speedUpPlayback,
            onCheckedChange = {
                stateModel.increaseLoudness.value = it
            }
        )
    }

    @Composable
    private fun BackLocationForIndex(
        location: IncrementalBackupPreferences.BackupLocation,
        flowWithPreferencesValue: () -> MutableStateFlow<String?>
    ) {
        val backupLocation = flowWithPreferencesValue().collectAsState().value

        androidx.compose.material3.ElevatedCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(text = location.labelForUi, style = MaterialTheme.typography.titleMedium)

                if (backupLocation != null) {
                    SpaceLabelAndValue()
                    Text(
                        text = IncrementalBackupPreferences.displayName(backupLocation),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    SpaceLabelAndValue()
                } else {
                    androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "No backup location configured yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    androidx.compose.material3.FilledTonalButton(onClick = {
                        IncrementalBackupManager.openBackupDir(
                            activity,
                            location.requestCode
                        )
                    }) {
                        Text(text = "Update backup location", style = MaterialTheme.typography.labelMedium)
                    }
                    if (backupLocation != null) {
                        NTapButton(requiredTaps = 3, onNTap = {
                            val prefFile = context.getSharedPreferences(
                                IncrementalBackupPreferences.BACKUP_LOCATION_FILE,
                                Context.MODE_PRIVATE
                            )
                            prefFile.edit()
                                .remove(IncrementalBackupPreferences.requestCodeToKey[location.requestCode])
                                .apply()
                            updateStateModel()
                        }) {
                            Text(text = "Triple Click to Clear", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}