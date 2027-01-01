package it.fast4x.rimusic.ui.screens.searchresult

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.kreate.android.R
import io.ktor.client.plugins.ResponseException
import it.fast4x.rimusic.typography
import it.fast4x.rimusic.ui.components.themed.SecondaryTextButton
import it.fast4x.rimusic.utils.center
import it.fast4x.rimusic.utils.secondary

/** Takes the place of the loading placeholders when a page could not be loaded. */
@Composable
fun LoadError(error: Throwable, onRetry: () -> Unit) {
    val status = (error as? ResponseException)?.response?.status?.value

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 32.dp)
            .fillMaxWidth()
    ) {
        BasicText(
            text = stringResource(R.string.an_error_has_occurred) + status?.let { " (HTTP $it)" }.orEmpty(),
            style = typography().xs.secondary.center
        )
        SecondaryTextButton(text = stringResource(R.string.retry), onClick = onRetry)
    }
}
