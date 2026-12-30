package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogOption
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.features.details.components.DownloadPreferenceEditor
import com.nuvio.app.features.downloads.*
import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import androidx.compose.material3.OutlinedTextFieldDefaults
import com.nuvio.app.core.ui.nuvioFocusBorder

internal fun LazyListScope.downloadSettingsContent(isTablet: Boolean) {
    item {
        val state by ProfileRepository.state.collectAsState()
        DownloadSettingsContent(state.activeProfile?.profileIndex ?: ProfileRepository.activeProfileId, isTablet)
    }
}

@Composable
internal fun DownloadSettingsContent(profileId: Int, isTablet: Boolean) {
    var settings by remember(profileId) { mutableStateOf<DownloadProfileSettings?>(null) }
    var busy by remember(profileId) { mutableStateOf(false) }
    var error by remember(profileId) { mutableStateOf(false) }
    var editing by remember(profileId) { mutableStateOf<DownloadProfile?>(null) }
    var creating by remember(profileId) { mutableStateOf(false) }
    var loadVersion by remember(profileId) { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(profileId, loadVersion) {
        try {
            settings = withContext(DownloadProfilesRepository.dispatcher) { DownloadProfilesRepository.load(profileId) }
            error = false
        } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { error = true }
    }
    fun update(action: () -> Unit) {
        if (busy) return
        busy = true
        error = false
        scope.launch {
            try {
                settings = withContext(DownloadProfilesRepository.dispatcher) {
                    action()
                    DownloadProfilesRepository.load(profileId)
                }
                editing = null
                creating = false
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { error = true } finally { busy = false }
        }
    }
    val current = settings
    if (current == null) {
        if (error) TextButton(onClick = { loadVersion++ }) { Text(stringResource(Res.string.download_profile_load_error)) }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DownloadNotificationSetting(isTablet)
        TrashRetentionSetting(isTablet)
        SettingsGroup(isTablet = isTablet) {
            SettingsSwitchRow(
                title = stringResource(Res.string.download_profile_ask),
                checked = current.askEachTime, enabled = !busy, isTablet = isTablet,
                onCheckedChange = { update { DownloadProfilesRepository.setAsk(profileId, it) } },
            )
        }
        SettingsSection(title = stringResource(Res.string.download_profile_default), isTablet = isTablet) {
            SettingsGroup(isTablet = isTablet) {
                Column(Modifier.padding(12.dp)) {
                    DownloadProfileRows(current.profiles, current.defaultId, { id ->
                        update { DownloadProfilesRepository.setDefault(profileId, id) }
                    }, movie = true, enabled = !busy)
                }
            }
        }
        DownloadKind.entries.forEach { kind ->
            val selected = when (kind) {
                DownloadKind.Films -> current.filmDefaultId
                DownloadKind.Shows -> current.showDefaultId
                DownloadKind.Automatic -> current.automaticDefaultId
            }
            val label = stringResource(when (kind) {
                DownloadKind.Films -> Res.string.download_profile_films
                DownloadKind.Shows -> Res.string.download_profile_shows
                DownloadKind.Automatic -> Res.string.download_profile_automatic
            })
            SettingsSection(title = label, isTablet = isTablet) {
                SettingsGroup(isTablet = isTablet) {
                    Column(Modifier.padding(12.dp)) {
                        DialogOption(text = stringResource(Res.string.download_profile_use_default), selected = selected == null, enabled = !busy,
                            onClick = { update { DownloadProfilesRepository.setDefault(profileId, null, kind) } })
                        DownloadProfileRows(current.profiles, selected.orEmpty(), { id ->
                            update { DownloadProfilesRepository.setDefault(profileId, id, kind) }
                        }, movie = kind == DownloadKind.Films, enabled = !busy)
                    }
                }
            }
        }
        SettingsSection(title = stringResource(Res.string.download_profiles_title), isTablet = isTablet) {
            SettingsGroup(isTablet = isTablet) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(Res.string.download_profile_range_help), style = MaterialTheme.typography.bodySmall)
                    current.profiles.forEach { profile ->
                        val name = downloadProfileName(profile)
                        Text(name, style = MaterialTheme.typography.titleMedium)
                        Row {
                            TextButton(enabled = !busy, onClick = { editing = profile }) { Text(stringResource(Res.string.action_edit)) }
                            val copyName = stringResource(Res.string.download_profile_copy_name, name)
                            TextButton(enabled = !busy, onClick = { update { DownloadProfilesRepository.duplicate(profileId, profile.id, copyName) } }) {
                                Text(stringResource(Res.string.download_profile_duplicate))
                            }
                            if (profile.builtIn) {
                                TextButton(enabled = !busy, onClick = { update { DownloadProfilesRepository.reset(profileId, profile.id) } }) {
                                    Text(stringResource(Res.string.download_profile_reset))
                                }
                            } else {
                                TextButton(enabled = !busy, onClick = { update { DownloadProfilesRepository.delete(profileId, profile.id) } }) {
                                    Text(stringResource(Res.string.action_delete))
                                }
                            }
                        }
                    }
                    TextButton(enabled = !busy, onClick = { creating = true }) { Text(stringResource(Res.string.download_profile_create)) }
                    if (error) Text(stringResource(Res.string.download_profile_save_error))
                }
            }
        }
    }
    val draft = editing ?: if (creating) DownloadProfile.laptop.copy(
        id = "", name = "", choices = DownloadProfile.laptop.choices.copy(
            sizePreference = DownloadProfile.laptop.choices.sizePreference?.copy(resolutions = emptyList()),
        ),
    ) else null
    draft?.let { profile ->
        DownloadProfileEditor(profile, busy, error, { if (!busy) { editing = null; creating = false } }) { changed ->
            update {
                if (creating) DownloadProfilesRepository.create(profileId, changed.name, changed.choices)
                else DownloadProfilesRepository.edit(profileId, changed)
            }
        }
    }
}

@Composable
private fun DownloadProfileEditor(
    profile: DownloadProfile,
    busy: Boolean,
    error: Boolean,
    onDismiss: () -> Unit,
    onSave: (DownloadProfile) -> Unit,
) {
    val initialName = if (profile.id.isBlank()) "" else downloadProfileName(profile)
    var name by remember(profile) { mutableStateOf(initialName) }
    var choices by remember(profile) { mutableStateOf(profile.choices) }
    val size = profile.choices.sizePreference
    fun amount(bytes: Long?): String = bytes?.let { (it / 1_000_000_000.0).toString() }.orEmpty()
    var filmMin by remember(profile) { mutableStateOf(amount(size?.filmMinBytes)) }
    var filmMax by remember(profile) { mutableStateOf(amount(size?.filmMaxBytes)) }
    var episodeMin by remember(profile) { mutableStateOf(amount(size?.episodeMinBytes)) }
    var episodeMax by remember(profile) { mutableStateOf(amount(size?.episodeMaxBytes)) }
    var efficient by remember(profile) { mutableStateOf(size?.preferEfficient == true) }
    var largest by remember(profile) { mutableStateOf(size?.largestFirst == true) }
    fun bytes(text: String): Long? = text.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..1000.0 }?.let { (it * 1_000_000_000).toLong() }
    fun editedBytes(text: String, original: Long?): Long? = if (text == amount(original)) original else bytes(text)
    fun validRange(min: String, max: String): Boolean =
        (min.isBlank() && max.isBlank()) || (bytes(min) != null && bytes(max) != null && bytes(min)!! <= bytes(max)!!)
    val valid = name.isNotBlank() && validRange(filmMin, filmMax) && validRange(episodeMin, episodeMax)
    DialogSurface(onDismissRequest = onDismiss, title = stringResource(
        if (profile.id.isBlank()) Res.string.download_profile_create else Res.string.download_profile_edit,
    )) {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(modifier = Modifier.nuvioFocusBorder(OutlinedTextFieldDefaults.shape), value = name, onValueChange = { name = it.take(80) }, label = { Text(stringResource(Res.string.download_profile_name)) }, singleLine = true, enabled = !busy)
            DownloadPreferenceEditor(choices.quality, choices.maxBitrateMbps, choices.audioLanguage,
                onQualityChange = {
                    if (it != choices.quality) choices = choices.copy(quality = it,
                        sizePreference = choices.sizePreference?.copy(resolutions = emptyList()))
                },
                onMaxBitrateChange = { choices = choices.copy(maxBitrateMbps = it) },
                onAudioLanguageChange = { choices = choices.copy(audioLanguage = it) }, enabled = !busy)
            Text(stringResource(Res.string.download_profile_range_help), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(modifier = Modifier.nuvioFocusBorder(OutlinedTextFieldDefaults.shape), value = filmMin, onValueChange = { filmMin = it }, label = { Text(stringResource(Res.string.download_profile_film_min)) }, singleLine = true, enabled = !busy)
            OutlinedTextField(modifier = Modifier.nuvioFocusBorder(OutlinedTextFieldDefaults.shape), value = filmMax, onValueChange = { filmMax = it }, label = { Text(stringResource(Res.string.download_profile_film_max)) }, singleLine = true, enabled = !busy)
            OutlinedTextField(modifier = Modifier.nuvioFocusBorder(OutlinedTextFieldDefaults.shape), value = episodeMin, onValueChange = { episodeMin = it }, label = { Text(stringResource(Res.string.download_profile_episode_min)) }, singleLine = true, enabled = !busy)
            OutlinedTextField(modifier = Modifier.nuvioFocusBorder(OutlinedTextFieldDefaults.shape), value = episodeMax, onValueChange = { episodeMax = it }, label = { Text(stringResource(Res.string.download_profile_episode_max)) }, singleLine = true, enabled = !busy)
            DialogOption(stringResource(Res.string.download_profile_efficient), selected = efficient,
                onClick = { efficient = !efficient }, enabled = !busy, role = androidx.compose.ui.semantics.Role.Checkbox)
            DialogOption(stringResource(Res.string.download_profile_largest), selected = largest,
                onClick = { largest = !largest }, enabled = !busy, role = androidx.compose.ui.semantics.Role.Checkbox)
            if (error) Text(stringResource(Res.string.download_profile_save_error))
        }
        DialogButtons {
            DialogButton(stringResource(Res.string.action_cancel), onClick = onDismiss, enabled = !busy)
            DialogButton(stringResource(Res.string.action_save), style = DialogButtonStyle.Primary, enabled = valid && !busy, onClick = {
                // Keep rules the form has not changed, including an absent legacy preference.
                val currentSize = choices.sizePreference
                val noSizeRules = DownloadSizePreference(preferNormalEncode = false)
                val updatedSize = (currentSize ?: noSizeRules).copy(
                    filmMinBytes = editedBytes(filmMin, size?.filmMinBytes),
                    filmMaxBytes = editedBytes(filmMax, size?.filmMaxBytes),
                    episodeMinBytes = editedBytes(episodeMin, size?.episodeMinBytes),
                    episodeMaxBytes = editedBytes(episodeMax, size?.episodeMaxBytes),
                    preferEfficient = efficient,
                    largestFirst = largest,
                    preferNormalEncode = if (largest != (size?.largestFirst == true)) !largest
                        else currentSize?.preferNormalEncode ?: false,
                )
                val savedSize = updatedSize.takeUnless { currentSize == null && it == noSizeRules }
                onSave(profile.copy(name = name.trim(), choices = choices.copy(sizePreference = savedSize)))
            })
        }
    }
}
