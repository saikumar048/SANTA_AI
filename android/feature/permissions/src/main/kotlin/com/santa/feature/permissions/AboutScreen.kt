package com.santa.feature.permissions

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.santa.core.ui.SubScreen

/** Information only. The microphone is asked for on the chat screen, when first used. */
@Composable
fun AboutScreen(versionName: String, onBack: () -> Unit) {
    SubScreen(stringResource(R.string.about_title), onBack) {
        Text(stringResource(R.string.about_body))
        Text(stringResource(R.string.about_version, versionName), style = MaterialTheme.typography.bodySmall)
        Heading(R.string.about_data_title)
        Text(stringResource(R.string.about_data_body))
        Heading(R.string.about_now_title)
        Text(stringResource(R.string.about_internet))
        Text(stringResource(R.string.about_mic))
        Heading(R.string.about_later_title)
        Text(stringResource(R.string.about_later_body))
        Text(stringResource(R.string.about_alarms))
        Text(stringResource(R.string.about_notifications))
    }
}

@Composable
private fun Heading(text: Int) = Text(stringResource(text), style = MaterialTheme.typography.titleMedium)
