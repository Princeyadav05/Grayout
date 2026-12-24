package com.princeyadav.grayout.viewmodel

import com.princeyadav.grayout.fakes.FakeSharedPreferences
import com.princeyadav.grayout.model.AppCategory
import com.princeyadav.grayout.model.AppInfo
import com.princeyadav.grayout.service.ExclusionPrefs
import com.princeyadav.grayout.testutil.MainDispatcherRule
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/** Separates background completion from Main publication without real threads. */
private class QueuedAppLoaderDispatcher : CoroutineDispatcher() {
    private val tasks = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks.addLast(block)
    }

    fun completeLoad() {
        check(tasks.isNotEmpty()) { "No app load was queued" }
        tasks.removeFirst().run()
    }
}

private fun fakeAppInfo(
    packageName: String,
    appName: String,
    isExcluded: Boolean = false,
    categories: Set<AppCategory> = emptySet(),
): AppInfo = AppInfo(
    packageName = packageName,
    appName = appName,
    apkPath = "/data/app/$packageName/base.apk",
    isExcluded = isExcluded,
    categories = categories,
)

private val camera = fakeAppInfo("cam.pkg", "Camera", categories = setOf(AppCategory.CAMERA))
private val gallery = fakeAppInfo("gal.pkg", "Gallery", categories = setOf(AppCategory.PHOTOS))
private val photos = fakeAppInfo("pho.pkg", "Google Photos", categories = setOf(AppCategory.PHOTOS))
private val chrome = fakeAppInfo("web.pkg", "Chrome")

@OptIn(ExperimentalCoroutinesApi::class)
class ExclusionViewModelTest {

    @get:Rule val dispatcherRule = MainDispatcherRule()

    private lateinit var exclusionPrefs: ExclusionPrefs
    private var fakeApps: List<AppInfo> = emptyList()
    private var changedCount = 0

    private fun vm(
        apps: List<AppInfo> = emptyList(),
        usageGranted: Boolean = true,
    ): ExclusionViewModel {
        fakeApps = apps
        return ExclusionViewModel(
            exclusionPrefs = exclusionPrefs,
            usageAccessProbe = { usageGranted },
            onExclusionListChanged = { changedCount++ },
            loadApps = { fakeApps },
            ioDispatcher = dispatcherRule.dispatcher,
        )
    }

    @Before
    fun setUp() {
        exclusionPrefs = ExclusionPrefs(FakeSharedPreferences())
        changedCount = 0
    }

    @Test
    fun `checkUsageAccess sets isUsageAccessGranted true when granted`() = runTest {
        val viewModel = vm(usageGranted = true)
        advanceUntilIdle()

        viewModel.checkUsageAccess()

        assertTrue(viewModel.isUsageAccessGranted.value)
    }

    @Test
    fun `checkUsageAccess sets isUsageAccessGranted false when not granted`() = runTest {
        val viewModel = vm(usageGranted = false)
        advanceUntilIdle()

        viewModel.checkUsageAccess()

        assertFalse(viewModel.isUsageAccessGranted.value)
    }

    @Test
    fun `toggleExclusion adds package to prefs when not currently excluded`() = runTest {
        val viewModel = vm(
            apps = listOf(fakeAppInfo("com.example.test", "Test", isExcluded = false)),
        )
        advanceUntilIdle()

        viewModel.toggleExclusion("com.example.test")

        assertTrue(exclusionPrefs.isExcluded("com.example.test"))
    }

    @Test
    fun `toggleExclusion removes package from prefs when currently excluded`() = runTest {
        exclusionPrefs.addExcludedPackage("com.example.test")
        val viewModel = vm(
            apps = listOf(fakeAppInfo("com.example.test", "Test", isExcluded = true)),
        )
        advanceUntilIdle()

        viewModel.toggleExclusion("com.example.test")

        assertFalse(exclusionPrefs.isExcluded("com.example.test"))
    }

    @Test
    fun `toggleExclusion invokes onExclusionListChanged`() = runTest {
        val viewModel = vm(
            apps = listOf(fakeAppInfo("com.example.test", "Test", isExcluded = false)),
        )
        advanceUntilIdle()

        viewModel.toggleExclusion("com.example.test") // add
        viewModel.toggleExclusion("com.example.test") // remove

        assertEquals(2, changedCount)
    }

    @Test
    fun `construction loads once, the first resume does not repeat it and later resumes reload`() = runTest {
        var loadCount = 0
        val loaderDispatcher = QueuedAppLoaderDispatcher()
        val viewModel = ExclusionViewModel(
            exclusionPrefs = exclusionPrefs,
            usageAccessProbe = { true },
            onExclusionListChanged = {},
            loadApps = { loadCount++; emptyList() },
            ioDispatcher = loaderDispatcher,
        )
        runCurrent()
        loaderDispatcher.completeLoad()
        runCurrent()
        assertEquals(1, loadCount)

        // The enter transition ends after a fast load has already finished.
        viewModel.onScreenResumed()
        runCurrent()
        assertEquals("The first resume must not repeat the construction load", 1, loadCount)

        // A later resume must reload packages to detect installs and removals,
        // and refreshes overlapping it are coalesced.
        viewModel.onScreenResumed()
        runCurrent()
        viewModel.refreshApps()
        viewModel.refreshApps()
        loaderDispatcher.completeLoad()
        runCurrent()
        assertEquals(2, loadCount)
    }

    @Test
    fun `cached apps show at once with current exclusions until the refresh replaces them`() = runTest {
        exclusionPrefs.addExcludedPackage(gallery.packageName)
        val loaderDispatcher = QueuedAppLoaderDispatcher()
        val viewModel = ExclusionViewModel(
            exclusionPrefs = exclusionPrefs,
            usageAccessProbe = { true },
            onExclusionListChanged = {},
            loadApps = { listOf(camera) },
            ioDispatcher = loaderDispatcher,
            initialApps = listOf(camera, gallery),
        )
        runCurrent()

        // The cache never stores exclusion flags; they come from the preferences.
        assertEquals(
            listOf("cam.pkg" to false, "gal.pkg" to true),
            viewModel.state.value.visibleApps.map { it.packageName to it.isExcluded },
        )

        loaderDispatcher.completeLoad()
        runCurrent()
        assertEquals(listOf("cam.pkg"), viewModel.state.value.visibleApps.map { it.packageName })
    }

    @Test
    fun `completed background load preserves exclusion toggled before publication`() = runTest {
        val loaderDispatcher = QueuedAppLoaderDispatcher()
        val app = fakeAppInfo("com.example.test", "Test")
        val viewModel = ExclusionViewModel(
            exclusionPrefs = exclusionPrefs,
            usageAccessProbe = { true },
            onExclusionListChanged = {},
            loadApps = { listOf(app) },
            ioDispatcher = loaderDispatcher,
        )

        runCurrent()
        loaderDispatcher.completeLoad()

        // IO has captured isExcluded=false, but its result is still queued
        // for Main. The user changes the preference before it is published.
        viewModel.toggleExclusion(app.packageName)
        runCurrent()

        assertTrue(viewModel.state.value.excludedApps.single().isExcluded)
        assertTrue(exclusionPrefs.isExcluded(app.packageName))
    }

    @Test
    fun `refresh reapplies exclusions after a package is installed or removed`() = runTest {
        val first = fakeAppInfo("first.pkg", "First")
        val installed = fakeAppInfo("new.pkg", "New")
        val viewModel = vm(apps = listOf(first))

        advanceUntilIdle()
        assertEquals(listOf(first.packageName), viewModel.state.value.visibleApps.map { it.packageName })

        fakeApps = listOf(installed)
        exclusionPrefs.addExcludedPackage(installed.packageName)
        viewModel.refreshApps()
        advanceUntilIdle()

        val refreshed = viewModel.state.value.visibleApps.single()
        assertEquals(installed.packageName, refreshed.packageName)
        assertTrue(refreshed.isExcluded)
    }

    @Test
    fun `setSearchQuery filters apps case-insensitively`() = runTest {
        val viewModel = vm(
            apps = listOf(
                fakeAppInfo("a.pkg", "Apple"),
                fakeAppInfo("b.pkg", "Banana"),
                fakeAppInfo("c.pkg", "Cherry"),
            ),
        )
        advanceUntilIdle()

        viewModel.setSearchQuery("APPLE")

        assertEquals(listOf("Apple"), viewModel.state.value.visibleApps.map { it.appName })
    }

    @Test
    fun `categoryCounts lists only categories with apps, in chip order, ignoring search`() = runTest {
        val viewModel = vm(apps = listOf(chrome, photos, camera, gallery))
        viewModel.setSearchQuery("chrome")
        advanceUntilIdle()

        val counts = viewModel.state.value.categoryCounts
        assertEquals(listOf(AppCategory.CAMERA, AppCategory.PHOTOS), counts.keys.toList())
        assertEquals(1, counts[AppCategory.CAMERA])
        assertEquals(2, counts[AppCategory.PHOTOS])
    }

    @Test
    fun `selecting a category narrows visibleApps and selecting null shows all again`() = runTest {
        val viewModel = vm(apps = listOf(camera, chrome, gallery, photos))

        viewModel.selectCategory(AppCategory.PHOTOS)
        advanceUntilIdle()
        assertEquals(setOf("gal.pkg", "pho.pkg"), viewModel.state.value.visibleApps.map { it.packageName }.toSet())

        viewModel.selectCategory(null)
        advanceUntilIdle()
        assertEquals(4, viewModel.state.value.visibleApps.size)
    }

    @Test
    fun `selectedCategory falls back to All when a refresh leaves it empty`() = runTest {
        val viewModel = vm(apps = listOf(camera, chrome))
        viewModel.selectCategory(AppCategory.CAMERA)
        advanceUntilIdle()
        assertEquals(AppCategory.CAMERA, viewModel.state.value.selectedCategory)

        fakeApps = listOf(chrome)
        viewModel.refreshApps()
        advanceUntilIdle()

        assertNull(viewModel.state.value.selectedCategory)
        assertEquals(listOf("web.pkg"), viewModel.state.value.visibleApps.map { it.packageName })
    }

    @Test
    fun `excludeAllVisible adds only visible not-yet-excluded apps in one write`() = runTest {
        exclusionPrefs.addExcludedPackage(gallery.packageName)
        val viewModel = vm(apps = listOf(camera, gallery, photos, chrome))
        advanceUntilIdle()
        viewModel.selectCategory(AppCategory.PHOTOS)

        viewModel.excludeAllVisible()

        assertEquals(setOf("gal.pkg", "pho.pkg"), exclusionPrefs.getExcludedPackages())
        assertEquals(1, changedCount)
        assertEquals(setOf("pho.pkg"), viewModel.pendingUndo.value?.packages)
    }

    @Test
    fun `excludeAllVisible respects the search query`() = runTest {
        val viewModel = vm(apps = listOf(gallery, photos))
        advanceUntilIdle()
        viewModel.selectCategory(AppCategory.PHOTOS)
        viewModel.setSearchQuery("goo")

        viewModel.excludeAllVisible()

        assertEquals(setOf("pho.pkg"), exclusionPrefs.getExcludedPackages())
    }

    @Test
    fun `excludeAllVisible does nothing when every visible app is already excluded`() = runTest {
        exclusionPrefs.setExcludedPackages(setOf(gallery.packageName, photos.packageName))
        val viewModel = vm(apps = listOf(gallery, photos))
        advanceUntilIdle()
        viewModel.selectCategory(AppCategory.PHOTOS)

        viewModel.excludeAllVisible()

        assertEquals(0, changedCount)
        assertNull(viewModel.pendingUndo.value)
    }

    @Test
    fun `excludeAllVisible does nothing in All mode`() = runTest {
        val viewModel = vm(apps = listOf(camera, chrome))
        advanceUntilIdle()

        viewModel.excludeAllVisible()

        assertTrue(exclusionPrefs.getExcludedPackages().isEmpty())
        assertEquals(0, changedCount)
    }

    @Test
    fun `a double tap on Exclude all writes once`() = runTest {
        val viewModel = vm(apps = listOf(gallery, photos))
        advanceUntilIdle()
        viewModel.selectCategory(AppCategory.PHOTOS)

        viewModel.excludeAllVisible()
        viewModel.excludeAllVisible()

        assertEquals(1, changedCount)
    }

    @Test
    fun `undo removes only the bulk-added apps and keeps earlier exclusions`() = runTest {
        exclusionPrefs.addExcludedPackage(gallery.packageName)
        val viewModel = vm(apps = listOf(gallery, photos))
        advanceUntilIdle()
        viewModel.selectCategory(AppCategory.PHOTOS)
        viewModel.excludeAllVisible()
        val op = viewModel.pendingUndo.value!!

        viewModel.undoBulkExclusion(op)

        assertEquals(setOf("gal.pkg"), exclusionPrefs.getExcludedPackages())
        assertEquals(2, changedCount)
        assertNull(viewModel.pendingUndo.value)
    }

    @Test
    fun `undo leaves an app the user changed by hand after the bulk action alone`() = runTest {
        val viewModel = vm(apps = listOf(gallery, photos))
        advanceUntilIdle()
        viewModel.selectCategory(AppCategory.PHOTOS)
        viewModel.excludeAllVisible()
        val op = viewModel.pendingUndo.value!!

        // Off and on again: the user chose this app themselves.
        viewModel.toggleExclusion(gallery.packageName)
        viewModel.toggleExclusion(gallery.packageName)
        assertSame("The snackbar must not restart", op, viewModel.pendingUndo.value)
        viewModel.undoBulkExclusion(op)

        assertEquals(setOf("gal.pkg"), exclusionPrefs.getExcludedPackages())
        assertEquals(listOf("gal.pkg"), viewModel.state.value.excludedApps.map { it.packageName })
    }

    @Test
    fun `undo is withdrawn once every app of the bulk action was changed by hand`() = runTest {
        val viewModel = vm(apps = listOf(photos))
        advanceUntilIdle()
        viewModel.selectCategory(AppCategory.PHOTOS)
        viewModel.excludeAllVisible()

        viewModel.toggleExclusion(photos.packageName)

        assertNull(viewModel.pendingUndo.value)
    }

    @Test
    fun `apps stay null until the first load lands, also while searching`() = runTest {
        val loaderDispatcher = QueuedAppLoaderDispatcher()
        val viewModel = ExclusionViewModel(
            exclusionPrefs = exclusionPrefs,
            usageAccessProbe = { true },
            onExclusionListChanged = {},
            loadApps = { listOf(camera, chrome) },
            ioDispatcher = loaderDispatcher,
        )
        viewModel.setSearchQuery("chr")
        runCurrent()
        assertNull(viewModel.state.value.apps)

        loaderDispatcher.completeLoad()
        runCurrent()
        assertEquals(listOf(chrome), viewModel.state.value.visibleApps)
    }

    @Test
    fun `a refresh that finds no change keeps the same state`() = runTest {
        val viewModel = vm(apps = listOf(camera, chrome))
        advanceUntilIdle()
        val before = viewModel.state.value

        fakeApps = listOf(camera.copy(), chrome.copy())
        viewModel.refreshApps()
        advanceUntilIdle()

        assertSame(before, viewModel.state.value)
    }

    @Test
    fun `the sections always split exactly what the search and category show`() = runTest {
        exclusionPrefs.addExcludedPackage(gallery.packageName)
        val viewModel = vm(apps = listOf(camera, chrome, gallery, photos))
        advanceUntilIdle()
        viewModel.selectCategory(AppCategory.PHOTOS)

        val state = viewModel.state.value
        assertEquals(listOf("gal.pkg"), state.excludedApps.map { it.packageName })
        assertEquals(listOf("pho.pkg"), state.otherApps.map { it.packageName })
        assertEquals(2, state.visibleApps.size)
    }

    @Test
    fun `a stale snackbar cannot undo or clear a newer bulk action`() = runTest {
        val viewModel = vm(apps = listOf(camera, photos))
        advanceUntilIdle()
        viewModel.selectCategory(AppCategory.PHOTOS)
        viewModel.excludeAllVisible()
        val first = viewModel.pendingUndo.value!!
        viewModel.selectCategory(AppCategory.CAMERA)
        viewModel.excludeAllVisible()
        val second = viewModel.pendingUndo.value!!

        viewModel.undoBulkExclusion(first)
        viewModel.clearPendingUndo(first)

        assertEquals(setOf("cam.pkg", "pho.pkg"), exclusionPrefs.getExcludedPackages())
        assertSame(second, viewModel.pendingUndo.value)
        assertEquals(2, changedCount)
    }

    @Test
    fun `visibleApps applies search and category together`() {
        val apps = listOf(camera, gallery, photos, chrome)

        assertEquals(apps, visibleApps(apps, "", null))
        assertEquals(listOf(gallery, photos), visibleApps(apps, "", AppCategory.PHOTOS))
        assertEquals(listOf(photos), visibleApps(apps, "goo", AppCategory.PHOTOS))
        assertEquals(listOf(chrome), visibleApps(apps, "CHR", null))
        assertEquals(listOf(photos), visibleApps(apps, "goo ", AppCategory.PHOTOS))
        assertEquals(apps, visibleApps(apps, " ", null))
    }
}
