package com.music.bitchord.ui.screens

import com.music.bitchord.ui.icons.SfIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.components.expressiveSegmentShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.model.Account
import com.music.bitchord.data.settings.AppSettings

@Composable
fun AccountAndScrobblingScreen(
    signedIn: Boolean,
    account: Account?,
    channelName: String?,
    onSignIn: () -> Unit,
    onSwitchChannel: () -> Unit,
    onSignOut: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val youtubePremiumAudio by AppSettings.youtubePremiumAudio.collectAsStateWithLifecycle()
    val cardColor = MaterialTheme.colorScheme.surfaceVariant
    val totalCards = if (signedIn) 4 else 1

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        SettingsPageTitle(stringResource(R.string.account_integrations))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = GROUP_INSET),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(expressiveSegmentShape(0, totalCards))
                    .background(cardColor),
            ) {
                AccountCard(
                    signedIn = signedIn,
                    account = account,
                    onSignIn = onSignIn,
                    onClick = onSwitchChannel,
                    grouped = true,
                )
            }
            if (signedIn) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(expressiveSegmentShape(1, totalCards))
                        .background(cardColor),
                ) {
                    SettingsRow(
                        icon = SfIcons.SwitchAccount,
                        title = stringResource(R.string.listen_as),
                        subtitle = channelName ?: stringResource(R.string.default_youtube_profile),
                        onClick = onSwitchChannel,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(expressiveSegmentShape(2, totalCards))
                        .background(cardColor),
                ) {
                    SettingsRow(
                        icon = SfIcons.AutoAwesome,
                        title = stringResource(R.string.youtube_premium_audio),
                        subtitle = stringResource(R.string.youtube_premium_audio_subtitle),
                        trailing = {
                            IosSwitch(
                                checked = youtubePremiumAudio,
                                onCheckedChange = AppSettings::setYoutubePremiumAudio,
                            )
                        },
                        onClick = { AppSettings.setYoutubePremiumAudio(!youtubePremiumAudio) },
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(expressiveSegmentShape(3, totalCards))
                        .background(cardColor),
                ) {
                    DestructiveRow(label = stringResource(R.string.sign_out), onClick = onSignOut)
                }
            }
        }
        if (signedIn) {
            SettingsSectionFooter(stringResource(R.string.account_profiles_help))
        }

        Spacer(Modifier.height(24.dp))
    }
}
