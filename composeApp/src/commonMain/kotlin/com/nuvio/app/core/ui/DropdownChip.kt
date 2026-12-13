package com.nuvio.app.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerFocusZone
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.controller.LocalControllerModalOverlayToken
import com.nuvio.app.controller.controllerFocusable
import com.nuvio.app.isDesktop
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Focus group of filter chips that sit at the top of a page. */
const val TopOfPageFilterFocusGroup = "discover_filters"

data class NuvioDropdownOption(
    val key: String,
    val label: String,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NuvioDropdownChip(
    title: String,
    label: String,
    selectedKey: String?,
    options: List<NuvioDropdownOption>,
    enabled: Boolean = true,
    onSelected: (NuvioDropdownOption) -> Unit,
    modifier: Modifier = Modifier,
    focusId: String? = null,
    fillWidth: Boolean = false,
    /**
     * The focus group of the chip. The default group belongs to filters at the top of a page:
     * focusing one scrolls the page back to its top. A chip further down a page needs its own.
     */
    focusGroupKey: String = TopOfPageFilterFocusGroup,
) {
    val tokens = MaterialTheme.nuvio
    var isSheetVisible by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val coroutineScope = rememberCoroutineScope()

    Box(modifier = modifier) {
        Row(
            modifier = (if (fillWidth) Modifier.fillMaxWidth() else Modifier)
                .clip(tokens.shapes.compactCard)
                .background(tokens.colors.surface)
                .then(
                    if (enabled) {
                        Modifier
                            .nuvioFocusBorder(tokens.shapes.compactCard)
                            .clickable { isSheetVisible = true }
                            .controllerFocusable(
                                id = focusId ?: "dropdown_chip_$title",
                                zone = ControllerFocusZone.Content,
                                groupKey = focusGroupKey,
                                enabled = enabled,
                                selectLabel = label,
                                onSelect = { isSheetVisible = true },
                            )
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = NuvioTokens.Space.s12, vertical = tokens.components.chipVerticalPadding),
            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s6),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (enabled) tokens.colors.textPrimary else tokens.colors.textDisabled,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (fillWidth) Modifier.weight(1f) else Modifier,
            )
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier.size(NuvioTokens.Icon.sm + NuvioTokens.Space.s2),
                tint = if (enabled) tokens.colors.textMuted else tokens.colors.borderDefault,
            )
        }

        if (isDesktop) {
            val dropdownOverlayToken = remember { Any() }
            DropdownMenu(
                expanded = isSheetVisible,
                onDismissRequest = { isSheetVisible = false },
                modifier = Modifier.platformTouchScroll().widthIn(min = 180.dp, max = 360.dp),
                containerColor = tokens.colors.surfacePopover,
                shape = tokens.shapes.compactCard,
            ) {
                val menuFocusManager = LocalFocusManager.current
                DisposableEffect(menuFocusManager) {
                    ComposePopupFocus.push(menuFocusManager)
                    onDispose { ComposePopupFocus.pop(menuFocusManager) }
                }
                CompositionLocalProvider(LocalControllerModalOverlayToken provides dropdownOverlayToken) {
                    Column(
                        modifier = Modifier.onFocusChanged {
                            ComposePopupFocus.setFocused(menuFocusManager, it.hasFocus)
                        },
                    ) {
                        options.forEachIndexed { index, option ->
                            DropdownMenuItem(
                                modifier = Modifier.nuvioFocusBorder(MaterialTheme.shapes.small).controllerFocusable(
                                    id = "dropdown_item_$index",
                                    zone = ControllerFocusZone.Overlay,
                                    groupKey = "dropdown_items",
                                    selectLabel = option.label,
                                    onSelect = {
                                        onSelected(option)
                                        isSheetVisible = false
                                    },
                                ),
                                text = {
                                    Text(
                                        text = option.label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                trailingIcon = {
                                    if (option.key == selectedKey) {
                                        Icon(
                                            imageVector = Icons.Rounded.Check,
                                            contentDescription = null,
                                            tint = tokens.colors.accent,
                                            modifier = Modifier.size(tokens.icons.md),
                                        )
                                    }
                                },
                                onClick = {
                                    onSelected(option)
                                    isSheetVisible = false
                                },
                            )
                        }
                    }
                }
            }

            if (isSheetVisible) {
                DisposableEffect(dropdownOverlayToken) {
                    ControllerFocusEngine.pushModalOverlay(
                        token = dropdownOverlayToken,
                        onBack = {
                            isSheetVisible = false
                            true
                        },
                    )
                    onDispose { ControllerFocusEngine.popModalOverlay(dropdownOverlayToken) }
                }
                PlatformBackHandler(enabled = true) {
                    isSheetVisible = false
                }
                LaunchedEffect(isSheetVisible, options) {
                    if (!ControllerManager.isNavigationActive.value) return@LaunchedEffect
                    delay(120)
                    if (!ControllerFocusEngine.isTopModalOverlay(dropdownOverlayToken)) return@LaunchedEffect
                    if (ControllerFocusEngine.isYieldedToCompose || ComposePopupFocus.hasActiveFocus) return@LaunchedEffect
                    val selectedIndex = options.indexOfFirst { it.key == selectedKey }.coerceAtLeast(0)
                    ControllerFocusEngine.requestFocus("dropdown_item_$selectedIndex", triggerScroll = false)
                }
            }
        }
    }

    if (isSheetVisible && !isDesktop) {
        NuvioDropdownOptionsSheet(
            title = title,
            options = options,
            selectedKey = selectedKey,
            sheetState = sheetState,
            onDismiss = {
                coroutineScope.launch {
                    dismissNuvioBottomSheet(
                        sheetState = sheetState,
                        onDismiss = { isSheetVisible = false },
                    )
                }
            },
            onSelected = { option ->
                onSelected(option)
                coroutineScope.launch {
                    dismissNuvioBottomSheet(
                        sheetState = sheetState,
                        onDismiss = { isSheetVisible = false },
                    )
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NuvioDropdownOptionsSheet(
    title: String,
    options: List<NuvioDropdownOption>,
    selectedKey: String?,
    sheetState: SheetState,
    onDismiss: () -> Unit,
    onSelected: (NuvioDropdownOption) -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    NuvioModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = nuvioSafeBottomPadding(tokens.spacing.screenHorizontal)),
        ) {
            Text(
                text = title,
                modifier = Modifier.padding(horizontal = tokens.spacing.screenHorizontal, vertical = NuvioTokens.Space.s14),
                style = MaterialTheme.typography.titleLarge,
                color = tokens.colors.textPrimary,
            )
            NuvioBottomSheetDivider()
            val listState = rememberLazyListState()
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = tokens.breakpoints.largePhone)
                    .nuvioDesktopDragScroll(listState, Orientation.Vertical),
            ) {
                items(options) { option ->
                    NuvioBottomSheetActionRow(
                        title = option.label,
                        onClick = { onSelected(option) },
                        selected = option.key == selectedKey,
                        trailingContent = {
                            if (option.key == selectedKey) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = tokens.colors.accent,
                                    modifier = Modifier.size(tokens.icons.md),
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}
