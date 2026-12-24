package com.princeyadav.grayout.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.indication
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.princeyadav.grayout.data.AppIconCache
import com.princeyadav.grayout.model.AppCategory
import com.princeyadav.grayout.model.AppInfo
import com.princeyadav.grayout.ui.components.GrayoutCard
import com.princeyadav.grayout.ui.components.GrayoutToggle
import com.princeyadav.grayout.ui.components.HapticAction
import com.princeyadav.grayout.ui.components.SectionLabel
import com.princeyadav.grayout.ui.components.performHaptic
import com.princeyadav.grayout.ui.theme.GrayoutMotion
import com.princeyadav.grayout.ui.theme.GrayoutTheme
import com.princeyadav.grayout.viewmodel.BulkExclusion
import com.princeyadav.grayout.viewmodel.ExclusionListState

@Composable
fun ExclusionListScreen(
    state: ExclusionListState,
    icons: AppIconCache,
    pendingUndo: BulkExclusion?,
    isUsageAccessGranted: Boolean,
    onToggle: (String) -> Unit,
    onSelectCategory: (AppCategory?) -> Unit,
    onExcludeAll: () -> Unit,
    onUndo: (BulkExclusion) -> Unit,
    onUndoDismissed: (BulkExclusion) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onOpenUsageAccessSettings: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = GrayoutTheme.colors
    val typography = GrayoutTheme.typography
    val dimens = GrayoutTheme.dimens
    val searchQuery = state.searchQuery
    val selectedCategory = state.selectedCategory

    val focusManager = LocalFocusManager.current
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(pendingUndo) {
        val op = pendingUndo ?: return@LaunchedEffect
        val count = op.packages.size
        val result = snackbarHostState.showSnackbar(
            message = if (count == 1) "1 app kept in color" else "$count apps kept in color",
            actionLabel = "Undo",
            duration = SnackbarDuration.Short,
        )
        // Pass the captured op: the view model ignores it if a newer Exclude all replaced it.
        if (result == SnackbarResult.ActionPerformed) onUndo(op) else onUndoDismissed(op)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg)
            // Keep the results above the keyboard. [modifier] already leaves room for the navigation bar.
            .consumeWindowInsets(WindowInsets.navigationBars)
            .imePadding(),
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = dimens.screenPad),
        ) {
            item {
                Spacer(modifier = Modifier.height(dimens.sectionGap))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .sizeIn(minWidth = dimens.minTouch, minHeight = dimens.minTouch)
                            .size(dimens.minTouch)
                            .background(colors.surface, RoundedCornerShape(dimens.radiusFull))
                            .border(1.dp, colors.border, RoundedCornerShape(dimens.radiusFull))
                            .clip(RoundedCornerShape(dimens.radiusFull))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onBack() },
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = colors.textMuted,
                            modifier = Modifier.size(dimens.iconMd),
                        )
                    }

                    Spacer(modifier = Modifier.width(dimens.cardGap))

                    Text(
                        text = "Kept in color",
                        style = typography.headingMedium,
                        color = colors.text,
                        modifier = Modifier.semantics { heading() },
                    )
                }

                Spacer(modifier = Modifier.height(dimens.sectionGap))
            }

            if (!isUsageAccessGranted) {
                item {
                    GrayoutCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(dimens.cardPad)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(dimens.tightGap),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Warning,
                                    contentDescription = null,
                                    tint = colors.warning,
                                    modifier = Modifier.size(dimens.iconSm),
                                )
                                Text(
                                    text = "Usage access is off",
                                    style = typography.bodyMedium,
                                    color = colors.warning,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                            }
                            Text(
                                text = "Pick apps now. They work once access is on.",
                                style = typography.bodyRegular,
                                color = colors.textMuted,
                            )

                            Spacer(modifier = Modifier.height(dimens.microGap))

                            PillButton(label = "Allow usage access", onClick = onOpenUsageAccessSettings)
                        }
                    }

                    Spacer(modifier = Modifier.height(dimens.tightGap))
                }
            }

            item {
                var isFocused by remember { mutableStateOf(false) }

                BasicTextField(
                    value = searchQuery,
                    onValueChange = onSearchQueryChange,
                    singleLine = true,
                    textStyle = typography.bodyLarge.copy(color = colors.text),
                    cursorBrush = SolidColor(colors.text),
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    colors.bg,
                                    RoundedCornerShape(dimens.radiusSm),
                                )
                                .border(
                                    width = if (isFocused) dimens.borderThick else 1.dp,
                                    color = if (isFocused) colors.text else colors.controlOutline,
                                    shape = RoundedCornerShape(dimens.radiusSm),
                                )
                                .padding(horizontal = dimens.cardPad),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.heightIn(min = dimens.minTouch),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Search,
                                    contentDescription = null,
                                    tint = colors.textMuted,
                                    modifier = Modifier.size(dimens.iconMd),
                                )
                                Spacer(modifier = Modifier.width(dimens.tightGap))
                                Box(modifier = Modifier.weight(1f)) {
                                    if (searchQuery.isEmpty()) {
                                        Text(
                                            text = "Search apps",
                                            style = typography.bodyLarge,
                                            color = colors.textMuted,
                                        )
                                    }
                                    innerTextField()
                                }

                                if (searchQuery.isNotEmpty()) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .size(dimens.iconButton)
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = null,
                                            ) { onSearchQueryChange("") },
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Close,
                                            contentDescription = "Clear search",
                                            tint = colors.textMuted,
                                            modifier = Modifier.size(dimens.iconMd),
                                        )
                                    }
                                }
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { isFocused = it.isFocused },
                )

                // The chips below sit centered in a 48dp touch target, so a small gap still reads as one.
                Spacer(modifier = Modifier.height(dimens.microGap))
            }

            if (state.categoryCounts.isNotEmpty()) {
                item(key = "category_chips") {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(dimens.tightGap),
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .selectableGroup(),
                    ) {
                        CategoryChip(
                            label = "All",
                            count = null,
                            isActive = selectedCategory == null,
                            onClick = { onSelectCategory(null) },
                        )
                        state.categoryCounts.forEach { (category, count) ->
                            CategoryChip(
                                label = category.label,
                                // A count of 1 adds nothing; show it only from 2 up.
                                count = count.takeIf { it > 1 },
                                isActive = selectedCategory == category,
                                onClick = { onSelectCategory(category) },
                            )
                        }
                    }
                }
            }

            if (state.apps == null) {
                item(key = "header_loading") {
                    // Leaves room for the chips, so the rows do not move when the list arrives.
                    Spacer(modifier = Modifier.height(dimens.minTouch))
                    SectionHeader(text = "Loading apps")
                }
                items(LOADING_ROWS) { LoadingRow() }
            } else if (state.visibleApps.isEmpty() && searchQuery.isNotEmpty()) {
                item {
                    Spacer(modifier = Modifier.height(dimens.sectionGap))
                    Text(
                        text = "No apps match \"$searchQuery\"",
                        style = typography.bodyMedium,
                        color = colors.textMuted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = dimens.cardPad, vertical = dimens.cardPad),
                    )
                    if (selectedCategory != null) {
                        CategoryHint(Modifier.fillMaxWidth(), TextAlign.Center)
                    }
                }
            } else if (selectedCategory != null) {
                item(key = "header_category") {
                    SectionHeader(
                        text = "${selectedCategory.label.uppercase()} · ${state.visibleApps.size}",
                    ) {
                        ExcludeAllPill(
                            categoryLabel = selectedCategory.label,
                            allExcluded = state.otherApps.isEmpty(),
                            onClick = {
                                // Close the keyboard so the Undo snackbar is not hidden behind it.
                                focusManager.clearFocus()
                                onExcludeAll()
                            },
                        )
                    }
                }

                appRows("cat_", state.visibleApps, icons, onToggle, paused = !isUsageAccessGranted)

                item(key = "category_hint") { CategoryHint(Modifier.padding(top = dimens.tightGap)) }
            } else {
                if (state.excludedApps.isNotEmpty()) {
                    item(key = "header_excluded") {
                        SectionHeader(text = "Kept in color · ${state.excludedApps.size}")
                    }

                    appRows("ex_", state.excludedApps, icons, onToggle, paused = !isUsageAccessGranted)
                }

                if (state.otherApps.isNotEmpty()) {
                    item(key = "header_all") {
                        SectionHeader(text = "ALL APPS · ${state.otherApps.size}")
                    }

                    appRows("all_", state.otherApps, icons, onToggle, paused = !isUsageAccessGranted)
                }
            }

            item {
                Spacer(modifier = Modifier.height(dimens.sectionGap))
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = dimens.screenPad, vertical = dimens.sectionGap),
        ) { data -> UndoSnackbar(data) }
    }
}

/** Search is ANDed with the chip, so an untagged app is only reachable from All. */
@Composable
private fun CategoryHint(modifier: Modifier = Modifier, textAlign: TextAlign = TextAlign.Start) {
    Text(
        text = "Missing an app? Find it under All.",
        style = GrayoutTheme.typography.bodyRegular,
        color = GrayoutTheme.colors.textMuted,
        textAlign = textAlign,
        modifier = modifier,
    )
}

/**
 * [keyPrefix] differs per section on purpose. With one key per package, toggling the topmost
 * visible row would make the list scroll away to follow that row into its new section.
 */
private fun LazyListScope.appRows(
    keyPrefix: String,
    apps: List<AppInfo>,
    icons: AppIconCache,
    onToggle: (String) -> Unit,
    paused: Boolean,
) {
    items(apps, key = { keyPrefix + it.packageName }, contentType = { "app" }) { app ->
        AppRow(app = app, icons = icons, onToggle = onToggle, paused = paused)
    }
}

@Composable
private fun SectionHeader(
    text: String,
    trailing: @Composable (() -> Unit)? = null,
) {
    val dimens = GrayoutTheme.dimens
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(top = dimens.tightGap, bottom = dimens.tightGap),
    ) {
        SectionLabel(text = text, modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

/**
 * Wrap-content filter chip. Unlike the home screen's EnforcementChip, the painted pill is
 * smaller than the 48dp touch target, matching the design's compact chip row.
 */
@Composable
private fun CategoryChip(
    label: String,
    count: Int?,
    isActive: Boolean,
    onClick: () -> Unit,
) {
    val colors = GrayoutTheme.colors
    val typography = GrayoutTheme.typography
    val dimens = GrayoutTheme.dimens
    val view = LocalView.current
    val animation = tween<Color>(durationMillis = GrayoutMotion.Fast, easing = GrayoutMotion.Easing)

    val bg by animateColorAsState(
        targetValue = if (isActive) colors.text else Color.Transparent,
        animationSpec = animation,
        label = "categoryChipBg",
    )
    val textColor by animateColorAsState(
        targetValue = if (isActive) colors.bg else colors.textMuted,
        animationSpec = animation,
        label = "categoryChipText",
    )
    val borderColor by animateColorAsState(
        targetValue = if (isActive) Color.Transparent else colors.controlOutline,
        animationSpec = animation,
        label = "categoryChipBorder",
    )

    val shape = RoundedCornerShape(dimens.radiusFull)
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .heightIn(min = dimens.minTouch)
            .selectable(
                selected = isActive,
                interactionSource = interactionSource,
                indication = null,
                role = Role.RadioButton,
            ) {
                view.performHaptic(HapticAction.Toggle)
                onClick()
            },
    ) {
        // The 48dp target is taller than the pill, so the ripple is drawn on the painted pill only.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(dimens.tightGap),
            modifier = Modifier
                .clip(shape)
                .background(bg, shape)
                .border(1.dp, borderColor, shape)
                .indication(interactionSource, ripple())
                .padding(horizontal = dimens.cardGap, vertical = dimens.tightGap),
        ) {
            Text(
                text = label,
                style = typography.bodyMedium.copy(
                    fontWeight = if (isActive) FontWeight.ExtraBold else FontWeight.SemiBold,
                ),
                color = textColor,
            )
            if (count != null) {
                Text(
                    text = count.toString(),
                    style = typography.labelXSmall,
                    color = if (isActive) colors.bg else colors.textMuted,
                )
            }
        }
    }
}

@Composable
private fun ExcludeAllPill(
    categoryLabel: String,
    allExcluded: Boolean,
    onClick: () -> Unit,
) {
    val colors = GrayoutTheme.colors
    val typography = GrayoutTheme.typography
    val dimens = GrayoutTheme.dimens
    val view = LocalView.current

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .heightIn(min = dimens.minTouch)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = !allExcluded,
                onClickLabel = "Keep all $categoryLabel apps in color",
                role = Role.Button,
            ) {
                view.performHaptic(HapticAction.Commit)
                onClick()
            },
    ) {
        Text(
            text = if (allExcluded) "All kept in color" else "Keep all in color",
            style = typography.caption.copy(
                fontWeight = if (allExcluded) FontWeight.SemiBold else FontWeight.ExtraBold,
            ),
            color = if (allExcluded) colors.textMuted else colors.text,
            modifier = Modifier
                .border(
                    1.dp,
                    if (allExcluded) colors.border else colors.borderActive,
                    RoundedCornerShape(dimens.radiusFull),
                )
                .padding(horizontal = dimens.cardGap, vertical = dimens.tightGap),
        )
    }
}

@Composable
private fun UndoSnackbar(data: SnackbarData) {
    val colors = GrayoutTheme.colors
    val typography = GrayoutTheme.typography
    val dimens = GrayoutTheme.dimens

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, RoundedCornerShape(dimens.radiusSm))
            .border(1.dp, colors.borderActive, RoundedCornerShape(dimens.radiusSm))
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(start = dimens.cardPad),
    ) {
        Text(
            text = data.visuals.message,
            style = typography.bodyMedium,
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
        data.visuals.actionLabel?.let { action ->
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .sizeIn(minWidth = dimens.minTouch, minHeight = dimens.minTouch)
                    .clickable(role = Role.Button) { data.performAction() }
                    .padding(horizontal = dimens.cardPad),
            ) {
                Text(
                    text = action,
                    style = typography.bodyMedium.copy(fontWeight = FontWeight.ExtraBold),
                    color = colors.text,
                )
            }
        }
    }
}

@Composable
private fun AppRow(
    app: AppInfo,
    icons: AppIconCache,
    onToggle: (String) -> Unit,
    /** Usage access is off: the toggle still works, so apps can be picked ahead of time. The banner explains it. */
    paused: Boolean,
) {
    val dimens = GrayoutTheme.dimens

    // The whole row is one switch, so a tap anywhere toggles the app and TalkBack reads one control.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = dimens.minTouch)
            .toggleable(
                value = app.isExcluded,
                role = Role.Switch,
                onValueChange = { onToggle(app.packageName) },
            )
            .semantics {
                contentDescription = "Keep ${app.appName} in color"
                stateDescription = (if (app.isExcluded) "On" else "Off") + if (paused) ", paused" else ""
            }
            .padding(vertical = dimens.microGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(app, icons)

        Spacer(modifier = Modifier.width(dimens.cardGap))

        Text(
            text = app.appName,
            style = GrayoutTheme.typography.bodyMedium,
            color = GrayoutTheme.colors.text,
            modifier = Modifier.weight(1f),
        )

        Spacer(modifier = Modifier.width(dimens.cardGap))

        GrayoutToggle(checked = app.isExcluded, onCheckedChange = null)
    }
}

/** The app's icon, or a plain block of the same size until it is drawn. */
@Composable
private fun AppIcon(app: AppInfo, icons: AppIconCache) {
    val dimens = GrayoutTheme.dimens
    val sizePx = with(LocalDensity.current) { dimens.appIcon.roundToPx() }
    // Keyed by app and APK, so a reused row starts empty instead of with another app's icon.
    var icon by remember(app.packageName, app.apkPath, sizePx) { mutableStateOf(icons.cached(app, sizePx)) }
    LaunchedEffect(app.packageName, app.apkPath, sizePx) {
        if (icon == null) icon = icons.load(app, sizePx)
    }

    val loaded = icon
    if (loaded == null) {
        LoadingBlock(width = dimens.appIcon, height = dimens.appIcon, radius = dimens.radiusSm)
    } else {
        Image(
            bitmap = loaded,
            contentDescription = null,
            modifier = Modifier
                .size(dimens.appIcon)
                .clip(RoundedCornerShape(dimens.radiusSm)),
        )
    }
}

/** Same height and columns as [AppRow]. */
@Composable
private fun LoadingRow() {
    val dimens = GrayoutTheme.dimens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = dimens.microGap)
            .height(dimens.minTouch),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LoadingBlock(width = dimens.appIcon, height = dimens.appIcon, radius = dimens.radiusSm)
        Spacer(modifier = Modifier.width(dimens.cardGap))
        LoadingBlock(width = dimens.loadingLabel, height = dimens.iconSm, radius = dimens.radiusXs)
        Spacer(modifier = Modifier.weight(1f))
        LoadingBlock(width = dimens.toggleWidth, height = dimens.toggleHeight, radius = dimens.radiusFull)
    }
}

@Composable
private fun LoadingBlock(width: Dp, height: Dp, radius: Dp) {
    Box(
        modifier = Modifier
            .size(width = width, height = height)
            .background(GrayoutTheme.colors.surface, RoundedCornerShape(radius)),
    )
}

/** Enough to fill a tall phone; the lazy list draws only the ones that fit. */
private const val LOADING_ROWS = 12
