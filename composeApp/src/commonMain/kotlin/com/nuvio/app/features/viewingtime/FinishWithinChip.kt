package com.nuvio.app.features.viewingtime

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nuvio.app.core.ui.NuvioDropdownChip
import com.nuvio.app.core.ui.NuvioDropdownOption
import com.nuvio.app.core.ui.TopOfPageFilterFocusGroup
import com.nuvio.app.features.downloads.formatTimeLeft
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun FinishWithinChip(
    minutes: Int?,
    onSelected: (Int?) -> Unit,
    modifier: Modifier = Modifier,
    focusGroupKey: String = TopOfPageFilterFocusGroup,
) {
    val title = stringResource(Res.string.finish_within_title)
    NuvioDropdownChip(
        title = title,
        label = if (minutes == null) title else stringResource(Res.string.finish_within_selected, minutes),
        selectedKey = minutes?.toString().orEmpty(),
        options = listOf(NuvioDropdownOption("", stringResource(Res.string.finish_within_off))) +
            listOf(30, 60, 120).map { NuvioDropdownOption(it.toString(), stringResource(Res.string.finish_within_minutes, it)) },
        onSelected = { onSelected(it.key.toIntOrNull()) },
        modifier = modifier,
        focusGroupKey = focusGroupKey,
    )
}

@Composable
internal fun finishTimeText(remainingMs: Long?): String = when {
    remainingMs == null -> stringResource(Res.string.finish_within_unknown)
    remainingMs == 0L -> stringResource(Res.string.home_continue_watching_minutes_left, 0)
    else -> {
        // Round up so a few extra seconds never look shorter than the selected limit.
        val minutes = remainingMs / 60_000L + if (remainingMs % 60_000L > 0L) 1L else 0L
        formatTimeLeft(minutes.coerceAtMost(Long.MAX_VALUE / 60_000L) * 60_000L)
    }
}

@Composable
internal fun FinishTimeLabel(remainingMs: Long?) {
    Text(text = finishTimeText(remainingMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
