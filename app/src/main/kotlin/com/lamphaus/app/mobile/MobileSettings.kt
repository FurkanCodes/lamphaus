package com.lamphaus.app.mobile

import com.lamphaus.app.ui.icons.LamphausIcons
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.lamphaus.app.R
import com.lamphaus.app.ui.BEDTIME_OPTIONS
import com.lamphaus.app.ui.bedtimeLabel
import com.lamphaus.app.ui.AppUiState
import com.lamphaus.app.ui.AppViewModel
import com.lamphaus.app.ui.SEEKR_INTEGRATION
import com.lamphaus.core.data.cloud.AccountState
import com.lamphaus.core.model.PairedDevice
import com.lamphaus.core.model.NextEpisodePolicy
import com.lamphaus.core.model.NextEpisodeThresholdMode
import com.lamphaus.core.model.PlaybackSettings
import com.lamphaus.core.model.FrameRateMatching
import com.lamphaus.app.ui.PlaybackEngineOptions
import com.lamphaus.app.ui.chunkSizeLabel
import com.lamphaus.app.ui.playbackEngineLabel
import com.lamphaus.app.ui.defaultPlayerLabel
import com.lamphaus.app.ui.AutoSkipRows
import com.lamphaus.app.ui.downmixLayoutLabel
import com.lamphaus.app.ui.playbackLanguageLabel
import com.lamphaus.app.ui.playbackLanguageOptions
import com.lamphaus.app.ui.seekrLimitLines
import com.lamphaus.app.ui.uniqueItems
import com.lamphaus.core.model.ResolutionMatching
import com.lamphaus.core.model.SubtitleDefaultMode
import java.util.Locale
import com.lamphaus.core.model.ProfileKind

internal enum class SettingsSection(
    @StringRes val labelRes: Int,
    val icon: ImageVector,
) {
    PROFILES(R.string.profiles, LamphausIcons.User),
    ADDONS(R.string.addons, LamphausIcons.PuzzlePiece),
    PLAYBACK(R.string.playback, LamphausIcons.PlayCircle),
    BROWSING(R.string.browsing, LamphausIcons.Squares2x2),
    NOTIFICATIONS(R.string.notifications, LamphausIcons.Bell),
    PAIRED_DEVICES(R.string.paired_devices, LamphausIcons.Tv),
    SPOILER_PROTECTION(R.string.spoiler_protection, LamphausIcons.Eye),
    INTEGRATIONS(R.string.integrations, LamphausIcons.Key),
    PRIVACY(R.string.privacy, LamphausIcons.LockClosed),
    ACCOUNT(R.string.account, LamphausIcons.UserCircle),
    UPDATES(R.string.update_check, LamphausIcons.ArrowDownTray),
}
@Composable
internal fun MobileSettingsScreen(
    state: AppUiState,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    updateViewModel: com.lamphaus.app.update.UpdateViewModel? = null,
) {
    var section by rememberSaveable { mutableStateOf<SettingsSection?>(null) }
    LaunchedEffect(Unit) { viewModel.refreshArtworkKeyStatus() }
    BackHandler(enabled = section != null) { section = null }
    AnimatedContent(
        targetState = section,
        transitionSpec = {
            val target = targetState
            val initial = initialState
            val forward = target != null &&
                (initial == null || target.ordinal > initial.ordinal)
            if (forward) {
                (slideInHorizontally { it / 4 } + fadeIn(tween(200))) togetherWith
                    (slideOutHorizontally { -it / 4 } + fadeOut(tween(160)))
            } else {
                (slideInHorizontally { -it / 4 } + fadeIn(tween(200))) togetherWith
                    (slideOutHorizontally { it / 4 } + fadeOut(tween(160)))
            }
        },
        label = "settings-section",
    ) { current ->
        when (current) {
            null -> SettingsRootMenu(onSelect = { section = it })
            SettingsSection.PROFILES -> SettingsProfilesPage(state, viewModel)
            SettingsSection.ADDONS -> SettingsAddonsPage(state, viewModel)
            SettingsSection.PLAYBACK -> SettingsPlaybackPage(state, viewModel)
            SettingsSection.BROWSING -> SettingsBrowsingPage(state, viewModel)
            SettingsSection.NOTIFICATIONS -> SettingsNotificationsPage(state, viewModel)
            SettingsSection.PAIRED_DEVICES -> SettingsPairedDevicesPage(state, viewModel)
            SettingsSection.SPOILER_PROTECTION -> SettingsSpoilerPage(state, viewModel)
            SettingsSection.INTEGRATIONS -> SettingsIntegrationsPage(state, viewModel)
            SettingsSection.PRIVACY -> SettingsPrivacyPage(state, viewModel)
            SettingsSection.ACCOUNT -> SettingsAccountPage(state, viewModel)
            SettingsSection.UPDATES -> SettingsUpdatesPage(updateViewModel)
        }
    }
}

@Composable
private fun SettingsRootMenu(onSelect: (SettingsSection) -> Unit) {
    val sections = buildList {
        add(SettingsSection.PROFILES)
        add(SettingsSection.ADDONS)
        add(SettingsSection.PLAYBACK)
        add(SettingsSection.BROWSING)
        add(SettingsSection.NOTIFICATIONS)
        if (com.lamphaus.app.BuildConfig.CLOUD_CONFIGURED) {
            add(SettingsSection.PAIRED_DEVICES)
        }
        add(SettingsSection.SPOILER_PROTECTION)
        // Artwork keys work without the cloud, so Integrations is always here.
        add(SettingsSection.INTEGRATIONS)
        add(SettingsSection.PRIVACY)
        if (com.lamphaus.app.BuildConfig.CLOUD_CONFIGURED) {
            add(SettingsSection.ACCOUNT)
        }
        if (com.lamphaus.app.update.UpdateCoordinator.enabled()) {
            add(SettingsSection.UPDATES)
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        MobileScreenHeader(stringResource(R.string.settings))
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = MobileTokens.spacingScreen, vertical = 8.dp),
            shape = RoundedCornerShape(MobileTokens.radiusSection),
            color = MobileTokens.surfaceRaised,
        ) {
            SettingsMenuList(sections = sections, onSelect = onSelect)
        }
    }
}

@Composable
private fun SettingsPlaybackPage(state: AppUiState, viewModel: AppViewModel) {
    val playback = state.playbackSettings
    val profile = state.profilePlaybackPreferences
    val device = state.devicePlaybackConfig
    var choiceDialog by remember { mutableStateOf<PlaybackChoiceDialog?>(null) }
    val displayLocale = LocalConfiguration.current.locales[0]
    val originalLabel = stringResource(R.string.playback_language_original)
    val deviceLanguageLabel = stringResource(R.string.playback_language_device)
    val subtitlesOn = profile.subtitleDefaultMode != SubtitleDefaultMode.OFF
    SettingsPage(title = stringResource(R.string.playback)) {
        item {
            SettingsCard("Language and color defaults", collapsedByDefault = false) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.playback_default_audio)) },
                    supportingContent = { Text(stringResource(R.string.playback_default_audio_description)) },
                    trailingContent = {
                        Text(playbackLanguageLabel(profile.audioLanguageTag, originalLabel, displayLocale))
                    },
                    modifier = Modifier.clickable(role = Role.Button) { choiceDialog = PlaybackChoiceDialog.AUDIO },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                ListItem(
                    headlineContent = { Text(stringResource(R.string.playback_default_subtitles)) },
                    supportingContent = { Text(stringResource(R.string.playback_default_subtitles_description)) },
                    trailingContent = { Text(stringResource(subtitleDefaultLabelRes(profile.subtitleDefaultMode))) },
                    modifier = Modifier.clickable(role = Role.Button) { choiceDialog = PlaybackChoiceDialog.SUBTITLES },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                // Depends on Default subtitles; disabled, with the reason, while it is Off (MOB-SET-05).
                ListItem(
                    headlineContent = { Text(stringResource(R.string.playback_subtitle_language)) },
                    supportingContent = {
                        Text(
                            stringResource(
                                if (subtitlesOn) R.string.playback_subtitle_language_description
                                else R.string.playback_subtitle_language_disabled,
                            ),
                        )
                    },
                    trailingContent = {
                        Text(playbackLanguageLabel(profile.preferredSubtitleLanguageTag, deviceLanguageLabel, displayLocale))
                    },
                    modifier = Modifier
                        .clickable(enabled = subtitlesOn, role = Role.Button) {
                            choiceDialog = PlaybackChoiceDialog.SUBTITLE_LANGUAGE
                        }
                        .alpha(if (subtitlesOn) 1f else 0.38f),
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = "Original colors",
                    description = "Keep HDR and Dolby Vision color mapping when the display supports it",
                    checked = profile.originalColors,
                    onCheckedChange = {
                        viewModel.setProfilePlaybackPreferences(profile.copy(originalColors = it))
                    },
                )
            }
        }
        item {
            SettingsCard("Display matching", collapsedByDefault = true) {
                ListItem(
                    headlineContent = { Text("Match frame rate") },
                    supportingContent = { Text("Change refresh rate to reduce judder") },
                    trailingContent = { Text(frameRateMatchingLabel(device.frameRateMatching)) },
                    modifier = Modifier.clickable(role = Role.Button) { choiceDialog = PlaybackChoiceDialog.FRAME_RATE },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = "Match resolution",
                    description = "On TV, switch to the source resolution when the display offers it",
                    checked = device.resolutionMatching == ResolutionMatching.MATCH_SOURCE,
                    onCheckedChange = {
                        viewModel.setDevicePlaybackConfig(
                            device.copy(
                                resolutionMatching = if (it) ResolutionMatching.MATCH_SOURCE else ResolutionMatching.OFF,
                            ),
                        )
                    },
                )
            }
        }
        item {
            SettingsCard("Audio and video", collapsedByDefault = true) {
                PlaybackEngineChoiceRow(
                    title = "Audio output",
                    description = PlaybackEngineOptions.AUDIO_OUTPUT_DESCRIPTION,
                    value = PlaybackEngineOptions.audioOutputLabel(device.audioOutputMode),
                    onClick = { choiceDialog = PlaybackChoiceDialog.AUDIO_OUTPUT },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackEngineChoiceRow(
                    title = "Downmix",
                    description = PlaybackEngineOptions.DOWNMIX_DESCRIPTION,
                    value = PlaybackEngineOptions.downmixLabel(device.downmixMode),
                    onClick = { choiceDialog = PlaybackChoiceDialog.DOWNMIX },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                val downmixOn = device.downmixMode == com.lamphaus.core.model.DownmixMode.STEREO
                // Depend on Downmix being On (MOB-SET-05).
                PlaybackEngineChoiceRow(
                    title = stringResource(R.string.downmix_layout_setting),
                    description = stringResource(
                        if (downmixOn) R.string.downmix_layout_setting_description else R.string.downmix_requires_on,
                    ),
                    value = downmixLayoutLabel(device.downmixChannels),
                    enabled = downmixOn,
                    onClick = { choiceDialog = PlaybackChoiceDialog.DOWNMIX_LAYOUT },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = stringResource(R.string.downmix_keep_volume_setting),
                    description = stringResource(
                        if (downmixOn) R.string.downmix_keep_volume_setting_description else R.string.downmix_requires_on,
                    ),
                    checked = device.downmixKeepVolume,
                    enabled = downmixOn,
                    onCheckedChange = { viewModel.setDevicePlaybackConfig(device.copy(downmixKeepVolume = it)) },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = stringResource(R.string.night_listening_setting),
                    description = stringResource(R.string.night_listening_setting_description),
                    checked = device.nightListening,
                    onCheckedChange = { viewModel.setDevicePlaybackConfig(device.copy(nightListening = it)) },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackEngineChoiceRow(
                    title = "Dolby Vision",
                    description = PlaybackEngineOptions.DOLBY_VISION_DESCRIPTION,
                    value = PlaybackEngineOptions.dolbyVisionLabel(device.dolbyVisionHandling),
                    onClick = { choiceDialog = PlaybackChoiceDialog.DOLBY_VISION },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                val converting = device.dolbyVisionHandling == com.lamphaus.core.model.DolbyVisionHandling.CONVERT_PROFILE7_TO_81
                PlaybackSettingRow(
                    title = stringResource(R.string.dv_preserve_mapping_setting),
                    description = stringResource(
                        if (converting) R.string.dv_preserve_mapping_setting_description else R.string.dv_preserve_mapping_requires_convert,
                    ),
                    checked = device.dolbyVisionPreserveMapping,
                    enabled = converting,
                    onCheckedChange = { viewModel.setDevicePlaybackConfig(device.copy(dolbyVisionPreserveMapping = it)) },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = stringResource(R.string.dv_profile5_to_81_setting),
                    description = stringResource(R.string.dv_profile5_to_81_setting_description),
                    checked = device.dolbyVisionProfile5To81,
                    onCheckedChange = { viewModel.setDevicePlaybackConfig(device.copy(dolbyVisionProfile5To81 = it)) },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = stringResource(R.string.strip_hdr10_plus_setting),
                    description = stringResource(R.string.strip_hdr10_plus_setting_description),
                    checked = device.stripHdr10Plus,
                    onCheckedChange = { viewModel.setDevicePlaybackConfig(device.copy(stripHdr10Plus = it)) },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackEngineChoiceRow(
                    title = "Decoder priority",
                    description = PlaybackEngineOptions.DECODER_PRIORITY_DESCRIPTION,
                    value = PlaybackEngineOptions.decoderPriorityLabel(device.decoderPriority),
                    onClick = { choiceDialog = PlaybackChoiceDialog.DECODER },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                val deviceDecoderFirst = device.decoderPriority != com.lamphaus.core.model.DecoderPriority.SOFTWARE_FIRST &&
                !device.forceAc3Transcode
                PlaybackSettingRow(
                    title = stringResource(R.string.tunneled_playback_setting),
                    description = stringResource(
                        if (deviceDecoderFirst) R.string.tunneled_playback_setting_description
                        else R.string.tunneled_playback_requires_device_decoder,
                    ),
                    checked = device.tunneledPlayback && deviceDecoderFirst,
                    enabled = deviceDecoderFirst,
                    onCheckedChange = { viewModel.setDevicePlaybackConfig(device.copy(tunneledPlayback = it)) },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = stringResource(R.string.skip_silence_setting),
                    description = stringResource(R.string.skip_silence_setting_description),
                    checked = device.skipSilence,
                    onCheckedChange = { viewModel.setDevicePlaybackConfig(device.copy(skipSilence = it)) },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                // Decoded PCM output leaves nothing to carry AC-3 (PLY-AUD-01).
                val bitstreamAudio = !device.nightListening &&
                    device.audioOutputMode != com.lamphaus.core.model.AudioOutputMode.FORCE_DECODE
                PlaybackSettingRow(
                    title = stringResource(R.string.force_ac3_setting),
                    description = stringResource(
                        if (bitstreamAudio) R.string.force_ac3_setting_description else R.string.force_ac3_requires_bitstream,
                    ),
                    checked = device.forceAc3Transcode && bitstreamAudio,
                    enabled = bitstreamAudio,
                    onCheckedChange = { viewModel.setDevicePlaybackConfig(device.copy(forceAc3Transcode = it)) },
                )
                Text(
                    PlaybackEngineOptions.APPLIES_NEXT_PLAYBACK,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
        item {
            // Streaming engine (PLY-NET-01): device-local, off by default.
            SettingsCard(stringResource(R.string.streaming_settings), collapsedByDefault = true) {
                PlaybackSettingRow(
                    title = stringResource(R.string.native_memory_setting),
                    description = stringResource(R.string.native_memory_setting_description),
                    checked = device.nativeMemoryBuffer,
                    onCheckedChange = { viewModel.setDevicePlaybackConfig(device.copy(nativeMemoryBuffer = it)) },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = stringResource(R.string.parallel_connections_setting),
                    description = stringResource(R.string.parallel_connections_setting_description),
                    checked = device.parallelConnections,
                    onCheckedChange = { viewModel.setDevicePlaybackConfig(device.copy(parallelConnections = it)) },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                // Depend on Parallel connections (MOB-SET-05).
                PlaybackEngineChoiceRow(
                    title = stringResource(R.string.parallel_connection_count),
                    description = stringResource(
                        if (device.parallelConnections) R.string.parallel_connection_count_description
                        else R.string.parallel_requires_setting,
                    ),
                    value = device.parallelConnectionCount.toString(),
                    enabled = device.parallelConnections,
                    onClick = { choiceDialog = PlaybackChoiceDialog.CONNECTIONS },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackEngineChoiceRow(
                    title = stringResource(R.string.parallel_chunk_size),
                    description = stringResource(
                        if (device.parallelConnections) R.string.parallel_chunk_size_description
                        else R.string.parallel_requires_setting,
                    ),
                    value = chunkSizeLabel(device.parallelChunkSizeKb),
                    enabled = device.parallelConnections,
                    onClick = { choiceDialog = PlaybackChoiceDialog.CHUNK_SIZE },
                )
                Text(
                    PlaybackEngineOptions.APPLIES_NEXT_PLAYBACK,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
        item {
            // Default player and what travels to another app (PLY-EXT-01).
            SettingsCard(stringResource(R.string.default_player_setting), collapsedByDefault = true) {
                if (com.lamphaus.core.player.mpv.MpvLibrary.isAvailable()) {
                    PlaybackEngineChoiceRow(
                        title = stringResource(R.string.playback_engine_setting),
                        description = stringResource(R.string.playback_engine_setting_description),
                        value = playbackEngineLabel(device.engineKind),
                        onClick = { choiceDialog = PlaybackChoiceDialog.ENGINE },
                    )
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                    PlaybackSettingRow(
                        title = stringResource(R.string.auto_switch_engine_setting),
                        description = stringResource(R.string.auto_switch_engine_setting_description),
                        checked = device.autoSwitchEngineOnStartupError,
                        onCheckedChange = { viewModel.setDevicePlaybackConfig(device.copy(autoSwitchEngineOnStartupError = it)) },
                    )
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                }
                PlaybackEngineChoiceRow(
                    title = stringResource(R.string.default_player_setting),
                    description = stringResource(R.string.default_player_setting_description),
                    value = defaultPlayerLabel(playback.defaultPlayer),
                    onClick = { choiceDialog = PlaybackChoiceDialog.DEFAULT_PLAYER },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = stringResource(R.string.external_subtitles_setting),
                    description = stringResource(R.string.external_subtitles_setting_description),
                    checked = playback.externalForwardSubtitles,
                    onCheckedChange = { viewModel.setPlaybackSettings(playback.copy(externalForwardSubtitles = it)) },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = stringResource(R.string.external_skip_segments_setting),
                    description = stringResource(R.string.external_skip_segments_setting_description),
                    checked = playback.externalSendSkipSegments,
                    onCheckedChange = { viewModel.setPlaybackSettings(playback.copy(externalSendSkipSegments = it)) },
                )
            }
        }
        item {
            SettingsCard(stringResource(R.string.episode_playback), collapsedByDefault = false) {
                PlaybackSettingRow(
                    title = stringResource(R.string.skip_intro),
                    description = stringResource(R.string.skip_intro_description),
                    checked = playback.skipIntroEnabled,
                    onCheckedChange = {
                        viewModel.setPlaybackSettings(playback.copy(skipIntroEnabled = it))
                    },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = stringResource(R.string.skip_ending),
                    description = stringResource(R.string.skip_ending_description),
                    checked = playback.skipEndingEnabled,
                    onCheckedChange = {
                        viewModel.setPlaybackSettings(playback.copy(skipEndingEnabled = it))
                    },
                )
                // Automatic skipping depends on its skip button (MOB-SET-05, PLY-SKIP-01).
                AutoSkipRows(playback, onUpdate = viewModel::setPlaybackSettings) { title, description, checked, enabled, onChange ->
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                    PlaybackSettingRow(title = title, description = description, checked = checked, enabled = enabled, onCheckedChange = onChange)
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = stringResource(R.string.next_episode),
                    description = stringResource(R.string.next_episode_description),
                    checked = playback.nextEpisodeEnabled,
                    onCheckedChange = {
                        viewModel.setPlaybackSettings(playback.copy(nextEpisodeEnabled = it))
                    },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                // Depends on the next-episode card (MOB-SET-05).
                PlaybackSettingRow(
                    title = stringResource(R.string.ask_before_next),
                    description = stringResource(R.string.ask_before_next_description),
                    checked = playback.askBeforeNextEpisode,
                    enabled = playback.nextEpisodeEnabled,
                    onCheckedChange = {
                        viewModel.setPlaybackSettings(playback.copy(askBeforeNextEpisode = it))
                    },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                // Depends on the next-episode card, and asking replaces it (MOB-SET-05).
                PlaybackSettingRow(
                    title = stringResource(R.string.auto_play_next),
                    description = stringResource(
                        if (playback.askBeforeNextEpisode) {
                            R.string.auto_play_next_description_asking
                        } else {
                            R.string.auto_play_next_description
                        },
                    ),
                    checked = playback.autoPlayNextEpisode,
                    enabled = playback.nextEpisodeEnabled && !playback.askBeforeNextEpisode,
                    onCheckedChange = {
                        viewModel.setPlaybackSettings(playback.copy(autoPlayNextEpisode = it))
                    },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                PlaybackSettingRow(
                    title = stringResource(R.string.end_prompt_auto_close),
                    description = stringResource(R.string.end_prompt_auto_close_description),
                    checked = playback.endPromptAutoClose,
                    onCheckedChange = {
                        viewModel.setPlaybackSettings(playback.copy(endPromptAutoClose = it))
                    },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                NextEpisodeThresholdControls(
                    playback = playback,
                    onUpdate = viewModel::setPlaybackSettings,
                )
            }
        }
    }
    choiceDialog?.let { dialog ->
        val options = when (dialog) {
            PlaybackChoiceDialog.AUDIO -> playbackLanguageOptions(originalLabel, displayLocale).map { option ->
                PlaybackChoice(option.label, profile.audioLanguageTag == option.tag) {
                    viewModel.setProfilePlaybackPreferences(profile.copy(audioLanguageTag = option.tag))
                }
            }
            PlaybackChoiceDialog.SUBTITLES -> SubtitleDefaultMode.entries.map { mode ->
                PlaybackChoice(stringResource(subtitleDefaultLabelRes(mode)), profile.subtitleDefaultMode == mode) {
                    viewModel.setProfilePlaybackPreferences(profile.copy(subtitleDefaultMode = mode))
                }
            }
            PlaybackChoiceDialog.SUBTITLE_LANGUAGE -> playbackLanguageOptions(deviceLanguageLabel, displayLocale).map { option ->
                PlaybackChoice(option.label, profile.preferredSubtitleLanguageTag == option.tag) {
                    viewModel.setProfilePlaybackPreferences(profile.copy(preferredSubtitleLanguageTag = option.tag))
                }
            }
            PlaybackChoiceDialog.FRAME_RATE -> FrameRateMatching.entries.map { mode ->
                PlaybackChoice(frameRateMatchingLabel(mode), device.frameRateMatching == mode) {
                    viewModel.setDevicePlaybackConfig(device.copy(frameRateMatching = mode))
                }
            }
            PlaybackChoiceDialog.AUDIO_OUTPUT -> PlaybackEngineOptions.audioOutputModes.map { mode ->
                PlaybackChoice(PlaybackEngineOptions.audioOutputLabel(mode), device.audioOutputMode == mode) {
                    viewModel.setDevicePlaybackConfig(device.copy(audioOutputMode = mode))
                }
            }
            PlaybackChoiceDialog.DOWNMIX -> PlaybackEngineOptions.downmixModes.map { mode ->
                PlaybackChoice(PlaybackEngineOptions.downmixLabel(mode), device.downmixMode == mode) {
                    viewModel.setDevicePlaybackConfig(device.copy(downmixMode = mode))
                }
            }
            PlaybackChoiceDialog.DOLBY_VISION -> PlaybackEngineOptions.dolbyVisionModes.map { mode ->
                PlaybackChoice(
                    PlaybackEngineOptions.dolbyVisionLabel(mode),
                    PlaybackEngineOptions.dolbyVisionLabel(device.dolbyVisionHandling) ==
                        PlaybackEngineOptions.dolbyVisionLabel(mode),
                ) {
                    viewModel.setDevicePlaybackConfig(device.copy(dolbyVisionHandling = mode))
                }
            }
            PlaybackChoiceDialog.ENGINE -> PlaybackEngineOptions.engines.map { engine ->
                PlaybackChoice(playbackEngineLabel(engine), device.engineKind == engine) {
                    viewModel.setDevicePlaybackConfig(device.copy(engineKind = engine))
                }
            }
            PlaybackChoiceDialog.DEFAULT_PLAYER -> com.lamphaus.core.model.DefaultPlayer.entries.map { player ->
                PlaybackChoice(defaultPlayerLabel(player), playback.defaultPlayer == player) {
                    viewModel.setPlaybackSettings(playback.copy(defaultPlayer = player))
                }
            }
            PlaybackChoiceDialog.DOWNMIX_LAYOUT -> PlaybackEngineOptions.downmixLayouts.map { channels ->
                PlaybackChoice(downmixLayoutLabel(channels), device.downmixChannels == channels) {
                    viewModel.setDevicePlaybackConfig(device.copy(downmixChannels = channels))
                }
            }
            PlaybackChoiceDialog.CONNECTIONS -> PlaybackEngineOptions.connectionCounts.map { count ->
                PlaybackChoice(count.toString(), device.parallelConnectionCount == count) {
                    viewModel.setDevicePlaybackConfig(device.copy(parallelConnectionCount = count))
                }
            }
            PlaybackChoiceDialog.CHUNK_SIZE -> PlaybackEngineOptions.chunkSizesKb.map { kilobytes ->
                PlaybackChoice(chunkSizeLabel(kilobytes), device.parallelChunkSizeKb == kilobytes) {
                    viewModel.setDevicePlaybackConfig(device.copy(parallelChunkSizeKb = kilobytes))
                }
            }
            PlaybackChoiceDialog.DECODER -> PlaybackEngineOptions.decoderPriorities.map { priority ->
                PlaybackChoice(
                    PlaybackEngineOptions.decoderPriorityLabel(priority),
                    PlaybackEngineOptions.decoderPriorityLabel(device.decoderPriority) ==
                        PlaybackEngineOptions.decoderPriorityLabel(priority),
                ) {
                    viewModel.setDevicePlaybackConfig(device.copy(decoderPriority = priority))
                }
            }
        }
        AlertDialog(
            onDismissRequest = { choiceDialog = null },
            title = {
                Text(
                    when (dialog) {
                        PlaybackChoiceDialog.AUDIO -> stringResource(R.string.playback_default_audio)
                        PlaybackChoiceDialog.SUBTITLES -> stringResource(R.string.playback_default_subtitles)
                        PlaybackChoiceDialog.SUBTITLE_LANGUAGE -> stringResource(R.string.playback_subtitle_language)
                        PlaybackChoiceDialog.FRAME_RATE -> "Match frame rate"
                        PlaybackChoiceDialog.AUDIO_OUTPUT -> "Audio output"
                        PlaybackChoiceDialog.DOWNMIX -> "Downmix"
                        PlaybackChoiceDialog.DOLBY_VISION -> "Dolby Vision"
                        PlaybackChoiceDialog.DECODER -> "Decoder priority"
                        PlaybackChoiceDialog.CONNECTIONS -> stringResource(R.string.parallel_connection_count)
                        PlaybackChoiceDialog.DOWNMIX_LAYOUT -> stringResource(R.string.downmix_layout_setting)
                        PlaybackChoiceDialog.DEFAULT_PLAYER -> stringResource(R.string.default_player_setting)
                        PlaybackChoiceDialog.ENGINE -> stringResource(R.string.playback_engine_setting)
                        PlaybackChoiceDialog.CHUNK_SIZE -> stringResource(R.string.parallel_chunk_size)
                    },
                )
            },
            text = {
                // The language lists are longer than a dialog; they scroll (MOB-CMP-04).
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    options.forEach { option ->
                        ListItem(
                            headlineContent = { Text(option.label) },
                            trailingContent = { if (option.selected) Text("✓") },
                            modifier = Modifier.clickable(role = Role.RadioButton) {
                                option.onClick()
                                choiceDialog = null
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { choiceDialog = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

private enum class PlaybackChoiceDialog {
    AUDIO, SUBTITLES, SUBTITLE_LANGUAGE, FRAME_RATE, AUDIO_OUTPUT, DOWNMIX, DOWNMIX_LAYOUT, DOLBY_VISION, DECODER,
    CONNECTIONS, CHUNK_SIZE, DEFAULT_PLAYER, ENGINE,
}

@Composable
private fun PlaybackEngineChoiceRow(
    title: String,
    description: String,
    value: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(description) },
        trailingContent = { Text(value) },
        modifier = Modifier
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else 0.38f),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

private data class PlaybackChoice(val label: String, val selected: Boolean, val onClick: () -> Unit)

@StringRes
private fun subtitleDefaultLabelRes(mode: SubtitleDefaultMode): Int = when (mode) {
    SubtitleDefaultMode.OFF -> R.string.playback_subtitles_off
    SubtitleDefaultMode.FORCED_ONLY -> R.string.playback_subtitles_forced
    SubtitleDefaultMode.PREFERRED_LANGUAGE -> R.string.playback_subtitles_preferred
}

private fun frameRateMatchingLabel(mode: FrameRateMatching): String = when (mode) {
    FrameRateMatching.OFF -> "Off"
    FrameRateMatching.SEAMLESS_ONLY -> "Seamless only"
    FrameRateMatching.ALWAYS -> "Always"
}

/**
 * Threshold mode and value for the next-episode card on titles without
 * credits timestamps (MOB-SET-02/05). Visible but disabled while Next
 * Episode is off; the slider snaps to 0.5 increments and commits on release.
 */
@Composable
private fun NextEpisodeThresholdControls(
    playback: PlaybackSettings,
    onUpdate: (PlaybackSettings) -> Unit,
) {
    val enabled = playback.nextEpisodeEnabled
    val range = when (playback.nextEpisodeThresholdMode) {
        NextEpisodeThresholdMode.PERCENTAGE -> NextEpisodePolicy.PERCENT_MIN..NextEpisodePolicy.PERCENT_MAX
        NextEpisodeThresholdMode.MINUTES_BEFORE_END ->
            NextEpisodePolicy.MINUTES_MIN..NextEpisodePolicy.MINUTES_MAX
    }
    val committed = when (playback.nextEpisodeThresholdMode) {
        NextEpisodeThresholdMode.PERCENTAGE -> playback.nextEpisodeThresholdPercent
        NextEpisodeThresholdMode.MINUTES_BEFORE_END -> playback.nextEpisodeThresholdMinutesBeforeEnd
    }
    var draft by remember(playback.nextEpisodeThresholdMode, committed) { mutableStateOf(committed) }
    val valueLabel = thresholdValueLabel(draft)
    val displayValue = when (playback.nextEpisodeThresholdMode) {
        NextEpisodeThresholdMode.PERCENTAGE ->
            stringResource(R.string.next_episode_threshold_percent_value, valueLabel)
        NextEpisodeThresholdMode.MINUTES_BEFORE_END ->
            stringResource(R.string.next_episode_threshold_minutes_value, valueLabel)
    }

    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(
            text = stringResource(R.string.next_episode_threshold_description),
            style = MaterialTheme.typography.bodySmall,
            color = MobileTokens.textMuted,
            modifier = Modifier.alpha(if (enabled) 1f else 0.38f),
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            SegmentedButton(
                selected =
                    playback.nextEpisodeThresholdMode == NextEpisodeThresholdMode.PERCENTAGE,
                onClick = {
                    onUpdate(
                        playback.copy(nextEpisodeThresholdMode = NextEpisodeThresholdMode.PERCENTAGE),
                    )
                },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            ) {
                Text(stringResource(R.string.next_episode_threshold_percentage))
            }
            SegmentedButton(
                selected =
                    playback.nextEpisodeThresholdMode == NextEpisodeThresholdMode.MINUTES_BEFORE_END,
                onClick = {
                    onUpdate(
                        playback.copy(
                            nextEpisodeThresholdMode = NextEpisodeThresholdMode.MINUTES_BEFORE_END,
                        ),
                    )
                },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            ) {
                Text(stringResource(R.string.next_episode_threshold_time_remaining))
            }
        }
        Slider(
            value = draft,
            onValueChange = { draft = it },
            onValueChangeFinished = {
                onUpdate(
                    when (playback.nextEpisodeThresholdMode) {
                        NextEpisodeThresholdMode.PERCENTAGE -> playback.copy(
                            nextEpisodeThresholdPercent = NextEpisodePolicy.clampedPercent(draft),
                        )
                        NextEpisodeThresholdMode.MINUTES_BEFORE_END -> playback.copy(
                            nextEpisodeThresholdMinutesBeforeEnd =
                                NextEpisodePolicy.clampedMinutesBeforeEnd(draft),
                        )
                    },
                )
            },
            valueRange = range.start..range.endInclusive,
            steps = ((range.endInclusive - range.start) / 0.5f).toInt() - 1,
            enabled = enabled,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { stateDescription = displayValue },
        )
        Text(
            text = displayValue,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.align(Alignment.CenterHorizontally).alpha(if (enabled) 1f else 0.38f),
        )
    }
}

private fun thresholdValueLabel(value: Float): String =
    java.lang.String.format(Locale.getDefault(), if (value % 1f == 0f) "%.0f" else "%.1f", value)

/** What browsing shows: trailers and recaps on title pages, unreleased titles in rows, source details. */
@Composable
private fun SettingsBrowsingPage(state: AppUiState, viewModel: AppViewModel) {
    val context = LocalContext.current
    var bedtimeDialog by remember { mutableStateOf(false) }
    if (bedtimeDialog) {
        AlertDialog(
            onDismissRequest = { bedtimeDialog = false },
            title = { Text(stringResource(R.string.bedtime_setting)) },
            text = {
                Column {
                    BEDTIME_OPTIONS.forEach { minutes ->
                        ListItem(
                            headlineContent = { Text(bedtimeLabel(context, minutes)) },
                            trailingContent = { if (minutes == state.bedtimeMinutes) Text("✓") },
                            modifier = Modifier.clickable(role = Role.RadioButton) {
                                viewModel.setBedtimeMinutes(minutes)
                                bedtimeDialog = false
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { bedtimeDialog = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    SettingsPage(title = stringResource(R.string.browsing)) {
        item {
            SettingsCard(stringResource(R.string.trailers)) {
                PlaybackSettingRow(
                    title = stringResource(R.string.trailer_button),
                    description = stringResource(R.string.trailers_description),
                    // Unset means on for phones and tablets.
                    checked = state.trailers != false,
                    onCheckedChange = viewModel::setTrailersEnabled,
                )
            }
        }
        item {
            SettingsCard(stringResource(R.string.home_and_discover)) {
                PlaybackSettingRow(
                    title = stringResource(R.string.hide_unreleased),
                    description = stringResource(R.string.hide_unreleased_description),
                    checked = state.hideUnreleased,
                    onCheckedChange = viewModel::setHideUnreleased,
                )
                PlaybackSettingRow(
                    title = stringResource(R.string.picked_for_you_setting),
                    description = stringResource(R.string.picked_for_you_setting_description),
                    checked = state.pickedForYou,
                    onCheckedChange = viewModel::setPickedForYou,
                )
                PlaybackSettingRow(
                    title = stringResource(R.string.fits_tonight_setting),
                    description = stringResource(R.string.fits_tonight_setting_description),
                    checked = state.fitsTonight,
                    onCheckedChange = viewModel::setFitsTonight,
                )
                if (state.fitsTonight) {
                    PlaybackEngineChoiceRow(
                        title = stringResource(R.string.bedtime_setting),
                        description = stringResource(R.string.bedtime_setting_description),
                        value = bedtimeLabel(context, state.bedtimeMinutes),
                        onClick = { bedtimeDialog = true },
                    )
                }
            }
        }
        item {
            SettingsCard(stringResource(R.string.title_pages)) {
                PlaybackSettingRow(
                    title = stringResource(R.string.series_recap_setting),
                    description = stringResource(R.string.series_recap_setting_description),
                    checked = state.seriesRecap,
                    onCheckedChange = viewModel::setSeriesRecap,
                )
            }
        }
        item {
            SettingsCard(stringResource(R.string.library)) {
                PlaybackSettingRow(
                    title = stringResource(R.string.monthly_recap_setting),
                    description = stringResource(R.string.monthly_recap_setting_description),
                    checked = state.engagement.monthlyRecap,
                    onCheckedChange = viewModel::setMonthlyRecap,
                )
            }
        }
        item {
            SettingsCard(stringResource(R.string.player_sources)) {
                PlaybackSettingRow(
                    title = stringResource(R.string.source_fit_setting),
                    description = stringResource(R.string.source_fit_setting_description),
                    checked = state.sourceFit,
                    onCheckedChange = viewModel::setSourceFit,
                )
            }
        }
    }
}

/**
 * Settings → Notifications (MOB-SET-04). New-episode alerts are off by
 * default (MOB-SET-02); turning them on asks for the system permission
 * only now (MOB-PERM-01). When the system blocks Lamphaus, the row says so
 * and links to the app's notification settings; while battery optimization
 * holds the check back, a row asks Android to let it run (MOB-SET-05).
 */
@Composable
private fun SettingsNotificationsPage(state: AppUiState, viewModel: AppViewModel) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(notificationsAllowed(context)) }
    var restricted by remember { mutableStateOf(backgroundChecksRestricted(context)) }
    LifecycleResumeEffect(Unit) {
        allowed = notificationsAllowed(context)
        restricted = backgroundChecksRestricted(context)
        onPauseOrDispose {}
    }
    val enable = rememberEnableNewEpisodeAlerts { granted ->
        allowed = notificationsAllowed(context)
        viewModel.setNewEpisodeAlerts(granted)
    }
    SettingsPage(title = stringResource(R.string.notifications)) {
        item {
            SettingsCard(stringResource(R.string.notifications_series)) {
                PlaybackSettingRow(
                    title = stringResource(R.string.new_episodes_setting),
                    description = stringResource(R.string.new_episodes_setting_description),
                    checked = state.engagement.newEpisodeAlerts,
                    onCheckedChange = { on -> if (on) enable() else viewModel.setNewEpisodeAlerts(false) },
                )
                if (state.engagement.newEpisodeAlerts && !allowed) {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.notifications_blocked)) },
                        supportingContent = { Text(stringResource(R.string.notifications_blocked_description)) },
                        trailingContent = {
                            TextButton(onClick = { openAppNotificationSettings(context) }) {
                                Text(stringResource(R.string.open_settings))
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                } else if (state.engagement.newEpisodeAlerts && restricted) {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.new_episodes_background_restricted)) },
                        supportingContent = { Text(stringResource(R.string.new_episodes_background_restricted_description)) },
                        trailingContent = {
                            TextButton(onClick = { requestUnrestrictedBackground(context) }) {
                                Text(stringResource(R.string.allow))
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaybackSettingRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(description) },
        trailingContent = { Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled) },
        modifier = Modifier.semantics(mergeDescendants = true) {},
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
internal fun SettingsMenuList(sections: List<SettingsSection>, onSelect: (SettingsSection) -> Unit) {
    Column {
        sections.forEachIndexed { index, section ->
            if (index > 0) {
                HorizontalDivider(color = MobileTokens.hairline)
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(role = Role.Button) { onSelect(section) }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    section.icon,
                    contentDescription = null,
                    tint = MobileTokens.textMuted,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(Modifier.width(16.dp))
                Text(
                    stringResource(section.labelRes),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    LamphausIcons.ChevronRight,
                    contentDescription = null,
                    tint = MobileTokens.textMuted,
                )
            }
        }
    }
}

@Composable
private fun SettingsPage(title: String, content: LazyListScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        MobileScreenHeader(title)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = MobileTokens.spacingScreen,
                end = MobileTokens.spacingScreen,
                top = 8.dp,
                bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(MobileTokens.sectionGap),
            content = content,
        )
    }
}

@Composable
private fun SettingsProfilesPage(state: AppUiState, viewModel: AppViewModel) {
    SettingsPage(title = stringResource(R.string.profiles)) {
        item {
            SettingsCard(stringResource(R.string.profiles)) {
                state.profiles.forEachIndexed { index, profile ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                    ListItem(
                        headlineContent = { Text(profile.name) },
                        supportingContent = {
                            Text(stringResource(if (profile.kind == ProfileKind.CHILD) R.string.child_profile else R.string.adult_profile))
                        },
                        leadingContent = { Icon(LamphausIcons.User, null) },
                        trailingContent = {
                            TextButton(onClick = { viewModel.selectProfile(profile.id) }, enabled = state.activeProfileId != profile.id) {
                                Text(stringResource(if (state.activeProfileId == profile.id) R.string.active else R.string.switch_profile))
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                val kidsName = stringResource(R.string.kids_profile_name)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { viewModel.addProfile(kidsName, true) }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(LamphausIcons.Plus, null, tint = MobileTokens.accent)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.add_child_profile), color = MobileTokens.accent)
                }
            }
        }
    }
}

@Composable
private fun SettingsAddonsPage(state: AppUiState, viewModel: AppViewModel) {
    var providerUrl by rememberSaveable { mutableStateOf("") }
    SettingsPage(title = stringResource(R.string.addons)) {
        item {
            SettingsCard(stringResource(R.string.addons)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = providerUrl,
                        onValueChange = { providerUrl = it },
                        label = { Text(stringResource(R.string.addon_address)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = { viewModel.addProvider(providerUrl) },
                        enabled = providerUrl.isNotBlank(),
                    ) { Text(stringResource(R.string.install_addon)) }
                    OutlinedButton(
                        onClick = viewModel::refreshContent,
                        enabled = state.providers.isNotEmpty() && !state.refreshing,
                    ) {
                        Text(stringResource(R.string.refresh_catalogs))
                    }
                }
                state.providers.forEachIndexed { index, provider ->
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                    ListItem(
                        headlineContent = { Text(provider.displayName) },
                        supportingContent = {
                            Text(
                                stringResource(
                                    if (provider.sortOrder < 0) R.string.included_addon
                                    else if (provider.enabled) R.string.enabled
                                    else R.string.disabled,
                                ),
                            )
                        },
                        trailingContent = {
                            if (provider.sortOrder >= 0) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Switch(
                                        checked = provider.enabled,
                                        onCheckedChange = { viewModel.toggleProvider(provider.id, it) },
                                    )
                                    IconButton(onClick = { viewModel.removeProvider(provider.id) }) {
                                        Icon(
                                            LamphausIcons.Trash,
                                            contentDescription = stringResource(R.string.remove_provider_format, provider.displayName),
                                        )
                                    }
                                }
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                    if (index < state.providers.lastIndex) {
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsPairedDevicesPage(state: AppUiState, viewModel: AppViewModel) {
    var deviceToRevoke by remember { mutableStateOf<PairedDevice?>(null) }
    LaunchedEffect(Unit) { viewModel.loadDevices() }
    SettingsPage(title = stringResource(R.string.paired_devices)) {
        item {
            // Nuvio-compatible badges.json; its image badges decorate source cards.
            var badgeUrl by rememberSaveable { mutableStateOf("") }
            SettingsCard(stringResource(R.string.stream_badges)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = state.streamBadges?.let { rules ->
                            pluralStringResource(
                                R.plurals.stream_badges_status,
                                rules.enabledFilterCount,
                                rules.enabledFilterCount,
                                runCatching { java.net.URI(rules.sourceUrl).host }.getOrNull().orEmpty(),
                            )
                        } ?: stringResource(R.string.stream_badges_description),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = badgeUrl,
                        onValueChange = { badgeUrl = it },
                        label = { Text(stringResource(R.string.stream_badges_address)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { viewModel.importStreamBadges(badgeUrl) },
                            enabled = badgeUrl.trim().startsWith("https://", ignoreCase = true) && !state.streamBadgesImporting,
                        ) {
                            Text(stringResource(if (state.streamBadgesImporting) R.string.stream_badges_importing else R.string.stream_badges_import))
                        }
                        if (state.streamBadges != null) {
                            OutlinedButton(onClick = viewModel::removeStreamBadges) {
                                Text(stringResource(R.string.stream_badges_remove))
                            }
                        }
                    }
                }
            }
        }
        item {
            SettingsCard(stringResource(R.string.paired_devices)) {
                if (state.pairedDevices.isEmpty()) {
                    Text(
                        stringResource(R.string.no_paired_devices),
                        modifier = Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                state.pairedDevices.forEachIndexed { index, device ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                    ListItem(
                        headlineContent = { Text(device.label) },
                        supportingContent = { Text(device.createdAt?.take(10) ?: device.platform) },
                        leadingContent = { Icon(LamphausIcons.Tv, null) },
                        trailingContent = {
                            TextButton(onClick = {
                                deviceToRevoke = device
                            }) { Text(stringResource(R.string.disconnect)) }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
        }
    }
    deviceToRevoke?.let { device ->
        AlertDialog(
            onDismissRequest = { deviceToRevoke = null },
            title = { Text(stringResource(R.string.disconnect_title)) },
            text = { Text(stringResource(R.string.disconnect_body_format, device.label)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.revokeDevice(device.id, device.label)
                    deviceToRevoke = null
                }) {
                    Text(stringResource(R.string.disconnect), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deviceToRevoke = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun SettingsSpoilerPage(state: AppUiState, viewModel: AppViewModel) {
    SettingsPage(title = stringResource(R.string.spoiler_protection)) {
        item {
            SettingsCard(stringResource(R.string.spoiler_protection)) {
                Text(
                    stringResource(R.string.spoiler_protection_description),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                ListItem(
                    headlineContent = { Text(stringResource(R.string.protect_spoilers)) },
                    supportingContent = { Text(stringResource(R.string.spoiler_protection_description)) },
                    leadingContent = { Icon(LamphausIcons.Eye, null) },
                    trailingContent = {
                        Switch(
                            checked = state.spoilerProtection.enabled,
                            onCheckedChange = {
                                viewModel.setSpoilerProtection(state.spoilerProtection.copy(enabled = it))
                            },
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                ListItem(
                    headlineContent = { Text(stringResource(R.string.blur_episode_artwork)) },
                    supportingContent = { Text(stringResource(R.string.blur_episode_artwork_description)) },
                    trailingContent = {
                        Switch(
                            checked = state.spoilerProtection.blurEpisodeArtwork,
                            enabled = state.spoilerProtection.enabled,
                            onCheckedChange = {
                                viewModel.setSpoilerProtection(state.spoilerProtection.copy(blurEpisodeArtwork = it))
                            },
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                ListItem(
                    headlineContent = { Text(stringResource(R.string.blur_episode_synopsis)) },
                    supportingContent = { Text(stringResource(R.string.blur_episode_synopsis_description)) },
                    trailingContent = {
                        Switch(
                            checked = state.spoilerProtection.blurEpisodeSynopsis,
                            enabled = state.spoilerProtection.enabled,
                            onCheckedChange = {
                                viewModel.setSpoilerProtection(state.spoilerProtection.copy(blurEpisodeSynopsis = it))
                            },
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
        }
    }
}



/**
 * Keys the viewer brings: artwork providers (TMDB, Fanart.tv; on this device
 * or with the account) and, with the cloud, account-wide integrations such as
 * Seekr seek previews (PLY-SEEK-01). One page, as on TV. Saved keys are never
 * shown again (SHR-PROD-06).
 */
@Composable
private fun SettingsIntegrationsPage(state: AppUiState, viewModel: AppViewModel) {
    var artworkKeys by rememberSaveable { mutableStateOf<Map<String, String>>(emptyMap()) }
    var pendingArtworkStorageMode by remember { mutableStateOf<Boolean?>(null) }

    var seekrKey by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(state.account) { viewModel.refreshIntegrations() }
    val seekr = state.integrations.firstOrNull { it.integration == SEEKR_INTEGRATION }
    val connected = seekr?.connected == true
    SettingsPage(title = stringResource(R.string.integrations)) {
        item {
            SettingsCard(stringResource(R.string.artwork)) {
                Text(
                    stringResource(R.string.artwork_settings_description),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                ListItem(
                    headlineContent = { Text(stringResource(R.string.local_only_artwork_keys)) },
                    supportingContent = { Text(stringResource(R.string.local_only_artwork_keys_description)) },
                    trailingContent = {
                        Switch(
                            checked = state.localOnlyArtworkKeys,
                            onCheckedChange = { pendingArtworkStorageMode = it },
                            enabled = !state.artworkStorageModeChanging,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                if (state.artworkProviders.isEmpty() && state.artworkProviderCatalogError != null) {
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(state.artworkProviderCatalogError, color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = viewModel::refreshArtworkKeyStatus) {
                            Text("Retry")
                        }
                    }
                }
            }
        }
        uniqueItems(state.artworkProviders, key = { it.provider.value }) { provider ->
            val providerId = provider.provider
            val providerName = provider.displayName
            val apiKey = artworkKeys[providerId.value].orEmpty()
            val failure = state.lastArtworkLookupFailures[providerId]?.let {
                DateUtils.getRelativeTimeSpanString(
                    it,
                    System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS,
                ).toString()
            }
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(MobileTokens.radiusSection),
                colors = CardDefaults.cardColors(containerColor = MobileTokens.surface),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(providerName, style = MaterialTheme.typography.titleLarge)
                    if (!provider.enabled) {
                        Text("This provider is no longer available. You can remove its saved key.")
                        if (provider.configured) {
                            OutlinedButton(
                                onClick = { viewModel.deleteArtworkKey(providerId) },
                                enabled = !state.artworkStorageModeChanging,
                            ) {
                                Text(stringResource(R.string.remove_artwork_key))
                            }
                        }
                    } else {
                        Text(provider.purpose, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(
                            onClick = { viewModel.openArtworkProviderKeyPage(providerId) },
                            modifier = Modifier.sizeIn(minHeight = 48.dp),
                        ) {
                            Text(stringResource(R.string.artwork_get_key, providerName))
                        }
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { value -> artworkKeys = artworkKeys + (providerId.value to value) },
                            label = { Text(stringResource(R.string.artwork_api_key)) },
                            placeholder = { Text(stringResource(R.string.artwork_api_key_placeholder)) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        TextButton(
                            onClick = { viewModel.reportMessage(provider.helpText) },
                            modifier = Modifier.sizeIn(minHeight = 48.dp),
                        ) {
                            Text(stringResource(R.string.artwork_get_help))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = {
                                    viewModel.saveArtworkKey(providerId, apiKey)
                                    artworkKeys = artworkKeys - providerId.value
                                },
                                enabled = !state.artworkStorageModeChanging && apiKey.isNotBlank(),
                            ) {
                                Text(stringResource(R.string.save_artwork_key))
                            }
                            if (provider.configured) {
                                OutlinedButton(
                                    onClick = { viewModel.deleteArtworkKey(providerId) },
                                    enabled = !state.artworkStorageModeChanging,
                                ) {
                                    Text(stringResource(R.string.remove_artwork_key))
                                }
                            }
                        }
                        Text(
                            when {
                                state.artworkKeyStatusLoading -> stringResource(R.string.artwork_key_loading, providerName)
                                provider.configured -> stringResource(R.string.artwork_key_active, providerName)
                                else -> stringResource(R.string.artwork_key_not_configured, providerName)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        failure?.let {
                            Text(
                                stringResource(R.string.artwork_key_last_lookup_failed, it),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
        if (com.lamphaus.app.BuildConfig.CLOUD_CONFIGURED) {
            if (state.account !is AccountState.SignedIn) {
                item {
                    Text(
                        stringResource(R.string.integrations_sign_in_required),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                return@SettingsPage
            }
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(MobileTokens.radiusSection),
                    colors = CardDefaults.cardColors(containerColor = MobileTokens.surface),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            stringResource(R.string.seekr_integration_title),
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            stringResource(R.string.seekr_integration_description),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = when {
                                state.integrationsLoading -> stringResource(R.string.integration_status_checking)
                                seekr == null -> stringResource(R.string.integration_not_connected)
                                seekr.valid == false -> stringResource(R.string.integration_key_rejected)
                                connected -> stringResource(R.string.integration_connected)
                                else -> stringResource(R.string.integration_not_connected)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        seekrLimitLines(seekr).forEach { line ->
                            Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OutlinedTextField(
                            value = seekrKey,
                            onValueChange = { seekrKey = it },
                            label = { Text(stringResource(R.string.integration_api_key)) },
                            placeholder = { Text(stringResource(R.string.integration_api_key_placeholder)) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = {
                                    viewModel.saveIntegrationCredential(SEEKR_INTEGRATION, seekrKey)
                                    seekrKey = ""
                                },
                                enabled = seekrKey.isNotBlank(),
                            ) {
                                Text(
                                    stringResource(
                                        if (connected) R.string.integration_replace_key else R.string.integration_connect,
                                    ),
                                )
                            }
                            if (connected) {
                                OutlinedButton(onClick = { viewModel.removeIntegration(SEEKR_INTEGRATION) }) {
                                    Text(stringResource(R.string.integration_remove))
                                }
                            }
                        }
                        if (connected) {
                            Text(
                                stringResource(R.string.seekr_integration_limited),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            if (state.integrationsFailed) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.integrations_load_failed), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { viewModel.refreshIntegrations() }) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                }
            }

        }
    }
    pendingArtworkStorageMode?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingArtworkStorageMode = null },
            title = {
                Text(
                    stringResource(
                        if (target) R.string.artwork_storage_enable_title
                        else R.string.artwork_storage_disable_title,
                    ),
                )
            },
            text = {
                Text(
                    stringResource(
                        if (target) R.string.artwork_storage_enable_body
                        else R.string.artwork_storage_disable_body,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingArtworkStorageMode = null
                    viewModel.changeArtworkKeyStorageMode(target)
                }) {
                    Text(stringResource(R.string.delete_keys_and_switch), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingArtworkStorageMode = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun SettingsPrivacyPage(state: AppUiState, viewModel: AppViewModel) {
    SettingsPage(title = stringResource(R.string.privacy)) {
        item {
            SettingsCard(stringResource(R.string.privacy)) {
                ConsentRow(
                    stringResource(R.string.crash_reports),
                    stringResource(R.string.crash_reports_description),
                    state.diagnostics.crashReports,
                ) {
                    viewModel.setDiagnostics(state.diagnostics.copy(crashReports = it))
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                ConsentRow(
                    stringResource(R.string.performance_metrics),
                    stringResource(R.string.performance_metrics_description),
                    state.diagnostics.performanceMetrics,
                ) {
                    viewModel.setDiagnostics(state.diagnostics.copy(performanceMetrics = it))
                }
                Text(
                    stringResource(R.string.diagnostics_explanation),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SettingsAccountPage(state: AppUiState, viewModel: AppViewModel) {
    var deleteAccountOpen by remember { mutableStateOf(false) }
    SettingsPage(title = stringResource(R.string.account)) {
        item {
            SettingsCard(stringResource(R.string.account)) {
                Text(
                    stringResource(R.string.delete_account_explanation),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MobileTokens.hairline)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { deleteAccountOpen = true }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.delete_account),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
    if (deleteAccountOpen) {
        AlertDialog(
            onDismissRequest = { deleteAccountOpen = false },
            title = { Text(stringResource(R.string.delete_account)) },
            text = { Text(stringResource(R.string.delete_account_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    deleteAccountOpen = false
                    viewModel.deleteAccount()
                }) {
                    Text(stringResource(R.string.delete_account), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteAccountOpen = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun SettingsCard(
    title: String,
    modifier: Modifier = Modifier,
    /** Non-null makes the group collapsible from its heading, starting collapsed when true (MOB-SET-04). */
    collapsedByDefault: Boolean? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (collapsedByDefault == null) {
        Column(modifier = modifier) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            Spacer(Modifier.height(10.dp))
            SettingsCardBody(content)
        }
        return
    }
    var expanded by androidx.compose.runtime.saveable.rememberSaveable(title) { mutableStateOf(!collapsedByDefault) }
    val reducedMotion = com.lamphaus.app.ui.rememberReducedMotion()
    val turn by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(if (reducedMotion) 0 else 200),
        label = "settings group chevron",
    )
    val state = stringResource(if (expanded) R.string.settings_group_expanded else R.string.settings_group_collapsed)
    Column(modifier = modifier) {
        Row(
            Modifier
                .fillMaxWidth()
                .sizeIn(minHeight = 48.dp)
                .clip(RoundedCornerShape(MobileTokens.radiusCard))
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics(mergeDescendants = true) {
                    heading()
                    stateDescription = state
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Icon(
                LamphausIcons.ChevronDown,
                contentDescription = null,
                tint = MobileTokens.textMuted,
                modifier = Modifier.rotate(turn),
            )
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = expanded,
            enter = androidx.compose.animation.expandVertically(tween(if (reducedMotion) 0 else 200)) +
                fadeIn(tween(if (reducedMotion) 0 else 200)),
            exit = androidx.compose.animation.shrinkVertically(tween(if (reducedMotion) 0 else 160)) +
                fadeOut(tween(if (reducedMotion) 0 else 160)),
        ) {
            Column {
                Spacer(Modifier.height(10.dp))
                SettingsCardBody(content)
            }
        }
    }
}

@Composable
private fun SettingsCardBody(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(MobileTokens.radiusSection))
            .background(MobileTokens.surfaceRaised),
        content = content,
    )
}

@Composable
private fun ConsentRow(title: String, supporting: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(supporting) },
        trailingContent = { Switch(checked, onChecked) },
        modifier = Modifier.sizeIn(minHeight = 48.dp).semantics(mergeDescendants = true) {},
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/**
 * Updates section (plan §4, MOB-SET-03/04/06). Secondary navigation entry for
 * manual checks, channel choice (beta vs stable-only, no downgrade), and
 * check status. Failures stay local with retry (SHR-PROD-04).
 */
@Composable
private fun SettingsUpdatesPage(updateViewModel: com.lamphaus.app.update.UpdateViewModel?) {
    val collected: androidx.compose.runtime.State<com.lamphaus.app.update.UpdateUiState>? =
        if (updateViewModel != null) {
            updateViewModel.state.collectAsStateWithLifecycle()
        } else {
            null
        }
    val updateState = collected?.value ?: com.lamphaus.app.update.UpdateUiState()
    var channel by androidx.compose.runtime.remember(updateViewModel) {
        androidx.compose.runtime.mutableStateOf(
            updateViewModel?.channel() ?: com.lamphaus.app.update.UpdateChannel.BETA,
        )
    }
    SettingsPage(title = stringResource(R.string.update_check)) {
        item {
            SettingsCard(title = stringResource(R.string.update_channel_beta)) {
                Text(
                    stringResource(R.string.update_channel_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                UpdateChannelOption(
                    label = stringResource(R.string.update_channel_beta),
                    selected = channel == com.lamphaus.app.update.UpdateChannel.BETA,
                    onClick = {
                        channel = com.lamphaus.app.update.UpdateChannel.BETA
                        updateViewModel?.setChannel(channel)
                    },
                )
                UpdateChannelOption(
                    label = stringResource(R.string.update_channel_stable),
                    selected = channel == com.lamphaus.app.update.UpdateChannel.STABLE,
                    onClick = {
                        channel = com.lamphaus.app.update.UpdateChannel.STABLE
                        updateViewModel?.setChannel(channel)
                    },
                )
            }
        }
        item {
            SettingsCard(title = stringResource(R.string.update_check)) {
                val status = when (updateState.phase) {
                    com.lamphaus.app.update.UpdatePhase.UpToDate ->
                        stringResource(R.string.update_up_to_date)
                    com.lamphaus.app.update.UpdatePhase.CheckFailed ->
                        stringResource(R.string.update_check_failed)
                    com.lamphaus.app.update.UpdatePhase.NoCompatible ->
                        stringResource(R.string.update_no_compatible)
                    com.lamphaus.app.update.UpdatePhase.WaitingForStable ->
                        stringResource(R.string.update_waiting_stable)
                    com.lamphaus.app.update.UpdatePhase.Checking ->
                        stringResource(R.string.loading)
                    else -> null
                }
                if (status != null) {
                    Text(
                        status,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                Button(
                    onClick = { updateViewModel?.checkManual() },
                    enabled = updateViewModel != null &&
                        updateState.phase != com.lamphaus.app.update.UpdatePhase.Checking,
                    modifier = Modifier.padding(16.dp).height(48.dp).fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.update_check))
                }
            }
        }
    }
}

@Composable
private fun UpdateChannelOption(label: String, selected: Boolean, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        trailingContent = { RadioButton(selected = selected, onClick = onClick) },
        modifier = Modifier
            .sizeIn(minHeight = 48.dp)
            .clickable(role = Role.Button, onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}
