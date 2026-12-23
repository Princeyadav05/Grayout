package com.princeyadav.grayout.viewmodel

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.princeyadav.grayout.model.AppCategory
import com.princeyadav.grayout.model.AppInfo
import com.princeyadav.grayout.service.ExclusionPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class ExclusionViewModel(
    private val exclusionPrefs: ExclusionPrefs,
    private val usageAccessProbe: () -> Boolean,
    private val onExclusionListChanged: () -> Unit,
    private val loadApps: suspend () -> List<AppInfo>,
    private val ioDispatcher: CoroutineDispatcher,
    /** The last list [loadApps] returned in this process, shown until the refresh lands. */
    initialApps: List<AppInfo>? = null,
) : ViewModel() {

    private val _state = MutableStateFlow(ExclusionListState())
    val state: StateFlow<ExclusionListState> = _state.asStateFlow()

    private val _isUsageAccessGranted = MutableStateFlow(true)
    val isUsageAccessGranted: StateFlow<Boolean> = _isUsageAccessGranted.asStateFlow()

    private val _pendingUndo = MutableStateFlow<BulkExclusion?>(null)

    /** Apps added by the last Exclude all, while its Undo is still offered. */
    val pendingUndo: StateFlow<BulkExclusion?> = _pendingUndo.asStateFlow()

    private var refreshJob: Job? = null

    // init already loads, so the screen's first resume would only repeat it.
    private var skipNextResumeRefresh = true

    init {
        // Start loading during the enter transition rather than after it, and show
        // the last known list meanwhile.
        if (initialApps != null) publish(initialApps)
        refreshApps()
    }

    /** Called on every screen resume, to pick up permission changes and app installs. */
    fun onScreenResumed() {
        checkUsageAccess()
        if (skipNextResumeRefresh) skipNextResumeRefresh = false else refreshApps()
    }

    fun refreshApps() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            val apps = withContext(ioDispatcher) { loadApps() }
            // Loading can outlive a toggle. Publish on Main using the
            // current preferences so an old snapshot cannot undo the UI change.
            publish(apps)
        }
    }

    private fun publish(apps: List<AppInfo>, excluded: Set<String> = exclusionPrefs.getExcludedPackages()) {
        _state.value = _state.value.copy(
            apps = apps.map { it.copy(isExcluded = it.packageName in excluded) },
        )
    }

    fun toggleExclusion(packageName: String) {
        if (exclusionPrefs.isExcluded(packageName)) {
            exclusionPrefs.removeExcludedPackage(packageName)
        } else {
            exclusionPrefs.addExcludedPackage(packageName)
        }
        dropFromPendingUndo(packageName)
        _state.value.apps?.let(::publish)
        onExclusionListChanged()
    }

    fun selectCategory(category: AppCategory?) {
        _state.value = _state.value.copy(requestedCategory = category)
    }

    /** Excludes every app the selected chip and search currently show, in one write. */
    fun excludeAllVisible() {
        val state = _state.value
        if (state.selectedCategory == null) return
        val toAdd = state.otherApps.mapTo(HashSet()) { it.packageName }
        if (toAdd.isEmpty()) return
        writeExcluded(exclusionPrefs.getExcludedPackages() + toAdd)
        _pendingUndo.value = BulkExclusion(toAdd)
    }

    /** Reverts [op] only if it is still the latest bulk action, so a stale snackbar is a no-op. */
    fun undoBulkExclusion(op: BulkExclusion) {
        if (_pendingUndo.value !== op) return
        _pendingUndo.value = null
        writeExcluded(exclusionPrefs.getExcludedPackages() - op.packages)
    }

    fun clearPendingUndo(op: BulkExclusion) {
        if (_pendingUndo.value === op) _pendingUndo.value = null
    }

    /** An app the user changes one by one is their own choice, so a later Undo must leave it alone. */
    private fun dropFromPendingUndo(packageName: String) {
        val op = _pendingUndo.value ?: return
        op.packages -= packageName
        if (op.packages.isEmpty()) _pendingUndo.value = null
    }

    private fun writeExcluded(packages: Set<String>) {
        exclusionPrefs.setExcludedPackages(packages)
        _state.value.apps?.let { publish(it, packages) }
        onExclusionListChanged()
    }

    fun setSearchQuery(query: String) {
        _state.value = _state.value.copy(searchQuery = query)
    }

    fun checkUsageAccess() {
        _isUsageAccessGranted.value = usageAccessProbe()
    }
}

/**
 * Everything the app list shows, derived together from one set of inputs, so the sections,
 * the counts and the search can never disagree. Equal inputs make equal states, so a
 * refresh that finds no change redraws nothing.
 */
@Immutable
data class ExclusionListState(
    /** Every launchable app, or null until the first load lands. */
    val apps: List<AppInfo>? = null,
    val searchQuery: String = "",
    val requestedCategory: AppCategory? = null,
) {
    /** The selected chip, or null for All (also when the category no longer has any app). */
    val selectedCategory: AppCategory? = effectiveCategory(apps.orEmpty(), requestedCategory)

    /** Categories with at least one installed app, in chip order, with their app count. */
    val categoryCounts: Map<AppCategory, Int> = AppCategory.entries
        .associateWith { category -> apps.orEmpty().count { category in it.categories } }
        .filterValues { it > 0 }

    val visibleApps: List<AppInfo> = visibleApps(apps.orEmpty(), searchQuery, selectedCategory)
    val excludedApps: List<AppInfo> = visibleApps.filter { it.isExcluded }
    val otherApps: List<AppInfo> = visibleApps.filterNot { it.isExcluded }
}

/**
 * Packages added by one Exclude all that its Undo would remove. Identity equality on purpose:
 * each tap is a new operation, so the screen's snackbar effect restarts even for an identical
 * set, and does not restart when the user changes one of [packages] by hand.
 */
class BulkExclusion(packages: Set<String>) {
    var packages: Set<String> = packages
        internal set
}

/** [selected] when at least one app is in it, otherwise null (All). */
internal fun effectiveCategory(apps: List<AppInfo>, selected: AppCategory?): AppCategory? =
    selected?.takeIf { category -> apps.any { category in it.categories } }

/** Apps matching the search [query] and, when set, [category]. Keyboards add a space after a suggestion, so trim. */
internal fun visibleApps(apps: List<AppInfo>, query: String, category: AppCategory?): List<AppInfo> {
    val text = query.trim()
    return apps.filter { app ->
        app.appName.contains(text, ignoreCase = true) && (category == null || category in app.categories)
    }
}

class ExclusionViewModelFactory(
    private val exclusionPrefs: ExclusionPrefs,
    private val usageAccessProbe: () -> Boolean,
    private val onExclusionListChanged: () -> Unit,
    private val loadApps: suspend () -> List<AppInfo>,
    private val ioDispatcher: CoroutineDispatcher,
    private val initialApps: List<AppInfo>?,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return ExclusionViewModel(
            exclusionPrefs,
            usageAccessProbe,
            onExclusionListChanged,
            loadApps,
            ioDispatcher,
            initialApps,
        ) as T
    }
}
