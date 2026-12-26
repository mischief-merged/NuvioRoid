/*
 * Ported from NuvioDeck (https://github.com/kllakm/NuvioDeck), GPLv3.
 * Spatial focus engine and controller hint UI for 10-foot navigation.
 */
package com.nuvio.app.controller

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import kotlin.concurrent.Volatile
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.nuvio.app.controller.audio.ControllerSoundPlayer
import com.nuvio.app.core.ui.LocalScreenActive
import com.nuvio.app.core.ui.disarmKeyboardFocusOnPress
import com.nuvio.app.core.ui.drawKeyboardFocusIndicator
import com.nuvio.app.core.ui.focusRingBrush
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.themePalette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal val LocalIsControllerNavigationActive = compositionLocalOf<Boolean?> { null }

@Composable
internal fun rememberIsControllerNavigationActive(): Boolean {
    LocalIsControllerNavigationActive.current?.let { return it }
    val active by ControllerManager.isNavigationActive.collectAsState()
    return active
}

enum class ControllerFocusZone {
    Navigation,
    Content,
    Overlay,
}

data class ControllerFocusNodeSnapshot(
    val id: String,
    val zone: ControllerFocusZone,
    val groupKey: String?,
    val selectLabel: String,
    val secondaryActionLabel: String?,
    val tertiaryActionLabel: String?,
    val hasSecondaryAction: Boolean,
    val hasTertiaryAction: Boolean,
    val isTextInput: Boolean = false,
)

internal class ControllerFocusNode(
    val id: String,
    var zone: ControllerFocusZone,
    var groupKey: String?,
    boundsInRoot: Rect = Rect.Zero,
    unclippedBoundsInRoot: Rect = Rect.Zero,
    var enabled: Boolean = true,
    var isDefaultFocus: Boolean = false,
    var isTextInput: Boolean = false,
    var selectLabel: String = "Select",
    var secondaryActionLabel: String? = null,
    var tertiaryActionLabel: String? = null,
    var onSelect: () -> Unit = {},
    var onSecondaryAction: (() -> Unit)? = null,
    var onTertiaryAction: (() -> Unit)? = null,
    var onFocused: (() -> Unit)? = null,
    var onFocusedWithOption: ((allowVerticalScroll: Boolean) -> Unit)? = null,
    var onMoveUp: (() -> Boolean)? = null,
    var onMoveDown: (() -> Boolean)? = null,
    var onMoveLeft: (() -> Boolean)? = null,
    var onMoveRight: (() -> Boolean)? = null,
    var rowLazyListState: LazyListState? = null,
    var rowItemIndex: Int = -1,
    var rowTotalCount: Int = 0,
    var coroutineScope: CoroutineScope? = null,
    var modalOverlayToken: Any? = null,
) {
    private var cachedBoundsInRoot: Rect = boundsInRoot
    private var cachedUnclippedBoundsInRoot: Rect = unclippedBoundsInRoot
    var layoutCoordinates: LayoutCoordinates? = null

    var boundsInRoot: Rect
        get() = layoutCoordinates?.takeIf { it.isAttached }?.let { coords ->
            runCatching { coords.boundsInRoot() }.getOrNull()
        } ?: cachedBoundsInRoot
        set(value) {
            cachedBoundsInRoot = value
        }

    var unclippedBoundsInRoot: Rect
        get() = layoutCoordinates?.takeIf { it.isAttached }?.let { coords ->
            runCatching {
                val pos = coords.positionInRoot()
                Rect(pos.x, pos.y, pos.x + coords.size.width, pos.y + coords.size.height)
            }.getOrNull()
        } ?: cachedUnclippedBoundsInRoot
        set(value) {
            cachedUnclippedBoundsInRoot = value
        }

    val isVisibleAndValid: Boolean
        get() = enabled && (
            (boundsInRoot.height > 2f && (
                boundsInRoot.width > 2f ||
                (rowLazyListState != null && unclippedBoundsInRoot.width > 2f && boundsInRoot.width >= 0f)
            )) ||
            (zone == ControllerFocusZone.Navigation && unclippedBoundsInRoot.height > 2f && unclippedBoundsInRoot.width > 2f)
        )

    fun toSnapshot(): ControllerFocusNodeSnapshot = ControllerFocusNodeSnapshot(
        id = id,
        zone = zone,
        groupKey = groupKey,
        selectLabel = selectLabel,
        secondaryActionLabel = secondaryActionLabel,
        tertiaryActionLabel = tertiaryActionLabel,
        hasSecondaryAction = onSecondaryAction != null,
        hasTertiaryAction = onTertiaryAction != null,
        isTextInput = isTextInput,
    )
}

data class ControllerGlobalHandlers(
    val onBack: (() -> Boolean)? = null,
    val onBumperLeft: (() -> Boolean)? = null,
    val onBumperRight: (() -> Boolean)? = null,
    val onTriggerLeft: (() -> Boolean)? = null,
    val onTriggerRight: (() -> Boolean)? = null,
    val onActionX: (() -> Boolean)? = null,
    val onActionY: (() -> Boolean)? = null,
    val onViewButton: (() -> Boolean)? = null,
    val onMenuButton: (() -> Boolean)? = null,
    val onEnterNavigationZone: (() -> Unit)? = null,
    val onExitNavigationZone: (() -> Unit)? = null,
)

val LocalControllerVerticalListState = compositionLocalOf<LazyListState?> { null }
val LocalControllerVerticalScrollState = compositionLocalOf<ScrollState?> { null }
val LocalControllerRowLazyListState = compositionLocalOf<LazyListState?> { null }
val LocalControllerGroupKey = compositionLocalOf<String?> { null }
val LocalControllerFocusZone = compositionLocalOf { ControllerFocusZone.Content }
val LocalControllerModalOverlayToken = compositionLocalOf<Any?> { null }

@Composable
fun ProvideControllerRowLazyListState(
    state: LazyListState,
    content: @Composable () -> Unit,
) {
    androidx.compose.runtime.CompositionLocalProvider(
        LocalControllerRowLazyListState provides state,
        content = content,
    )
}

object ControllerFocusEngine {
    private val nodes = LinkedHashMap<String, ControllerFocusNode>()

    private val _focusedNodeId = MutableStateFlow<String?>(null)
    val focusedNodeId: StateFlow<String?> = _focusedNodeId.asStateFlow()

    private val _focusedNodeSnapshot = MutableStateFlow<ControllerFocusNodeSnapshot?>(null)
    val focusedNodeSnapshot: StateFlow<ControllerFocusNodeSnapshot?> = _focusedNodeSnapshot.asStateFlow()

    private val _isNavigationZoneExpanded = MutableStateFlow(false)
    val isNavigationZoneExpanded: StateFlow<Boolean> = _isNavigationZoneExpanded.asStateFlow()

    private val _isTopBarVisibleByScroll = MutableStateFlow(true)
    val isTopBarVisibleByScroll: StateFlow<Boolean> = _isTopBarVisibleByScroll.asStateFlow()

    var isHomeTabActive: Boolean = true

    /**
     * True on routes that are not instrumented with [controllerFocusable] (details, streams, player,
     * settings leaves). Keyboard and D-pad navigation is then handled by the Compose focus bridge in
     * PlatformKeyboardNavigationHost instead of the spatial engine, which would otherwise move its
     * ring across off-screen poster nodes.
     */
    var deferNavigationToCompose: Boolean = false

    private data class ModalOverlayEntry(
        val token: Any,
        val onBack: (() -> Boolean)?,
        var savedYieldedToCompose: Boolean = false,
        var savedFocusedNodeId: String? = null,
    )

    private val modalOverlayLock = SynchronizedObject()
    private val activeModalOverlays = mutableListOf<ModalOverlayEntry>()

    @Volatile
    private var hasVisibleOverlayNodes: Boolean = false

    @Volatile
    private var yieldedToCompose: Boolean = false

    @Volatile
    private var baseRouteYieldedToCompose: Boolean = false

    @Volatile
    private var baseRouteFocusedNodeId: String? = null

    /**
     * True after focus was explicitly handed off to Compose (e.g. via Tab or arrowing past the
     * spatial Overlay rows into a Compose control inside a sheet). While true, the spatial engine
     * stays idle and clears its selection so Enter activates the Compose-focused control.
     */
    val isYieldedToCompose: Boolean
        get() = yieldedToCompose

    fun yieldFocusToCompose() {
        yieldedToCompose = true
        _focusedNodeId.value = null
        _focusedNodeSnapshot.value = null
    }

    fun resumeSpatialFocus() {
        yieldedToCompose = false
    }

    private val topModalOverlay: ModalOverlayEntry?
        get() = synchronized(modalOverlayLock) { activeModalOverlays.lastOrNull() }

    private val hasExplicitModalOverlay: Boolean
        get() = topModalOverlay != null

    fun isTopModalOverlay(token: Any): Boolean =
        topModalOverlay?.token === token

    /**
     * True while a modal sheet, dialog, dropdown, switcher, or any visible [ControllerFocusZone.Overlay]
     * popup owns input above the current route.
     */
    val isModalOverlayActive: Boolean
        get() = hasExplicitModalOverlay || hasVisibleOverlayNodes

    private fun isActiveOverlayNode(node: ControllerFocusNode): Boolean {
        if (node.zone != ControllerFocusZone.Overlay || !node.isVisibleAndValid) return false
        val topToken = topModalOverlay?.token ?: return true
        return node.modalOverlayToken === topToken
    }

    private fun activeOverlayNodes(): List<ControllerFocusNode> =
        nodes.values.filter(::isActiveOverlayNode)

    /**
     * Marks a modal overlay (sheet, dialog, dropdown, action menu) as owning input above the active
     * route. Saves the occluded scope's focus ownership (Compose yield + selected node) so nested
     * dismissal restores it verbatim. While active, the spatial engine is scoped strictly to
     * [ControllerFocusZone.Overlay] nodes belonging to the topmost modal, and Back routes to
     * [onBack] before any lower modal.
     */
    fun pushModalOverlay(token: Any, onBack: (() -> Boolean)? = null) {
        val currentFocusedNode = _focusedNodeId.value?.let { nodes[it] }
        var alreadyOnTop = false
        var rePromotedEntry: ModalOverlayEntry? = null
        synchronized(modalOverlayLock) {
            val currentTop = activeModalOverlays.lastOrNull()
            if (currentTop?.token === token) {
                activeModalOverlays[activeModalOverlays.lastIndex] = currentTop.copy(onBack = onBack)
                alreadyOnTop = true
            } else {
                if (currentTop != null) {
                    currentTop.savedYieldedToCompose = yieldedToCompose
                    currentTop.savedFocusedNodeId = currentFocusedNode
                        ?.takeIf { it.zone == ControllerFocusZone.Overlay && it.modalOverlayToken === currentTop.token }
                        ?.id
                } else {
                    baseRouteYieldedToCompose = yieldedToCompose
                    baseRouteFocusedNodeId = currentFocusedNode
                        ?.takeIf { it.zone != ControllerFocusZone.Overlay }
                        ?.id
                }
                val existingIndex = activeModalOverlays.indexOfFirst { it.token === token }
                val entry = if (existingIndex >= 0) {
                    activeModalOverlays.removeAt(existingIndex).copy(onBack = onBack).also {
                        rePromotedEntry = it
                    }
                } else {
                    ModalOverlayEntry(token = token, onBack = onBack)
                }
                activeModalOverlays.add(entry)
            }
        }
        com.nuvio.app.core.ui.DesktopMenuActions.spatialModalOpen = hasExplicitModalOverlay
        if (alreadyOnTop) return

        val rePromoted = rePromotedEntry
        if (rePromoted != null) {
            yieldedToCompose = rePromoted.savedYieldedToCompose
            _focusedNodeId.value = null
            _focusedNodeSnapshot.value = null
            if (!yieldedToCompose && ControllerManager.isNavigationActive.value) {
                val restored = rePromoted.savedFocusedNodeId
                    ?.let { nodes[it] }
                    ?.takeIf(::canSpatiallyFocus)
                if (restored != null) {
                    focusNodeInternal(restored, triggerScroll = false)
                }
            }
            return
        }

        yieldedToCompose = false
        if (currentFocusedNode != null &&
            (currentFocusedNode.zone != ControllerFocusZone.Overlay || currentFocusedNode.modalOverlayToken !== token)
        ) {
            _focusedNodeId.value = null
            _focusedNodeSnapshot.value = null
        }
    }

    /** Releases a previously pushed modal overlay and restores focus ownership to the next modal or route. */
    fun popModalOverlay(token: Any) {
        var wasRemoved = false
        var wasTop = false
        var remainingTop: ModalOverlayEntry? = null
        synchronized(modalOverlayLock) {
            val index = activeModalOverlays.indexOfLast { it.token === token }
            if (index >= 0) {
                wasRemoved = true
                wasTop = index == activeModalOverlays.lastIndex
                activeModalOverlays.removeAt(index)
                remainingTop = activeModalOverlays.lastOrNull()
            }
        }
        com.nuvio.app.core.ui.DesktopMenuActions.spatialModalOpen = hasExplicitModalOverlay
        if (!wasRemoved || !wasTop) return

        val current = _focusedNodeId.value?.let { nodes[it] }
        if (current != null && current.modalOverlayToken === token) {
            _focusedNodeId.value = null
            _focusedNodeSnapshot.value = null
        }

        val nextTop = remainingTop
        if (nextTop != null) {
            yieldedToCompose = nextTop.savedYieldedToCompose
            if (yieldedToCompose) {
                _focusedNodeId.value = null
                _focusedNodeSnapshot.value = null
                return
            }
            val currentAfterClear = _focusedNodeId.value?.let { nodes[it] }
            if (currentAfterClear != null && !isActiveOverlayNode(currentAfterClear)) {
                _focusedNodeId.value = null
                _focusedNodeSnapshot.value = null
            }
            if (ControllerManager.isNavigationActive.value) {
                val restored = nextTop.savedFocusedNodeId
                    ?.let { nodes[it] }
                    ?.takeIf(::canSpatiallyFocus)
                if (restored != null) {
                    focusNodeInternal(restored, triggerScroll = false)
                } else {
                    ensureValidFocus()
                }
            }
            return
        }

        val restoredBaseYielded = baseRouteYieldedToCompose
        val restoredBaseNodeId = baseRouteFocusedNodeId
        baseRouteYieldedToCompose = false
        baseRouteFocusedNodeId = null
        yieldedToCompose = restoredBaseYielded
        if (yieldedToCompose) {
            _focusedNodeId.value = null
            _focusedNodeSnapshot.value = null
            return
        }

        val activeAfterPop = _focusedNodeId.value?.let { nodes[it] }
        if (activeAfterPop == null || activeAfterPop.zone == ControllerFocusZone.Overlay) {
            if (activeAfterPop?.zone == ControllerFocusZone.Overlay) {
                _focusedNodeId.value = null
                _focusedNodeSnapshot.value = null
            }
            if (!deferNavigationToCompose && ControllerManager.isNavigationActive.value) {
                val restored = (restoredBaseNodeId ?: lastFocusedByZone[ControllerFocusZone.Content])
                    ?.let { nodes[it] }
                    ?.takeIf(::canSpatiallyFocus)
                if (restored != null) {
                    focusNodeInternal(restored, triggerScroll = false)
                } else {
                    ensureValidFocus()
                }
            }
        }
    }

    private fun canSpatiallyFocus(node: ControllerFocusNode): Boolean {
        if (!node.isVisibleAndValid) return false
        if (yieldedToCompose) return false
        if (isModalOverlayActive) return isActiveOverlayNode(node)
        if (deferNavigationToCompose) return false
        return true
    }

    private val _routeGeneration = MutableStateFlow(0)
    /** Increments on every route/tab change; used to re-seed Compose focus for the new screen. */
    val routeGeneration: StateFlow<Int> = _routeGeneration.asStateFlow()

    fun setTopBarVisibleByScroll(visible: Boolean) {
        _isTopBarVisibleByScroll.value = visible
    }

    val hasInteractiveContent: Boolean
        get() = nodes.values.any { it.zone == ControllerFocusZone.Content && it.isVisibleAndValid }

    // Cached because the overlay check is read from input threads, which must not walk the node map.
    private fun updateVisibleOverlayNodeStatus() {
        hasVisibleOverlayNodes = nodes.values.any { it.zone == ControllerFocusZone.Overlay && it.isVisibleAndValid }
    }

    private var lastFocusedByZone = mutableMapOf<ControllerFocusZone, String>()
    private var lastFocusedByGroup = mutableMapOf<String, String>()

    data class ControllerScrollableEntry(
        val lazyListState: LazyListState? = null,
        val scrollState: ScrollState? = null,
        val lazyGridState: LazyGridState? = null,
        val scope: CoroutineScope,
        /** Viewport bounds in root coordinates, tracked by [RegisterControllerVerticalScroll]. */
        var viewportTopInRoot: Float = Float.NaN,
        var viewportHeight: Float = 0f,
        var viewportLeftInRoot: Float = Float.NaN,
        var viewportWidth: Float = 0f,
    )

    private val registeredScrollables = mutableListOf<ControllerScrollableEntry>()
    private var activeCoroutineScope: CoroutineScope? = null
    private var activeVerticalScrollJob: Job? = null
    private var activeHorizontalScrollJob: Job? = null
    private val SnappyEaseOut = CubicBezierEasing(0.16f, 1.0f, 0.3f, 1.0f)
    private var manualSidebarOpen = false
    private var lastNavigationDirection: ControllerDirection? = null

    private data class RouteFocusMemory(
        val focusedNodeId: String?,
        val lastFocusedByZone: Map<ControllerFocusZone, String>,
        val lastFocusedByGroup: Map<String, String>,
    )

    private const val PENDING_RESTORE_POLL_MS = 40L
    private const val PENDING_RESTORE_TIMEOUT_MS = 1500L

    private val routeFocusHistory = mutableMapOf<String, RouteFocusMemory>()
    private var pendingRestoredNodeId: String? = null
    private var pendingRestoredAt = 0L
    private var pendingRestoreFallbackJob: Job? = null
    private var isInternalCleanupFocus: Boolean = false

    private val handlerStack = mutableListOf<Pair<String, ControllerGlobalHandlers>>()
    private var customPlayerEventHandler: ((ControllerEvent) -> Boolean)? = null

    fun setPlayerEventHandler(handler: ((ControllerEvent) -> Boolean)?) {
        customPlayerEventHandler = handler
    }

    fun registerGlobalHandlers(key: String, handlers: ControllerGlobalHandlers) {
        handlerStack.removeAll { it.first == key }
        handlerStack.add(key to handlers)
    }

    fun unregisterGlobalHandlers(key: String) {
        handlerStack.removeAll { it.first == key }
    }

    fun registerVerticalScrollable(
        lazyListState: LazyListState? = null,
        scrollState: ScrollState? = null,
        lazyGridState: LazyGridState? = null,
        scope: CoroutineScope? = null,
    ) {
        if (scope != null) activeCoroutineScope = scope
        if (scope == null) return
        registeredScrollables.removeAll {
            (lazyListState != null && it.lazyListState === lazyListState) ||
            (scrollState != null && it.scrollState === scrollState) ||
            (lazyGridState != null && it.lazyGridState === lazyGridState)
        }
        registeredScrollables.add(ControllerScrollableEntry(lazyListState, scrollState, lazyGridState, scope))
    }

    fun unregisterVerticalScrollable(
        lazyListState: LazyListState? = null,
        scrollState: ScrollState? = null,
        lazyGridState: LazyGridState? = null,
    ) {
        registeredScrollables.removeAll {
            (lazyListState != null && it.lazyListState === lazyListState) ||
            (scrollState != null && it.scrollState === scrollState) ||
            (lazyGridState != null && it.lazyGridState === lazyGridState)
        }
    }

    /** Records the on-screen bounds of a registered scroll container. */
    internal fun updateScrollableViewport(
        lazyListState: LazyListState? = null,
        scrollState: ScrollState? = null,
        lazyGridState: LazyGridState? = null,
        topInRoot: Float,
        height: Float,
        leftInRoot: Float = Float.NaN,
        width: Float = 0f,
    ) {
        registeredScrollables.firstOrNull {
            (lazyListState != null && it.lazyListState === lazyListState) ||
            (scrollState != null && it.scrollState === scrollState) ||
            (lazyGridState != null && it.lazyGridState === lazyGridState)
        }?.let { entry ->
            entry.viewportTopInRoot = topInRoot
            entry.viewportHeight = height
            entry.viewportLeftInRoot = leftInRoot
            entry.viewportWidth = width
        }
    }

    internal fun getActiveScrollable(): ControllerScrollableEntry? {
        val valid = registeredScrollables.filter { entry ->
            val l = entry.lazyListState
            val s = entry.scrollState
            val g = entry.lazyGridState
            (l != null && l.layoutInfo.visibleItemsInfo.isNotEmpty()) ||
            (g != null && g.layoutInfo.visibleItemsInfo.isNotEmpty()) ||
            (s != null && s.maxValue > 0) ||
            (l != null) || (g != null)
        }
        return valid.lastOrNull { entry ->
            entry.lazyListState?.layoutInfo?.visibleItemsInfo?.isNotEmpty() == true ||
            entry.lazyGridState?.layoutInfo?.visibleItemsInfo?.isNotEmpty() == true
        } ?: valid.lastOrNull() ?: registeredScrollables.lastOrNull()
    }

    /**
     * Keeps the spatial selection on screen after a programmatic or lazy-list scroll.
     *
     * Lazy containers can keep an item composed while it leaves the viewport, so the focused node
     * stays "valid" but is no longer visible and its ring disappears. When that happens, move the
     * selection to the nearest visible content item without scrolling again.
     */
    internal fun ensureFocusWithinActiveViewport() {
        val entry = getActiveScrollable() ?: return
        val viewportTop = entry.viewportTopInRoot.takeIf { it.isFinite() } ?: return
        val viewportHeight = entry.viewportHeight
        if (viewportHeight <= 0f) return
        val viewportBottom = viewportTop + viewportHeight
        val viewportLeft = entry.viewportLeftInRoot.takeIf { it.isFinite() } ?: Float.NEGATIVE_INFINITY
        val viewportRight = if (viewportLeft.isFinite()) viewportLeft + entry.viewportWidth else Float.POSITIVE_INFINITY

        val current = _focusedNodeId.value?.let { nodes[it] }?.takeIf { it.isVisibleAndValid } ?: return
        if (current.zone != ControllerFocusZone.Content) return

        // Only act when the focused item is completely outside the viewport. A card that merely
        // peeks in at the bottom (the next row) must keep the focus, otherwise the ring jumps to
        // the row below while the user is still on the current one.
        val bounds = current.boundsInRoot
        val overlapsVertically = bounds.bottom > viewportTop + 2f && bounds.top < viewportBottom - 2f
        if (overlapsVertically) return

        val candidates = nodes.values.filter {
            it.zone == ControllerFocusZone.Content &&
                it.id != current.id &&
                it.isVisibleAndValid &&
                it.boundsInRoot.top >= viewportTop + 2f &&
                it.boundsInRoot.bottom <= viewportBottom - 2f &&
                it.boundsInRoot.center.x in viewportLeft..viewportRight
        }
        if (candidates.isEmpty()) return

        val sameGroup = candidates.filter { it.groupKey != null && it.groupKey == current.groupKey }
        val pool = sameGroup.ifEmpty { candidates }
        val target = pool.minByOrNull { abs(it.boundsInRoot.center.y - bounds.center.y) } ?: return
        focusNodeInternal(target, triggerScroll = false)
    }

    fun setNavigationZoneExpanded(expanded: Boolean) {
        _isNavigationZoneExpanded.value = expanded
    }

    private var activeRouteKey: String? = null
    private var hasUserNavigatedOnCurrentRoute: Boolean = false

    private fun saveCurrentRouteFocusMemory(overrideNodeId: String? = null) {
        val routeKey = activeRouteKey ?: return
        val targetId = overrideNodeId ?: _focusedNodeId.value ?: lastFocusedByZone[ControllerFocusZone.Content]
        if (targetId != null) {
            routeFocusHistory[routeKey] = RouteFocusMemory(
                focusedNodeId = targetId,
                lastFocusedByZone = HashMap(lastFocusedByZone),
                lastFocusedByGroup = HashMap(lastFocusedByGroup),
            )
        }
    }

    fun onRouteOrTabChanged(routeKey: Any? = null) {
        val newRouteStr = routeKey?.toString()
        val routeChanged = activeRouteKey != null && activeRouteKey != newRouteStr
        if (routeChanged) {
            if (!isModalOverlayActive) {
                yieldedToCompose = false
            }
            baseRouteYieldedToCompose = false
            baseRouteFocusedNodeId = null
            saveCurrentRouteFocusMemory()
            _routeGeneration.value = _routeGeneration.value + 1
        }
        activeRouteKey = newRouteStr

        // Purge nodes whose enabled is false or whose bounds are empty
        val invalidIds = nodes.entries.filter { !it.value.isVisibleAndValid }.map { it.key }
        invalidIds.forEach { nodes.remove(it) }

        if (routeChanged) {
            pendingRestoreFallbackJob?.cancel()
            val savedMemory = newRouteStr?.let { routeFocusHistory[it] }
            if (savedMemory != null && savedMemory.focusedNodeId != null) {
                lastFocusedByZone.clear()
                lastFocusedByZone.putAll(savedMemory.lastFocusedByZone)
                lastFocusedByGroup.clear()
                lastFocusedByGroup.putAll(savedMemory.lastFocusedByGroup)
                manualSidebarOpen = false
                hasUserNavigatedOnCurrentRoute = true
                _isNavigationZoneExpanded.value = false

                val targetId = savedMemory.focusedNodeId
                val existingNode = nodes[targetId]?.takeIf { it.isVisibleAndValid }
                if (existingNode != null) {
                    pendingRestoredNodeId = null
                    focusNodeInternal(
                        existingNode,
                        triggerScroll = true,
                        suppressVerticalScroll = true,
                        suppressHorizontalScroll = false,
                    )
                    updateVisibleOverlayNodeStatus()
                    return
                } else {
                    _focusedNodeId.value = null
                    _focusedNodeSnapshot.value = null
                    pendingRestoredNodeId = targetId
                    pendingRestoredAt = System.currentTimeMillis()
                    val scope = activeCoroutineScope ?: nodes.values.firstNotNullOfOrNull { it.coroutineScope }
                    pendingRestoreFallbackJob = scope?.launch {
                        var waited = 0L
                        while (pendingRestoredNodeId == targetId && waited < PENDING_RESTORE_TIMEOUT_MS) {
                            delay(PENDING_RESTORE_POLL_MS)
                            waited += PENDING_RESTORE_POLL_MS
                            if (nodes[targetId]?.isVisibleAndValid == true) break
                        }
                        if (pendingRestoredNodeId == targetId) {
                            val lateNode = nodes[targetId]?.takeIf { it.isVisibleAndValid }
                            pendingRestoredNodeId = null
                            if (lateNode != null) {
                                focusNodeInternal(
                                    lateNode,
                                    triggerScroll = true,
                                    suppressVerticalScroll = true,
                                    suppressHorizontalScroll = false,
                                )
                            } else {
                                ensureValidFocus()
                            }
                        }
                    }
                    updateVisibleOverlayNodeStatus()
                    return
                }
            } else {
                pendingRestoredNodeId = null
                _focusedNodeId.value = null
                _focusedNodeSnapshot.value = null
                lastFocusedByZone.clear()
                lastFocusedByGroup.clear()
                manualSidebarOpen = false
                hasUserNavigatedOnCurrentRoute = false
                _isNavigationZoneExpanded.value = false
            }
        } else {
            val current = _focusedNodeId.value?.let { nodes[it] }
            if (current == null || !current.isVisibleAndValid) {
                _focusedNodeId.value = null
                _focusedNodeSnapshot.value = null
            }
        }
        updateVisibleOverlayNodeStatus()
        ensureValidFocus()
    }

    internal fun upsertNode(node: ControllerFocusNode) {
        nodes[node.id] = node
        updateVisibleOverlayNodeStatus()
        if (!ControllerManager.isNavigationActive.value) return
        val currentId = _focusedNodeId.value
        val activeOverlayNodes = activeOverlayNodes()
        if (activeOverlayNodes.isNotEmpty()) {
            val currentNode = currentId?.let { nodes[it] }
            if (currentNode == null || !isActiveOverlayNode(currentNode)) {
                val target = activeOverlayNodes.firstOrNull { it.isDefaultFocus }
                    ?: activeOverlayNodes.minWithOrNull(compareBy({ it.boundsInRoot.top }, { it.boundsInRoot.left }))
                if (target != null) {
                    focusNodeInternal(target, triggerScroll = false)
                }
            } else if (currentNode.id == node.id) {
                _focusedNodeSnapshot.value = node.toSnapshot()
            }
            return
        }
        if (isModalOverlayActive) return

        val pendingId = pendingRestoredNodeId
        if (pendingId != null) {
            if (node.id == pendingId && node.isVisibleAndValid) {
                pendingRestoreFallbackJob?.cancel()
                pendingRestoredNodeId = null
                _isNavigationZoneExpanded.value = false
                focusNodeInternal(
                    node,
                    triggerScroll = true,
                    suppressVerticalScroll = true,
                    suppressHorizontalScroll = false,
                )
                return
            }
            if (System.currentTimeMillis() - pendingRestoredAt < PENDING_RESTORE_TIMEOUT_MS) return
        }

        if (currentId == node.id) {
            _focusedNodeSnapshot.value = node.toSnapshot()
            return
        }

        val currentNode = currentId?.let { nodes[it] }
        if (node.zone == ControllerFocusZone.Content && node.isVisibleAndValid) {
            val shouldPromoteDefaultNode = node.isDefaultFocus &&
                !hasUserNavigatedOnCurrentRoute &&
                currentNode?.isDefaultFocus != true
            if (shouldPromoteDefaultNode || currentNode == null || !currentNode.isVisibleAndValid || (currentNode.zone == ControllerFocusZone.Navigation && !manualSidebarOpen)) {
                if (node.isDefaultFocus || currentId == null || currentNode?.zone == ControllerFocusZone.Navigation) {
                    val contentNodes = nodes.values.filter { it.zone == ControllerFocusZone.Content && it.isVisibleAndValid }
                    val rememberedId = lastFocusedByZone[ControllerFocusZone.Content]
                    val rememberedNode = rememberedId?.let { id -> contentNodes.firstOrNull { it.id == id } }
                    val settingsSidebarTopNode = contentNodes
                        .filter { it.groupKey == "settings_sidebar" }
                        .minByOrNull { it.boundsInRoot.top }
                    val target = if (hasUserNavigatedOnCurrentRoute && rememberedNode != null) {
                        rememberedNode
                    } else {
                        // Several rows may mark their first card as the default entry point. Pick the
                        // topmost one (then leftmost) so the initial selection is the first card of
                        // the first shelf, not whichever row happened to compose first.
                        contentNodes.filter { it.isDefaultFocus }
                            .minWithOrNull(
                                compareBy<ControllerFocusNode> { (it.boundsInRoot.top / 32f).toInt() }
                                    .thenBy { it.boundsInRoot.left },
                            )
                            ?: rememberedNode
                            ?: settingsSidebarTopNode
                            ?: contentNodes.minWithOrNull(
                                compareBy<ControllerFocusNode> { (it.boundsInRoot.top / 32f).toInt() }
                                    .thenBy { it.boundsInRoot.left },
                            )
                    }
                    if (target != null) {
                        _isNavigationZoneExpanded.value = false
                        focusNodeInternal(target, triggerScroll = false)
                        return
                    }
                }
            }
        }
    }

    internal fun removeNode(id: String) {
        val removed = nodes.remove(id)
        updateVisibleOverlayNodeStatus()
        if (!ControllerManager.isNavigationActive.value && _focusedNodeId.value != id) return
        if (_focusedNodeId.value == id) {
            _focusedNodeId.value = null
            _focusedNodeSnapshot.value = null
            isInternalCleanupFocus = true
            try {
                // If an overlay just closed, restore Content focus unless Navigation focus is actively selected
                if (removed?.zone == ControllerFocusZone.Overlay) {
                    val remainingOverlay = activeOverlayNodes()
                    if (remainingOverlay.isNotEmpty()) {
                        focusNodeInternal(remainingOverlay.first(), triggerScroll = false)
                        return
                    }
                    if (hasExplicitModalOverlay) {
                        // The modal overlay is still open (for example after swapping from action
                        // rows to a Compose form); leave spatial focus empty so the popup's own
                        // Compose focus manager handles arrows instead of focusing the page behind.
                        return
                    }
                    val currentNav = _focusedNodeId.value?.let { nodes[it] }?.takeIf { it.isVisibleAndValid }
                    if (currentNav?.zone == ControllerFocusZone.Navigation) {
                        return
                    }
                    val restoredContentId = lastFocusedByZone[ControllerFocusZone.Content]
                    val restoredContent = restoredContentId?.let { nodes[it] }?.takeIf(::canSpatiallyFocus)
                    if (restoredContent != null) {
                        focusNodeInternal(restoredContent, triggerScroll = false)
                        return
                    }
                }
                if (pendingRestoredNodeId == null) {
                    ensureValidFocus(preferBounds = removed?.boundsInRoot, preferZone = removed?.zone)
                }
            } finally {
                isInternalCleanupFocus = false
            }
        }
    }

    /**
     * Scrolls the active container by one page. Used on Compose-driven screens where Compose focus
     * reaches the last focusable element but the page still has content below/above it.
     */
    fun scrollActivePage(down: Boolean): Boolean {
        if (isModalOverlayActive) return false
        val entry = getActiveScrollable() ?: return false
        val listState = entry.lazyListState
        val gridState = entry.lazyGridState
        val scrollState = entry.scrollState
        val viewport = listState?.layoutInfo?.viewportSize?.height?.toFloat()
            ?: gridState?.layoutInfo?.viewportSize?.height?.toFloat()
            ?: 720f
        val delta = if (down) viewport * 0.7f else -viewport * 0.7f
        entry.scope.launch {
            when {
                listState != null -> runCatching { listState.scrollBy(delta) }
                gridState != null -> runCatching { gridState.scrollBy(delta) }
                scrollState != null -> runCatching { scrollState.scrollBy(delta) }
            }
        }
        return true
    }

    /** Focuses the topmost node of a group (used by popups and sheets). */
    fun focusFirstInGroup(groupKey: String): Boolean {
        val node = nodes.values
            .filter { it.groupKey == groupKey && canSpatiallyFocus(it) }
            .minWithOrNull(compareBy({ it.boundsInRoot.top }, { it.boundsInRoot.left }))
            ?: return false
        return focusNodeInternal(node, triggerScroll = false)
    }

    fun requestFocus(id: String, triggerScroll: Boolean = true): Boolean {
        val node = nodes[id]?.takeIf(::canSpatiallyFocus) ?: return false
        hasUserNavigatedOnCurrentRoute = true
        return focusNodeInternal(node, triggerScroll = triggerScroll)
    }

    /**
     * Explicitly moves spatial focus into the navigation rail or top bar (e.g. Ctrl+B or Menu).
     * Records explicit navigation ownership ([manualSidebarOpen]) so subsequent content updates
     * or window resizes do not steal focus back to content.
     */
    fun focusNavigationItem(vararg candidateIds: String): Boolean {
        if (isModalOverlayActive || deferNavigationToCompose) return false
        val wasYielded = yieldedToCompose
        yieldedToCompose = false
        val target = candidateIds.firstNotNullOfOrNull { id ->
            nodes[id]?.takeIf { it.zone == ControllerFocusZone.Navigation && canSpatiallyFocus(it) }
        }
        if (target == null) {
            yieldedToCompose = wasYielded
            return false
        }
        hasUserNavigatedOnCurrentRoute = true
        manualSidebarOpen = true
        val focused = focusNodeInternal(target, triggerScroll = false)
        if (!focused) {
            manualSidebarOpen = false
            yieldedToCompose = wasYielded
        }
        return focused
    }

    fun clearFocusInZone(zone: ControllerFocusZone) {
        val current = _focusedNodeId.value?.let { nodes[it] }
        if (current?.zone == zone) {
            _focusedNodeId.value = null
            _focusedNodeSnapshot.value = null
        }
    }

    /** Drops the spatial selection, e.g. when a Compose-driven gate (profile picker) takes over. */
    fun clearFocus() {
        _focusedNodeId.value = null
        _focusedNodeSnapshot.value = null
    }

    fun ensureValidFocus(
        preferBounds: Rect? = null,
        preferZone: ControllerFocusZone? = null,
    ): Boolean {
        if (yieldedToCompose) return false
        val overlayNodes = activeOverlayNodes()
        if (overlayNodes.isNotEmpty()) {
            val current = _focusedNodeId.value?.let { nodes[it] }
            if (current != null && isActiveOverlayNode(current)) {
                return true
            }
            val target = overlayNodes.firstOrNull { it.isDefaultFocus }
                ?: overlayNodes.minWithOrNull(compareBy({ it.boundsInRoot.top }, { it.boundsInRoot.left }))
            if (target != null) {
                return focusNodeInternal(target, triggerScroll = false)
            }
        }

        // While focus is yielded to Compose, or a modal overlay is open without spatial Overlay
        // nodes (e.g. a form sheet, dialog, or rating panel), or while the current route defers to
        // Compose, never focus background Content or Navigation nodes.
        if (yieldedToCompose || isModalOverlayActive || deferNavigationToCompose) {
            return false
        }

        if (pendingRestoredNodeId != null) {
            val pendingNode = nodes[pendingRestoredNodeId]?.takeIf { it.isVisibleAndValid }
            if (pendingNode != null) {
                pendingRestoreFallbackJob?.cancel()
                pendingRestoredNodeId = null
                focusNodeInternal(
                    pendingNode,
                    triggerScroll = true,
                    suppressVerticalScroll = true,
                    suppressHorizontalScroll = false,
                )
                return true
            }
            return false
        }

        val current = _focusedNodeId.value?.let { nodes[it] }
        if (current != null && current.isVisibleAndValid) {
            return true
        }

        val contentNodes = nodes.values.filter { it.zone == ControllerFocusZone.Content && it.isVisibleAndValid }
        if (contentNodes.isNotEmpty()) {
            // On Home prefer real shelf posters over header/search nodes when no memory is available,
            // so returning from a detail screen never parks focus in the search field.
            val candidates = if (isHomeTabActive) {
                contentNodes.filter { it.groupKey?.startsWith("shelf_") == true }.ifEmpty { contentNodes }
            } else {
                contentNodes
            }
            val routeSavedId = activeRouteKey?.let { routeFocusHistory[it]?.focusedNodeId }
            val rememberedId = routeSavedId ?: lastFocusedByZone[ControllerFocusZone.Content]
            val remembered = rememberedId?.let { id -> contentNodes.firstOrNull { it.id == id } }
            if (remembered != null) {
                focusNodeInternal(remembered, triggerScroll = false)
                return true
            }
            if (preferBounds != null && preferZone == ControllerFocusZone.Content) {
                val nearest = candidates.minByOrNull {
                    hypot(
                        (it.boundsInRoot.center.x - preferBounds.center.x).toDouble(),
                        (it.boundsInRoot.center.y - preferBounds.center.y).toDouble(),
                    )
                }
                if (nearest != null) {
                    focusNodeInternal(nearest, triggerScroll = false)
                    return true
                }
            }
            val defaultNode = candidates.firstOrNull { it.isDefaultFocus }
            val settingsSidebarTopNode = candidates
                .filter { it.groupKey == "settings_sidebar" }
                .minByOrNull { it.boundsInRoot.top }
            val topLeftNode = candidates.minWithOrNull(
                compareBy<ControllerFocusNode> { (it.boundsInRoot.top / 32f).toInt() }
                    .thenBy { it.boundsInRoot.left },
            )
            val chosen = defaultNode ?: remembered ?: settingsSidebarTopNode ?: topLeftNode
            if (chosen != null) {
                focusNodeInternal(chosen, triggerScroll = false)
                return true
            }
        }

        // Only fall back to the navigation rail when the user explicitly entered it. Screens that
        // are not instrumented with controllerFocusable must keep using Compose's directional focus
        // search instead of having their arrow keys silently consumed by the sidebar.
        if (manualSidebarOpen) {
            val navNodes = nodes.values.filter { it.zone == ControllerFocusZone.Navigation && it.isVisibleAndValid }
            if (navNodes.isNotEmpty()) {
                val chosen = navNodes.firstOrNull { it.isDefaultFocus } ?: navNodes.first()
                focusNodeInternal(chosen, triggerScroll = false)
                return true
            }
        }
        return false
    }

    fun focusNodeById(id: String, triggerScroll: Boolean = true): Boolean {
        hasUserNavigatedOnCurrentRoute = true
        val node = nodes[id]?.takeIf(::canSpatiallyFocus)
        if (node != null) {
            pendingRestoreFallbackJob?.cancel()
            pendingRestoredNodeId = null
            return focusNodeInternal(node, triggerScroll = triggerScroll)
        }
        if (!isModalOverlayActive && !deferNavigationToCompose) {
            pendingRestoredNodeId = id
        }
        return false
    }

    private fun focusNodeInternal(
        node: ControllerFocusNode,
        triggerScroll: Boolean,
        suppressVerticalScroll: Boolean = false,
        suppressHorizontalScroll: Boolean = false,
        direction: ControllerDirection? = null,
    ): Boolean {
        // On Compose-driven routes (when no modal overlay is active) or for non-Overlay nodes
        // while a modal overlay owns the screen, the engine must not draw its ring.
        if (!canSpatiallyFocus(node)) {
            if (!isModalOverlayActive || _focusedNodeId.value?.let { nodes[it]?.zone } != ControllerFocusZone.Overlay) {
                _focusedNodeId.value = null
                _focusedNodeSnapshot.value = null
            }
            return false
        }
        val previousId = _focusedNodeId.value
        _focusedNodeId.value = node.id
        _focusedNodeSnapshot.value = node.toSnapshot()
        if (!isInternalCleanupFocus) {
            lastFocusedByZone[node.zone] = node.id
            node.groupKey?.let { group ->
                lastFocusedByGroup[group] = node.id
            }
            if (node.zone == ControllerFocusZone.Content) {
                saveCurrentRouteFocusMemory(node.id)
            }
        }
        if (node.zone == ControllerFocusZone.Navigation) {
            if (!isInternalCleanupFocus) {
                manualSidebarOpen = true
            }
            _isNavigationZoneExpanded.value = true
            _isTopBarVisibleByScroll.value = true
            invokeGlobalHandler { it.onEnterNavigationZone?.invoke(); false }
        } else if (node.zone == ControllerFocusZone.Content && (_isNavigationZoneExpanded.value || manualSidebarOpen)) {
            _isNavigationZoneExpanded.value = false
            manualSidebarOpen = false
            invokeGlobalHandler { it.onExitNavigationZone?.invoke(); false }
        }
        if (previousId != null && previousId != node.id && ControllerManager.isNavigationActive.value) {
            ControllerSoundPlayer.playNavigate()
        }
        if (triggerScroll) {
            node.onFocusedWithOption?.invoke(!suppressVerticalScroll) ?: node.onFocused?.invoke()
            if (!suppressVerticalScroll) {
                scrollVerticalContainerToNode(node, direction)
            }
            if (node.rowLazyListState != null && !suppressHorizontalScroll) {
                val effectiveDirection = direction ?: lastNavigationDirection
                scrollHorizontalContainerToNode(node, effectiveDirection)
            }
        }
        return true
    }

    private var isNavigatingLazyRow = false

    fun navigateLazyRowIndex(
        lazyListState: LazyListState,
        targetIndex: Int,
        totalItems: Int,
        isMovingRight: Boolean,
        coroutineScope: CoroutineScope,
        targetFocusId: String,
        edgeMarginPx: Float = 80f,
    ): Boolean {
        if (targetIndex < 0 || targetIndex >= totalItems) return false

        val layoutInfo = lazyListState.layoutInfo
        val viewportStart = layoutInfo.viewportStartOffset.toFloat()
        val viewportEnd = layoutInfo.viewportEndOffset.toFloat().takeIf { it > 100f } ?: 1920f
        val leftSafeZone = max(0f, viewportStart + edgeMarginPx)
        val rightSafeZone = (viewportEnd - max(layoutInfo.afterContentPadding.toFloat(), edgeMarginPx)).coerceAtLeast(leftSafeZone + 100f)

        val targetItem = layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetIndex }

        isNavigatingLazyRow = true
        activeHorizontalScrollJob?.cancel()

        if (targetItem != null) {
            val itemStart = targetItem.offset.toFloat()
            val itemEnd = (targetItem.offset + targetItem.size).toFloat()

            if (isMovingRight) {
                if (itemEnd <= rightSafeZone) {
                    requestFocus(targetFocusId, triggerScroll = false)
                    isNavigatingLazyRow = false
                    return true
                } else {
                    val delta = (itemEnd - rightSafeZone + 24f).coerceAtLeast(0f)
                    requestFocus(targetFocusId, triggerScroll = false)
                    activeHorizontalScrollJob = coroutineScope.launch {
                        try {
                            runCatching {
                                lazyListState.animateScrollBy(delta, tween(170, easing = SnappyEaseOut))
                            }
                            for (attempt in 0..5) {
                                if (requestFocus(targetFocusId, triggerScroll = false)) break
                                delay(30)
                            }
                        } finally {
                            isNavigatingLazyRow = false
                        }
                    }
                    return true
                }
            } else {
                // Moving Left
                if (targetIndex == 0) {
                    requestFocus(targetFocusId, triggerScroll = false)
                    if (lazyListState.firstVisibleItemIndex == 0 && lazyListState.firstVisibleItemScrollOffset == 0) {
                        isNavigatingLazyRow = false
                    } else {
                        activeHorizontalScrollJob = coroutineScope.launch {
                            try {
                                runCatching { lazyListState.animateScrollToItem(0, 0) }
                                for (attempt in 0..5) {
                                    if (requestFocus(targetFocusId, triggerScroll = false)) break
                                    delay(30)
                                }
                            } finally {
                                isNavigatingLazyRow = false
                            }
                        }
                    }
                    return true
                }

                if (itemStart >= leftSafeZone) {
                    requestFocus(targetFocusId, triggerScroll = false)
                    isNavigatingLazyRow = false
                    return true
                } else {
                    val delta = itemStart - leftSafeZone - 24f
                    requestFocus(targetFocusId, triggerScroll = false)
                    activeHorizontalScrollJob = coroutineScope.launch {
                        try {
                            runCatching {
                                lazyListState.animateScrollBy(delta, tween(170, easing = SnappyEaseOut))
                            }
                            for (attempt in 0..5) {
                                if (requestFocus(targetFocusId, triggerScroll = false)) break
                                delay(30)
                            }
                        } finally {
                            isNavigatingLazyRow = false
                        }
                    }
                    return true
                }
            }
        } else {
            // Target item is off-screen (not yet in visibleItemsInfo)
            if (isMovingRight) {
                val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()
                val avgSize = layoutInfo.visibleItemsInfo.map { it.size }.average().toFloat().takeIf { it > 20f } ?: 220f
                val delta = if (lastVisible != null) {
                    ((lastVisible.offset + lastVisible.size) - rightSafeZone + avgSize + 32f).coerceAtLeast(avgSize)
                } else {
                    avgSize + edgeMarginPx
                }
                activeHorizontalScrollJob = coroutineScope.launch {
                    try {
                        runCatching {
                            lazyListState.animateScrollBy(delta, tween(180, easing = SnappyEaseOut))
                        }
                        for (attempt in 0..6) {
                            if (requestFocus(targetFocusId, triggerScroll = true)) break
                            delay(30)
                        }
                    } finally {
                        isNavigatingLazyRow = false
                    }
                }
                return true
            } else {
                // Moving Left off-screen
                if (targetIndex == 0) {
                    activeHorizontalScrollJob = coroutineScope.launch {
                        try {
                            runCatching { lazyListState.animateScrollToItem(0, 0) }
                            for (attempt in 0..6) {
                                if (requestFocus(targetFocusId, triggerScroll = false)) break
                                delay(30)
                            }
                        } finally {
                            isNavigatingLazyRow = false
                        }
                    }
                } else {
                    val firstVisible = layoutInfo.visibleItemsInfo.firstOrNull()
                    val avgSize = layoutInfo.visibleItemsInfo.map { it.size }.average().toFloat().takeIf { it > 20f } ?: 220f
                    val delta = if (firstVisible != null) {
                        (firstVisible.offset - leftSafeZone - avgSize - 32f).coerceAtMost(-avgSize)
                    } else {
                        -(avgSize + edgeMarginPx)
                    }
                    activeHorizontalScrollJob = coroutineScope.launch {
                        try {
                            runCatching {
                                lazyListState.animateScrollBy(delta, tween(180, easing = SnappyEaseOut))
                            }
                            for (attempt in 0..6) {
                                if (requestFocus(targetFocusId, triggerScroll = true)) break
                                delay(30)
                            }
                        } finally {
                            isNavigatingLazyRow = false
                        }
                    }
                }
                return true
            }
        }
    }

    private fun scrollHorizontalContainerToNode(
        node: ControllerFocusNode,
        direction: ControllerDirection? = null,
    ) {
        if (isNavigatingLazyRow) return
        val rowState = node.rowLazyListState ?: return
        val scope = node.coroutineScope ?: activeCoroutineScope ?: return

        val layoutInfo = rowState.layoutInfo
        val viewportWidth = layoutInfo.viewportSize.width.toFloat().takeIf { it > 100f }
            ?: (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset).toFloat().takeIf { it > 100f }
            ?: 1920f

        val unclipped = if (node.unclippedBoundsInRoot.width > 2f) node.unclippedBoundsInRoot else node.boundsInRoot
        val cardLeft = unclipped.left
        val cardRight = unclipped.right
        if (cardRight <= 0f && cardLeft <= 0f) return

        val safeLeft = max(layoutInfo.beforeContentPadding.toFloat(), 64f)
        val safeRight = (viewportWidth - max(layoutInfo.afterContentPadding.toFloat(), 64f)).coerceAtLeast(safeLeft + 120f)

        // 1. Vertical navigation (Up / Down) or focus restoration:
        // Keep horizontal offset stationary if card is already fully inside safe bounds; otherwise reveal it completely.
        if (direction == ControllerDirection.Up || direction == ControllerDirection.Down || direction == null) {
            if (cardLeft >= safeLeft && cardRight <= safeRight) {
                return
            }
            if (cardRight > safeRight && rowState.canScrollForward) {
                val delta = (cardRight - safeRight + 24f).coerceAtLeast(0f)
                if (delta > 2f) {
                    activeHorizontalScrollJob?.cancel()
                    activeHorizontalScrollJob = scope.launch {
                        runCatching { rowState.animateScrollBy(delta, tween(170, easing = SnappyEaseOut)) }
                    }
                }
            } else if (cardLeft < safeLeft && rowState.canScrollBackward) {
                if (node.rowItemIndex == 0) {
                    activeHorizontalScrollJob?.cancel()
                    activeHorizontalScrollJob = scope.launch {
                        runCatching { rowState.animateScrollToItem(0, 0) }
                    }
                } else {
                    val delta = (cardLeft - safeLeft - 24f).coerceAtMost(0f)
                    if (delta < -2f) {
                        activeHorizontalScrollJob?.cancel()
                        activeHorizontalScrollJob = scope.launch {
                            runCatching { rowState.animateScrollBy(delta, tween(170, easing = SnappyEaseOut)) }
                        }
                    }
                }
            }
            return
        }

        // 2. Horizontal Left navigation:
        // Bring the target card 100% into view on a single Left press.
        if (direction == ControllerDirection.Left) {
            val rowNodes = nodes.values.filter {
                it.rowLazyListState === rowState && it.isVisibleAndValid && !it.id.startsWith("view_all_pill_")
            }.sortedBy {
                val b = if (it.unclippedBoundsInRoot.width > 2f) it.unclippedBoundsInRoot else it.boundsInRoot
                b.left
            }
            val isLeftmostNode = rowNodes.firstOrNull()?.id == node.id
            val isFirstItemInRow = node.rowItemIndex == 0 ||
                (isLeftmostNode && rowState.firstVisibleItemIndex == 0)

            if (isFirstItemInRow) {
                if (rowState.canScrollBackward || rowState.firstVisibleItemScrollOffset > 0) {
                    activeHorizontalScrollJob?.cancel()
                    activeHorizontalScrollJob = scope.launch {
                        runCatching { rowState.animateScrollToItem(0, 0) }
                    }
                }
                return
            }

            if (cardLeft < safeLeft && rowState.canScrollBackward) {
                val delta = (cardLeft - safeLeft - 24f).coerceAtMost(0f)
                if (delta < -2f) {
                    activeHorizontalScrollJob?.cancel()
                    activeHorizontalScrollJob = scope.launch {
                        runCatching { rowState.animateScrollBy(delta, tween(170, easing = SnappyEaseOut)) }
                    }
                }
            }
            return
        }

        // 3. Horizontal Right navigation:
        // Calculate using full UNCLIPPED right edge so any partially off-screen poster snaps 100% into view on the first press.
        if (cardRight > safeRight && rowState.canScrollForward) {
            val delta = (cardRight - safeRight + 24f).coerceAtLeast(0f)
            if (delta > 2f) {
                activeHorizontalScrollJob?.cancel()
                activeHorizontalScrollJob = scope.launch {
                    runCatching { rowState.animateScrollBy(delta, tween(170, easing = SnappyEaseOut)) }
                }
            }
        }
    }

    private data class FocusContentRow(
        val top: Float,
        val bottom: Float,
        val centerY: Float,
        val nodes: List<ControllerFocusNode>,
        val groupKey: String?,
        val rowLazyListState: LazyListState?,
    )

    private fun getComposedContentRows(): List<FocusContentRow> {
        val contentNodes = nodes.values
            .filter {
                it.zone == ControllerFocusZone.Content &&
                    it.isVisibleAndValid &&
                    !it.id.startsWith("view_all_pill_") &&
                    it.groupKey != "settings_sidebar" &&
                    it.groupKey != "settings_content"
            }
            .sortedBy { it.boundsInRoot.center.y }
        if (contentNodes.isEmpty()) return emptyList()

        val rows = mutableListOf<MutableList<ControllerFocusNode>>()
        for (node in contentNodes) {
            val matchingRow = rows.firstOrNull { cluster ->
                val sample = cluster.first()
                if (node.rowLazyListState != null || sample.rowLazyListState != null) {
                    node.rowLazyListState != null && node.rowLazyListState === sample.rowLazyListState
                } else if (!node.groupKey.isNullOrEmpty() || !sample.groupKey.isNullOrEmpty()) {
                    node.groupKey == sample.groupKey
                } else {
                    val sampleCenterY = cluster.map { it.boundsInRoot.center.y }.average().toFloat()
                    val verticalOverlap = min(node.boundsInRoot.bottom, sample.boundsInRoot.bottom) -
                        max(node.boundsInRoot.top, sample.boundsInRoot.top)
                    val minHeight = min(node.boundsInRoot.height, sample.boundsInRoot.height).coerceAtLeast(1f)
                    val horizontalOverlap = cluster.maxOf { member ->
                        val hOverlap = min(node.boundsInRoot.right, member.boundsInRoot.right) -
                            max(node.boundsInRoot.left, member.boundsInRoot.left)
                        val minW = min(node.boundsInRoot.width, member.boundsInRoot.width).coerceAtLeast(1f)
                        hOverlap / minW
                    }
                    horizontalOverlap < 0.45f && ((verticalOverlap / minHeight) >= 0.35f || abs(node.boundsInRoot.center.y - sampleCenterY) <= 40f)
                }
            }
            if (matchingRow != null) {
                matchingRow.add(node)
            } else {
                rows.add(mutableListOf(node))
            }
        }

        return rows.map { list ->
            val sortedList = list.sortedBy { it.boundsInRoot.left }
            val sample = sortedList.first()
            val bounds = sortedList.map {
                if (isHomeTabActive && it.rowLazyListState != null) it.unclippedBoundsInRoot else it.boundsInRoot
            }
            FocusContentRow(
                top = bounds.minOf { it.top },
                bottom = bounds.maxOf { it.bottom },
                centerY = bounds.map { it.center.y }.average().toFloat(),
                nodes = sortedList,
                groupKey = sample.groupKey,
                rowLazyListState = sample.rowLazyListState,
            )
        }.sortedBy { it.centerY }
    }

    private fun selectBestTargetNodeInRow(
        current: ControllerFocusNode,
        row: FocusContentRow,
    ): ControllerFocusNode? {
        val candidates = row.nodes.filter { !it.id.startsWith("view_all_pill_") }
        if (candidates.isEmpty()) return null

        if (!row.groupKey.isNullOrEmpty()) {
            val rememberedId = lastFocusedByGroup[row.groupKey]
            if (rememberedId != null) {
                val rememberedNode = candidates.firstOrNull { it.id == rememberedId }
                if (rememberedNode != null) return rememberedNode
            }
        }

        if (current.rowItemIndex >= 0) {
            val matchingIndexNode = candidates.firstOrNull { it.rowItemIndex == current.rowItemIndex }
            if (matchingIndexNode != null) return matchingIndexNode
        }

        val currentCenterX = current.boundsInRoot.center.x
        return candidates.minByOrNull { abs(it.boundsInRoot.center.x - currentCenterX) }
    }

    private fun scrollVerticalContainerToNode(
        node: ControllerFocusNode,
        direction: ControllerDirection? = null,
    ) {
        if (node.zone != ControllerFocusZone.Content) return
        val activeScroll = getActiveScrollable()
        val listState = activeScroll?.lazyListState
        val gridState = activeScroll?.lazyGridState
        val scrollState = activeScroll?.scrollState
        val scope = activeScroll?.scope ?: activeCoroutineScope ?: node.coroutineScope ?: return
        val bounds = node.boundsInRoot
        if (bounds.height <= 0f) return

        val isTopOfPageNode = node.groupKey == "home_hero" ||
            node.id.startsWith("home_hero_") ||
            node.id == "search_input_field" ||
            node.groupKey == "recent_searches" ||
            node.groupKey == com.nuvio.app.core.ui.TopOfPageFilterFocusGroup
        if (isTopOfPageNode) {
            _isTopBarVisibleByScroll.value = true
            activeVerticalScrollJob?.cancel()
            activeVerticalScrollJob = scope.launch {
                if (listState != null && (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0)) {
                    runCatching { listState.animateScrollToItem(0, 0) }
                } else if (gridState != null && (gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 0)) {
                    runCatching { gridState.animateScrollToItem(0, 0) }
                } else if (scrollState != null && scrollState.value > 0) {
                    runCatching { scrollState.animateScrollTo(0) }
                }
            }
            return
        }

        if (direction == ControllerDirection.Up) {
            _isTopBarVisibleByScroll.value = true
        } else if (direction == ControllerDirection.Down && isHomeTabActive) {
            _isTopBarVisibleByScroll.value = false
        }

        val enteringNavigation = isHomeTabActive && !ControllerManager.isNavigationActive.value
        val animateScroll = isHomeTabActive || activeVerticalScrollJob?.isActive != true
        activeVerticalScrollJob?.cancel()
        activeVerticalScrollJob = scope.launch {
            if (enteringNavigation) withFrameNanos { }
            val vh = listState?.layoutInfo?.viewportSize?.height?.toFloat()
                ?: gridState?.layoutInfo?.viewportSize?.height?.toFloat()
                ?: 900f
            val scaleFactor = (vh / 900f).coerceIn(0.85f, 1.6f)

            val composedRows = getComposedContentRows()
            val targetRow = composedRows.firstOrNull { row -> row.nodes.any { it.id == node.id } }

            val rowCardTop: Float
            val rowCardBottom: Float
            if (targetRow != null) {
                rowCardTop = targetRow.top
                rowCardBottom = targetRow.bottom
            } else if (node.id.startsWith("view_all_pill_")) {
                val rowBelow = composedRows.firstOrNull {
                    it.top >= node.boundsInRoot.bottom - 40f && it.top <= node.boundsInRoot.bottom + 180f
                }
                rowCardTop = rowBelow?.top ?: (node.boundsInRoot.bottom + 15f)
                rowCardBottom = rowBelow?.bottom ?: (rowCardTop + 280f * scaleFactor)
            } else {
                rowCardTop = node.boundsInRoot.top
                rowCardBottom = node.boundsInRoot.bottom
            }

            val isShelfRow = node.rowLazyListState != null || targetRow?.rowLazyListState != null ||
                (!node.groupKey.isNullOrEmpty() && node.groupKey?.startsWith("shelf_") == true) ||
                node.id.startsWith("view_all_pill_")

            val headerClearance = if (isShelfRow) 52f * scaleFactor else 0f

            val rowPill = if (isShelfRow) {
                nodes.values.firstOrNull {
                    it.zone == ControllerFocusZone.Content &&
                        it.isVisibleAndValid &&
                        it.id.startsWith("view_all_pill_") &&
                        it.boundsInRoot.bottom <= rowCardTop + 40f &&
                        it.boundsInRoot.top >= rowCardTop - 200f
                }
            } else null

            val visualTop = if (isShelfRow) {
                minOf(
                    rowPill?.boundsInRoot?.top?.let { it - 12f * scaleFactor } ?: Float.MAX_VALUE,
                    rowCardTop - headerClearance
                )
            } else {
                rowCardTop
            }

            val visualBottom = if (isShelfRow) {
                rowCardBottom + (56f * scaleFactor)
            } else {
                rowCardBottom
            }

            // Visual vertical center of the active row including title header and poster card
            val visualRowCenterY = (visualTop + visualBottom) / 2f

            // Viewport vertical center in root coordinates. The scroll container may start below a
            // header/tab bar, so use its tracked bounds instead of assuming it starts at y = 0.
            val viewportTop = activeScroll?.viewportTopInRoot?.takeIf { it.isFinite() } ?: 0f
            val viewportHeight = activeScroll?.viewportHeight?.takeIf { it > 0f } ?: vh
            val viewportCenterY = viewportTop + viewportHeight * 0.52f

            var delta = visualRowCenterY - viewportCenterY

            // Directional scroll safety:
            // When navigating UP, we must NEVER scroll down (positive delta)
            if (direction == ControllerDirection.Up && delta > 0f) {
                delta = 0f
            }
            // When navigating DOWN, we must NEVER scroll up (negative delta)
            if (direction == ControllerDirection.Down && delta < 0f) {
                delta = 0f
            }

            // If non-shelf vertical content is already fully visible inside viewport safe margins, do not scroll
            val topChromeSafeMargin = viewportTop + 85f * scaleFactor
            val bottomSafeMargin = viewportTop + viewportHeight - (40f * scaleFactor)
            if (!isShelfRow && visualTop >= topChromeSafeMargin && visualBottom <= bottomSafeMargin) {
                delta = 0f
            }

            // When navigating horizontally within the same row, suppress vertical micro-jitter
            if (direction == ControllerDirection.Left || direction == ControllerDirection.Right) {
                if (abs(delta) < 32f) return@launch
            }

            // Boundary clamping at top of container: never overscroll past offset 0
            if (delta < 0f) {
                val maxScrollUp = if (listState?.firstVisibleItemIndex == 0) {
                    listState.firstVisibleItemScrollOffset.toFloat()
                } else if (gridState?.firstVisibleItemIndex == 0) {
                    gridState.firstVisibleItemScrollOffset.toFloat()
                } else if (scrollState != null) {
                    scrollState.value.toFloat()
                } else {
                    Float.MAX_VALUE
                }
                delta = delta.coerceAtLeast(-maxScrollUp)

                if (visualTop >= topChromeSafeMargin && (visualTop - delta) > (topChromeSafeMargin + 80f)) {
                    val clampedDelta = visualTop - topChromeSafeMargin
                    if (clampedDelta > delta) {
                        delta = clampedDelta
                    }
                }
            }

            if (abs(delta) > 4f) {
                val container: ScrollableState? = listState ?: gridState ?: scrollState
                container?.let { runCatching { it.focusScrollBy(delta, animated = animateScroll) } }
            }
        }
    }

    private suspend fun ScrollableState.focusScrollBy(delta: Float, animated: Boolean) {
        scroll(MutatePriority.UserInput) {
            if (!animated) {
                scrollBy(delta)
                return@scroll
            }
            var scrolled = 0f
            animate(0f, delta, animationSpec = tween(200, easing = SnappyEaseOut)) { value, _ ->
                scrolled += scrollBy(value - scrolled)
            }
        }
    }
    fun handleEvent(event: ControllerEvent): Boolean {
        // If native player is active and handles the event directly, delegate first
        val overlayNodes = activeOverlayNodes()
        if (!isModalOverlayActive && overlayNodes.isEmpty()) {
            val playerHandler = customPlayerEventHandler
            if (playerHandler != null && playerHandler(event)) {
                return true
            }
        }

        // When focus has been explicitly handed off to Compose (Tab or arrowing into a Compose
        // control), keep Navigate/DPad/A in Compose while letting B/back and shell actions through.
        if (yieldedToCompose) {
            when (event) {
                is ControllerEvent.Navigate -> return false
                is ControllerEvent.ButtonPressed -> when (event.button) {
                    XboxButton.A,
                    XboxButton.DPadUp,
                    XboxButton.DPadDown,
                    XboxButton.DPadLeft,
                    XboxButton.DPadRight,
                    -> return false
                    else -> Unit
                }
                else -> Unit
            }
        }

        // While a modal overlay is open without spatial Overlay nodes (e.g. a form sheet, dialog,
        // or rating panel), or on Compose-driven routes without an active overlay, let the Compose
        // focus bridge move/activate focus inside the active window/popup.
        if (isModalOverlayActive) {
            if (overlayNodes.isEmpty()) {
                when (event) {
                    is ControllerEvent.Navigate -> return false
                    is ControllerEvent.ButtonPressed -> when (event.button) {
                        XboxButton.A,
                        XboxButton.DPadUp,
                        XboxButton.DPadDown,
                        XboxButton.DPadLeft,
                        XboxButton.DPadRight,
                        -> return false
                        else -> Unit
                    }
                    else -> Unit
                }
            }
        } else if (deferNavigationToCompose) {
            when (event) {
                is ControllerEvent.Navigate -> return false
                is ControllerEvent.ButtonPressed -> if (event.button == XboxButton.A) return false
                else -> Unit
            }
        }

        return when (event) {
            is ControllerEvent.Navigate -> handleNavigate(event.direction)
            is ControllerEvent.ButtonPressed -> handleButtonPressed(event.button)
            is ControllerEvent.ButtonReleased -> false
            is ControllerEvent.AnalogScroll -> handleAnalogScroll(event.dx, event.dy)
        }
    }

    private fun handleAnalogScroll(dx: Float, dy: Float): Boolean {
        if (isModalOverlayActive) return false
        val activeScroll = getActiveScrollable()
        val listState = activeScroll?.lazyListState
        val gridState = activeScroll?.lazyGridState
        val scrollState = activeScroll?.scrollState
        val scope = activeScroll?.scope ?: activeCoroutineScope ?: nodes.values.firstNotNullOfOrNull { it.coroutineScope } ?: return false
        if (abs(dy) > 0.05f) {
            _isTopBarVisibleByScroll.value = dy < 0f
            val pixels = dy * 32f
            if (listState != null) {
                scope.launch { runCatching { listState.scrollBy(pixels) } }
                return true
            } else if (gridState != null) {
                scope.launch { runCatching { gridState.scrollBy(pixels) } }
                return true
            } else if (scrollState != null) {
                scope.launch { runCatching { scrollState.scrollBy(pixels) } }
                return true
            }
        }
        if (abs(dx) > 0.1f) {
            val current = _focusedNodeId.value?.let { nodes[it] }
            val rowState = current?.rowLazyListState
            if (rowState != null) {
                val pixels = dx * 24f
                scope.launch { runCatching { rowState.scrollBy(pixels) } }
                return true
            }
        }
        return false
    }

    private fun handleButtonPressed(button: XboxButton): Boolean {
        val current = _focusedNodeId.value?.let { nodes[it] }?.takeIf(::canSpatiallyFocus)
        return when (button) {
            XboxButton.DPadUp -> handleNavigate(ControllerDirection.Up)
            XboxButton.DPadDown -> handleNavigate(ControllerDirection.Down)
            XboxButton.DPadLeft -> handleNavigate(ControllerDirection.Left)
            XboxButton.DPadRight -> handleNavigate(ControllerDirection.Right)
            XboxButton.A -> {
                ControllerSoundPlayer.playSelect()
                if (current == null) {
                    // Nothing spatially focused: seed the engine when possible, otherwise report the
                    // press as unhandled so the Compose focus bridge can activate the focused button.
                    ensureValidFocus()
                    false
                } else {
                    if (current.zone == ControllerFocusZone.Content) {
                        saveCurrentRouteFocusMemory(current.id)
                    }
                    if (current.isTextInput) {
                        PlatformVirtualKeyboard.show()
                    }
                    current.onSelect()
                    true
                }
            }
            XboxButton.B -> {
                ControllerSoundPlayer.playBack()
                if (PlatformVirtualKeyboard.isKeyboardActive) {
                    PlatformVirtualKeyboard.hide()
                    return true
                }
                PlatformVirtualKeyboard.hide()
                // When a modal overlay is on top, route Back strictly to the top modal so an
                // underlying sheet or screen cannot be dismissed behind a confirmation dialog.
                val activeTopModal = topModalOverlay
                if (activeTopModal != null) {
                    return activeTopModal.onBack?.invoke()
                        ?: invokeGlobalHandler { it.onBack?.invoke() == true }
                }
                // If currently in Sidebar/Navigation zone (and no modal overlay is open), B returns focus to Content
                if (current?.zone == ControllerFocusZone.Navigation) {
                    manualSidebarOpen = false
                    val contentNodes = nodes.values.filter { it.zone == ControllerFocusZone.Content && it.isVisibleAndValid }
                    if (contentNodes.isNotEmpty()) {
                        val remembered = lastFocusedByZone[ControllerFocusZone.Content]?.let { id ->
                            contentNodes.firstOrNull { it.id == id }
                        } ?: contentNodes.first()
                        focusNodeInternal(remembered, triggerScroll = true)
                        return true
                    }
                }
                invokeGlobalHandler { it.onBack?.invoke() == true }
            }
            XboxButton.X -> {
                val overlayActive = isModalOverlayActive
                val secondary = current
                    ?.takeIf { !overlayActive || it.zone == ControllerFocusZone.Overlay }
                    ?.onSecondaryAction
                if (secondary != null) {
                    secondary.invoke()
                    true
                } else if (overlayActive) {
                    false
                } else {
                    invokeGlobalHandler { it.onActionX?.invoke() == true }
                }
            }
            XboxButton.Y -> {
                val overlayActive = isModalOverlayActive
                // If a visible text input field exists on screen (e.g. search input field),
                // pressing Y immediately focuses it and invokes the virtual keyboard without requiring 'A' press confirmation
                val textInputNode = nodes.values.firstOrNull {
                    it.isTextInput && canSpatiallyFocus(it)
                }
                if (textInputNode != null) {
                    ControllerSoundPlayer.playSelect()
                    if (_focusedNodeId.value != textInputNode.id) {
                        focusNodeInternal(textInputNode, triggerScroll = true)
                    }
                    textInputNode.onSelect()
                    true
                } else if (overlayActive) {
                    false
                } else {
                    val tertiary = current?.onTertiaryAction
                    if (tertiary != null) {
                        tertiary.invoke()
                        true
                    } else {
                        invokeGlobalHandler { it.onActionY?.invoke() == true }
                    }
                }
            }
            XboxButton.LB -> if (isModalOverlayActive) false else invokeGlobalHandler { it.onBumperLeft?.invoke() == true }
            XboxButton.RB -> if (isModalOverlayActive) false else invokeGlobalHandler { it.onBumperRight?.invoke() == true }
            XboxButton.LT -> {
                if (isModalOverlayActive) {
                    false
                } else if (invokeGlobalHandler { it.onTriggerLeft?.invoke() == true }) {
                    true
                } else {
                    scrollPage(up = true)
                }
            }
            XboxButton.RT -> {
                if (isModalOverlayActive) {
                    false
                } else if (invokeGlobalHandler { it.onTriggerRight?.invoke() == true }) {
                    true
                } else {
                    scrollPage(up = false)
                }
            }
            XboxButton.View -> {
                if (isModalOverlayActive) {
                    false
                } else if (invokeGlobalHandler { it.onViewButton?.invoke() == true }) {
                    true
                } else {
                    toggleNavigationZoneFocus()
                }
            }
            XboxButton.Menu -> {
                if (isModalOverlayActive) {
                    false
                } else if (invokeGlobalHandler { it.onMenuButton?.invoke() == true }) {
                    true
                } else {
                    toggleNavigationZoneFocus()
                }
            }
            XboxButton.LS, XboxButton.RS -> false
        }
    }

    private fun toggleNavigationZoneFocus(): Boolean {
        if (isModalOverlayActive || deferNavigationToCompose) return false
        val current = _focusedNodeId.value?.let { nodes[it] }
        if (current?.zone == ControllerFocusZone.Navigation) {
            manualSidebarOpen = false
            val contentNodes = nodes.values.filter { it.zone == ControllerFocusZone.Content && canSpatiallyFocus(it) }
            val target = lastFocusedByZone[ControllerFocusZone.Content]?.let { id ->
                contentNodes.firstOrNull { it.id == id }
            } ?: contentNodes.firstOrNull()
            if (target != null) {
                return focusNodeInternal(target, triggerScroll = true)
            }
        } else {
            val navNodes = nodes.values.filter { it.zone == ControllerFocusZone.Navigation && canSpatiallyFocus(it) }
            val target = lastFocusedByZone[ControllerFocusZone.Navigation]?.let { id ->
                navNodes.firstOrNull { it.id == id }
            } ?: navNodes.firstOrNull { it.isDefaultFocus } ?: navNodes.firstOrNull()
            if (target != null) {
                manualSidebarOpen = true
                return focusNodeInternal(target, triggerScroll = false)
            }
        }
        return false
    }

    private fun scrollPage(up: Boolean): Boolean {
        val activeScroll = getActiveScrollable()
        val listState = activeScroll?.lazyListState
        val gridState = activeScroll?.lazyGridState
        val scrollState = activeScroll?.scrollState
        val scope = activeScroll?.scope ?: activeCoroutineScope ?: nodes.values.firstNotNullOfOrNull { it.coroutineScope } ?: return false
        val delta = if (up) -520f else 520f
        if (listState != null) {
            scope.launch {
                runCatching { listState.animateScrollBy(delta, tween(220)) }
                delay(240)
                val visibleContent = nodes.values.filter { it.zone == ControllerFocusZone.Content && it.isVisibleAndValid }
                val target = if (up) {
                    visibleContent.minByOrNull { it.boundsInRoot.top }
                } else {
                    visibleContent.maxByOrNull { it.boundsInRoot.bottom }
                }
                if (target != null) {
                    focusNodeInternal(target, triggerScroll = false)
                }
            }
            return true
        } else if (gridState != null) {
            scope.launch {
                runCatching { gridState.animateScrollBy(delta, tween(220)) }
                delay(240)
                val visibleContent = nodes.values.filter { it.zone == ControllerFocusZone.Content && it.isVisibleAndValid }
                val target = if (up) {
                    visibleContent.minByOrNull { it.boundsInRoot.top }
                } else {
                    visibleContent.maxByOrNull { it.boundsInRoot.bottom }
                }
                if (target != null) {
                    focusNodeInternal(target, triggerScroll = false)
                }
            }
            return true
        } else if (scrollState != null) {
            scope.launch {
                runCatching { scrollState.animateScrollBy(delta, tween(220)) }
            }
            return true
        }
        return false
    }

    private fun invokeGlobalHandler(block: (ControllerGlobalHandlers) -> Boolean): Boolean {
        for (i in handlerStack.indices.reversed()) {
            if (block(handlerStack[i].second)) return true
        }
        return false
    }

    private suspend fun revealHomeRow(
        listState: LazyListState,
        current: ControllerFocusNode,
        direction: ControllerDirection,
        distance: Float,
    ) {
        val step = if (direction == ControllerDirection.Down) 1 else -1
        var target: ControllerFocusNode? = null
        listState.scroll(MutatePriority.UserInput) {
            var moved = 0f
            AnimationState(0f).animateTo(step * distance, tween(200, easing = FastOutSlowInEasing)) {
                moved += scrollBy(value - moved)
                val rows = getComposedContentRows()
                val index = rows.indexOfFirst { row -> row.nodes.any { it.id == current.id } }
                val next = when {
                    index >= 0 -> rows.getOrNull(index + step)
                    step > 0 -> rows.firstOrNull()
                    else -> rows.lastOrNull()
                }
                target = next?.let { selectBestTargetNodeInRow(current, it) }
                if (target != null) cancelAnimation()
            }
        }
        val node = target
        if (node != null) {
            focusNodeInternal(node, triggerScroll = true, direction = direction)
        } else {
            ensureValidFocus()
        }
    }

    private fun handleContentVerticalNavigation(
        current: ControllerFocusNode,
        direction: ControllerDirection,
    ): Boolean {
        if (direction == ControllerDirection.Up) {
            _isTopBarVisibleByScroll.value = true
        } else if (direction == ControllerDirection.Down && isHomeTabActive) {
            _isTopBarVisibleByScroll.value = false
        }

        // Settings Column Isolation: Up and Down stay strictly within current column
        val isCurrentSettingsSidebar = current.groupKey == "settings_sidebar" || current.id.startsWith("settings_sidebar_")
        val isCurrentSettingsContent = current.groupKey == "settings_content" || (current.id.startsWith("settings_") && !isCurrentSettingsSidebar)

        if (isCurrentSettingsSidebar || isCurrentSettingsContent) {
            val columnNodes = nodes.values.filter {
                it.zone == ControllerFocusZone.Content &&
                    it.isVisibleAndValid &&
                    (if (isCurrentSettingsSidebar) (it.groupKey == "settings_sidebar" || it.id.startsWith("settings_sidebar_"))
                     else (it.groupKey == "settings_content" || (it.id.startsWith("settings_") && !it.id.startsWith("settings_sidebar_")))) &&
                    it.id != current.id
            }
            val target = if (direction == ControllerDirection.Down) {
                columnNodes.filter { it.boundsInRoot.top >= current.boundsInRoot.bottom - 10f || it.boundsInRoot.center.y > current.boundsInRoot.center.y + 10f }
                    .minByOrNull { it.boundsInRoot.top }
            } else {
                columnNodes.filter { it.boundsInRoot.bottom <= current.boundsInRoot.top + 10f || it.boundsInRoot.center.y < current.boundsInRoot.center.y - 10f }
                    .maxByOrNull { it.boundsInRoot.bottom }
            }
            if (target != null) {
                focusNodeInternal(target, triggerScroll = true, direction = direction)
                return true
            }
            return true
        }

        if (direction == ControllerDirection.Up && current.groupKey == "folder_tabs") {
            // Category tabs sit at the very top of a catalog; Up must not scroll the grid below.
            return true
        }

        val composedRows = getComposedContentRows()

        // 1. Strict handling if currently focused on a row's chevron ("See All" arrow):
        if (current.id.startsWith("view_all_pill_")) {
            if (direction == ControllerDirection.Down) {
                // Pressing Down MUST return focus back to the poster cards in that exact same row!
                val sameRowCards = nodes.values.filter {
                    it.zone == ControllerFocusZone.Content &&
                        it.isVisibleAndValid &&
                        !it.id.startsWith("view_all_pill_") &&
                        it.boundsInRoot.top >= current.boundsInRoot.bottom - 10f &&
                        it.boundsInRoot.top <= current.boundsInRoot.bottom + 220f
                }
                val target = sameRowCards.maxByOrNull { it.boundsInRoot.center.x }
                    ?: composedRows.firstOrNull { it.centerY > current.boundsInRoot.center.y }?.nodes?.lastOrNull()
                if (target != null) {
                    focusNodeInternal(target, triggerScroll = true, direction = direction)
                    return true
                }
            } else if (direction == ControllerDirection.Up) {
                // Pressing Up from the chevron moves to a poster card in the row above!
                val rowAbove = composedRows.lastOrNull { it.bottom < current.boundsInRoot.top + 30f }
                if (rowAbove != null) {
                    val target = selectBestTargetNodeInRow(current, rowAbove)
                    if (target != null) {
                        focusNodeInternal(target, triggerScroll = true, direction = direction)
                        return true
                    }
                }
            }
        }

        val rawRowIndex = composedRows.indexOfFirst { row -> row.nodes.any { it.id == current.id } }
        val effectiveRowIndex = if (rawRowIndex != -1) {
            rawRowIndex
        } else {
            val currentCenterY = current.boundsInRoot.center.y
            composedRows.indices.minByOrNull { abs(composedRows[it].centerY - currentCenterY) } ?: 0
        }
        val currentRow = composedRows[effectiveRowIndex]

        // 2. Strict Rule for Row Header Chevrons:
        // A row's chevron can be focused when:
        // (1) The user is currently focused on the very last (rightmost) poster card of that exact same row, AND
        // (2) The user presses Up.
        if (direction == ControllerDirection.Up && !current.id.startsWith("view_all_pill_")) {
            val isFarRightCard = (
                current.id == currentRow.nodes.lastOrNull()?.id ||
                (current.rowItemIndex >= 0 && current.rowTotalCount > 0 && current.rowItemIndex == current.rowTotalCount - 1) ||
                currentRow.nodes.none { it.boundsInRoot.center.x > current.boundsInRoot.center.x + 15f }
            )
            if (isFarRightCard) {
                val chevrons = nodes.values.filter {
                    it.zone == ControllerFocusZone.Content && it.isVisibleAndValid && it.id.startsWith("view_all_pill_")
                }
                val chevronAbove = chevrons.firstOrNull {
                    it.boundsInRoot.bottom <= current.boundsInRoot.top + 35f &&
                        it.boundsInRoot.top >= current.boundsInRoot.top - 180f
                }
                if (chevronAbove != null) {
                    focusNodeInternal(chevronAbove, triggerScroll = true, direction = direction)
                    return true
                }
            }
        }

        val activeScroll = getActiveScrollable()
        val listState = activeScroll?.lazyListState
        val gridState = activeScroll?.lazyGridState
        val scrollState = activeScroll?.scrollState
        val scope = activeScroll?.scope ?: activeCoroutineScope ?: current.coroutineScope
        val homeList = listState?.takeIf { isHomeTabActive }
        val waitForScroll = activeVerticalScrollJob?.isActive == true &&
            (homeList == null || current.boundsInRoot.height + 1f < current.unclippedBoundsInRoot.height)

        if (direction == ControllerDirection.Down) {
            if (isHomeTabActive) {
                _isTopBarVisibleByScroll.value = false
            }
            if (effectiveRowIndex < composedRows.lastIndex) {
                val nextRow = composedRows[effectiveRowIndex + 1]
                val targetNode = selectBestTargetNodeInRow(current, nextRow)
                if (targetNode != null) {
                    focusNodeInternal(targetNode, triggerScroll = true, direction = direction)
                    return true
                }
            }

            val canScrollDown = (listState != null && listState.canScrollForward) ||
                (gridState != null && gridState.canScrollForward) ||
                (scrollState != null && scrollState.canScrollForward)

            if (canScrollDown && scope != null) {
                if (waitForScroll) return true
                val vh = listState?.layoutInfo?.viewportSize?.height?.toFloat()
                    ?: gridState?.layoutInfo?.viewportSize?.height?.toFloat()
                    ?: 900f
                val scaleFactor = (vh / 900f).coerceIn(0.85f, 1.6f)
                val scrollDistance = (currentRow.bottom - currentRow.top + 160f * scaleFactor).coerceIn(380f * scaleFactor, 540f * scaleFactor)

                activeVerticalScrollJob?.cancel()
                activeVerticalScrollJob = scope.launch {
                    if (homeList != null) return@launch revealHomeRow(homeList, current, direction, scrollDistance)
                    val fallbackSpec = tween<Float>(200, easing = FastOutSlowInEasing)
                    if (listState != null) {
                        runCatching { listState.animateScrollBy(scrollDistance, fallbackSpec) }
                    } else if (gridState != null) {
                        runCatching { gridState.animateScrollBy(scrollDistance, fallbackSpec) }
                    } else if (scrollState != null) {
                        runCatching { scrollState.animateScrollBy(scrollDistance, fallbackSpec) }
                    }
                    delay(220)
                    val refreshedRows = getComposedContentRows()
                    val currentInRefreshed = refreshedRows.indexOfFirst { r ->
                        (currentRow.rowLazyListState != null && r.rowLazyListState === currentRow.rowLazyListState) ||
                        (!currentRow.groupKey.isNullOrEmpty() && r.groupKey == currentRow.groupKey) ||
                        r.nodes.any { n -> currentRow.nodes.any { it.id == n.id } }
                    }
                    val targetRow = if (currentInRefreshed != -1 && currentInRefreshed < refreshedRows.lastIndex) {
                        refreshedRows[currentInRefreshed + 1]
                    } else {
                        refreshedRows.lastOrNull()
                    }
                    val target = targetRow?.let { selectBestTargetNodeInRow(current, it) }
                    if (target != null) {
                        focusNodeInternal(target, triggerScroll = true, suppressVerticalScroll = false, direction = direction)
                    } else {
                        ensureValidFocus()
                    }
                }
                return true
            }
            return true
        } else if (direction == ControllerDirection.Up) {
            // The Home hero lives outside the shelf rows; focus it explicitly when the user moves
            // up from the first row so Up reaches "View Details" before the top bar.
            if (effectiveRowIndex <= 0) {
                val heroNode = nodes.values.firstOrNull {
                    it.groupKey == "home_hero" &&
                        it.isVisibleAndValid &&
                        it.boundsInRoot.center.y < current.boundsInRoot.center.y - 8f
                }
                if (heroNode != null) {
                    focusNodeInternal(heroNode, triggerScroll = true, direction = direction)
                    return true
                }
            }
            if (effectiveRowIndex > 0) {
                val prevRow = composedRows[effectiveRowIndex - 1]
                val targetNode = selectBestTargetNodeInRow(current, prevRow)
                if (targetNode != null) {
                    focusNodeInternal(targetNode, triggerScroll = true, direction = direction)
                    return true
                }
            }

            val canScrollUp = (listState != null && listState.canScrollBackward) ||
                (gridState != null && gridState.canScrollBackward) ||
                (scrollState != null && scrollState.canScrollBackward)

            if (canScrollUp && scope != null) {
                if (waitForScroll) return true
                val vh = listState?.layoutInfo?.viewportSize?.height?.toFloat()
                    ?: gridState?.layoutInfo?.viewportSize?.height?.toFloat()
                    ?: 900f
                val scaleFactor = (vh / 900f).coerceIn(0.85f, 1.6f)
                val scrollDistance = (currentRow.bottom - currentRow.top + 160f * scaleFactor).coerceIn(380f * scaleFactor, 540f * scaleFactor)

                val isAtTopBoundary = (listState != null && listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset <= scrollDistance) ||
                    (gridState != null && gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset <= scrollDistance) ||
                    (scrollState != null && scrollState.value <= scrollDistance)

                activeVerticalScrollJob?.cancel()
                activeVerticalScrollJob = scope.launch {
                    if (homeList != null) return@launch revealHomeRow(homeList, current, direction, scrollDistance)
                    if (isAtTopBoundary) {
                        if (listState != null) runCatching { listState.animateScrollToItem(0, 0) }
                        else if (gridState != null) runCatching { gridState.animateScrollToItem(0, 0) }
                        else if (scrollState != null) runCatching { scrollState.animateScrollTo(0) }
                    } else {
                        val fallbackSpec = tween<Float>(200, easing = FastOutSlowInEasing)
                        if (listState != null) runCatching { listState.animateScrollBy(-scrollDistance, fallbackSpec) }
                        else if (gridState != null) runCatching { gridState.animateScrollBy(-scrollDistance, fallbackSpec) }
                        else if (scrollState != null) runCatching { scrollState.animateScrollBy(-scrollDistance, fallbackSpec) }
                    }
                    delay(220)
                    val refreshedRows = getComposedContentRows()
                    val currentInRefreshed = refreshedRows.indexOfFirst { r ->
                        (currentRow.rowLazyListState != null && r.rowLazyListState === currentRow.rowLazyListState) ||
                        (!currentRow.groupKey.isNullOrEmpty() && r.groupKey == currentRow.groupKey) ||
                        r.nodes.any { n -> currentRow.nodes.any { it.id == n.id } }
                    }
                    val targetRow = if (currentInRefreshed > 0) {
                        refreshedRows[currentInRefreshed - 1]
                    } else {
                        refreshedRows.firstOrNull()
                    }
                    val target = targetRow?.let { selectBestTargetNodeInRow(current, it) }
                    if (target != null) {
                        focusNodeInternal(target, triggerScroll = true, suppressVerticalScroll = false, direction = direction)
                    } else {
                        ensureValidFocus()
                    }
                }
                return true
            }

            val navNodes = nodes.values.filter { it.zone == ControllerFocusZone.Navigation && it.isVisibleAndValid }
            if (navNodes.isNotEmpty()) {
                val target = navNodes.firstOrNull { it.isDefaultFocus }
                    ?: lastFocusedByZone[ControllerFocusZone.Navigation]?.let { id -> navNodes.firstOrNull { it.id == id } }
                    ?: navNodes.minByOrNull { abs(it.boundsInRoot.center.x - current.boundsInRoot.center.x) }
                if (target != null) {
                    focusNodeInternal(target, triggerScroll = false, direction = direction)
                    return true
                }
            }
            return true
        }

        return false
    }

    private fun handleNavigate(direction: ControllerDirection): Boolean {
        hasUserNavigatedOnCurrentRoute = true
        lastNavigationDirection = direction
        if (PlatformVirtualKeyboard.isKeyboardActive) {
            PlatformVirtualKeyboard.hide()
        }
        val overlayNodes = activeOverlayNodes()
        if (isModalOverlayActive && overlayNodes.isEmpty()) {
            return false
        }
        val activeZone = if (overlayNodes.isNotEmpty()) {
            ControllerFocusZone.Overlay
        } else {
            val current = _focusedNodeId.value?.let { nodes[it] }?.takeIf(::canSpatiallyFocus)
            if (current == null) {
                return ensureValidFocus()
            }
            current.zone
        }

        val current = _focusedNodeId.value?.let { nodes[it] }?.takeIf { canSpatiallyFocus(it) && it.zone == activeZone }
            ?: run {
                return ensureValidFocus()
            }

        // Check custom node directional overrides first
        val customHandled = when (direction) {
            ControllerDirection.Up -> current.onMoveUp?.invoke() == true
            ControllerDirection.Down -> current.onMoveDown?.invoke() == true
            ControllerDirection.Left -> current.onMoveLeft?.invoke() == true
            ControllerDirection.Right -> current.onMoveRight?.invoke() == true
        }
        if (customHandled) return true

        // Deterministic Netflix/Android TV row navigation for Content zone Up and Down
        if (activeZone == ControllerFocusZone.Content &&
            (direction == ControllerDirection.Down || direction == ControllerDirection.Up)
        ) {
            return handleContentVerticalNavigation(current, direction)
        }

        // Settings Lateral Navigation: Always allow seamless handoff between Sidebar (left) and Content (right)
        if (activeZone == ControllerFocusZone.Content) {
            val isCurrentSettingsSidebar = current.groupKey == "settings_sidebar" || current.id.startsWith("settings_sidebar_")
            val isCurrentSettingsContent = current.groupKey == "settings_content" || (current.id.startsWith("settings_") && !isCurrentSettingsSidebar)

            if (isCurrentSettingsSidebar && direction == ControllerDirection.Right) {
                val contentNodes = nodes.values.filter {
                    it.zone == ControllerFocusZone.Content &&
                        it.isVisibleAndValid &&
                        (it.groupKey == "settings_content" || (it.id.startsWith("settings_") && !it.id.startsWith("settings_sidebar_")))
                }
                if (contentNodes.isNotEmpty()) {
                    val target = contentNodes.minByOrNull { it.boundsInRoot.top }
                        ?: contentNodes.first()
                    focusNodeInternal(target, triggerScroll = true, direction = direction)
                    return true
                }
            } else if (isCurrentSettingsContent && direction == ControllerDirection.Left) {
                // First check if there is an inner sibling item to the left within settings_content (e.g. chips, segmented buttons)
                val leftInnerNodes = nodes.values.filter {
                    it.zone == ControllerFocusZone.Content &&
                        it.isVisibleAndValid &&
                        (it.groupKey == "settings_content" || (it.id.startsWith("settings_") && !it.id.startsWith("settings_sidebar_"))) &&
                        it.boundsInRoot.center.x < current.boundsInRoot.center.x - 10f &&
                        abs(it.boundsInRoot.center.y - current.boundsInRoot.center.y) < 36f
                }
                if (leftInnerNodes.isNotEmpty()) {
                    val nextLeft = leftInnerNodes.maxByOrNull { it.boundsInRoot.center.x }
                    if (nextLeft != null) {
                        focusNodeInternal(nextLeft, triggerScroll = true, direction = direction)
                        return true
                    }
                }

                // If at the left edge of content, transition immediately to settings_sidebar
                val sidebarNodes = nodes.values.filter {
                    it.zone == ControllerFocusZone.Content &&
                        it.isVisibleAndValid &&
                        (it.groupKey == "settings_sidebar" || it.id.startsWith("settings_sidebar_"))
                }
                if (sidebarNodes.isNotEmpty()) {
                    val target = sidebarNodes.minByOrNull { abs(it.boundsInRoot.center.y - current.boundsInRoot.center.y) }
                        ?: sidebarNodes.first()
                    focusNodeInternal(target, triggerScroll = false, direction = direction)
                    return true
                }
            }
        }

        // If currently focused on a View All pill and pressing Left, return to that shelf row's rightmost card
        if (activeZone == ControllerFocusZone.Content && current.id.startsWith("view_all_pill_") && direction == ControllerDirection.Left) {
            val contentNodes = nodes.values.filter { it.zone == ControllerFocusZone.Content && it.isVisibleAndValid && !it.id.startsWith("view_all_pill_") }
            val sameRowCard = contentNodes.filter { it.boundsInRoot.top >= current.boundsInRoot.bottom - 10f && it.boundsInRoot.top <= current.boundsInRoot.bottom + 140f }
                .maxByOrNull { it.boundsInRoot.center.x }
            if (sameRowCard != null) {
                focusNodeInternal(sameRowCard, triggerScroll = true, direction = direction)
                return true
            }
        }

        val zoneCandidates = nodes.values.filter {
            it.zone == activeZone && canSpatiallyFocus(it) && it.id != current.id
        }

        val nextInZone = findBestSpatialCandidate(current, zoneCandidates, direction)
        if (nextInZone != null) {
            val isHorizontal = direction == ControllerDirection.Left || direction == ControllerDirection.Right
            val isSameRow = isHorizontal && (
                (current.rowLazyListState != null && current.rowLazyListState === nextInZone.rowLazyListState) ||
                (current.groupKey != null && current.groupKey == nextInZone.groupKey) ||
                abs(current.boundsInRoot.center.y - nextInZone.boundsInRoot.center.y) < 80f
            )
            focusNodeInternal(nextInZone, triggerScroll = true, suppressVerticalScroll = isSameRow, direction = direction)
            return true
        }

        // If on the rightmost card of a shelf and pressing Right, check if we can focus the row's Explore More / chevron pill
        if (activeZone == ControllerFocusZone.Content && direction == ControllerDirection.Right && !current.id.startsWith("view_all_pill_")) {
            val chevrons = nodes.values.filter {
                it.zone == ControllerFocusZone.Content && it.isVisibleAndValid && it.id.startsWith("view_all_pill_")
            }
            val chevron = chevrons.firstOrNull {
                it.boundsInRoot.bottom <= current.boundsInRoot.top + 35f &&
                    it.boundsInRoot.top >= current.boundsInRoot.top - 180f &&
                    it.boundsInRoot.center.x >= current.boundsInRoot.center.x - 50f
            }
            val rowCardsToRight = nodes.values.filter {
                it.zone == ControllerFocusZone.Content &&
                    it.isVisibleAndValid &&
                    !it.id.startsWith("view_all_pill_") &&
                    it.groupKey == current.groupKey &&
                    it.boundsInRoot.center.x > current.boundsInRoot.center.x + 10f
            }
            if (chevron != null && rowCardsToRight.isEmpty() && (current.rowLazyListState == null || !current.rowLazyListState!!.canScrollForward)) {
                focusNodeInternal(chevron, triggerScroll = true, direction = direction)
                return true
            }
        }

        // If moving Left or Right at the edge of a horizontal LazyRow shelf, scroll the LazyRow to reveal more items!
        if ((direction == ControllerDirection.Right || direction == ControllerDirection.Left) &&
            current.rowLazyListState != null
        ) {
            val rowState = current.rowLazyListState!!
            val canScroll = if (direction == ControllerDirection.Right) {
                rowState.canScrollForward
            } else {
                rowState.canScrollBackward
            }
            if (canScroll) {
                val scope = current.coroutineScope ?: activeCoroutineScope
                if (scope != null) {
                    if (direction == ControllerDirection.Left && (rowState.firstVisibleItemIndex == 0 || rowState.layoutInfo.visibleItemsInfo.firstOrNull()?.index == 0)) {
                        scope.launch {
                            runCatching { rowState.animateScrollToItem(0, 0) }
                        }
                        return true
                    }
                    val groupKey = current.groupKey
                    val layoutInfo = rowState.layoutInfo
                    val viewportWidth = layoutInfo.viewportSize.width.toFloat().takeIf { it > 100f }
                        ?: (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset).toFloat().takeIf { it > 100f }
                        ?: 1920f
                    val safeLeft = max(layoutInfo.beforeContentPadding.toFloat(), 64f)
                    val safeRight = (viewportWidth - max(layoutInfo.afterContentPadding.toFloat(), 64f)).coerceAtLeast(safeLeft + 120f)
                    val unclippedCurrent = if (current.unclippedBoundsInRoot.width > 2f) current.unclippedBoundsInRoot else current.boundsInRoot

                    val scrollDelta = if (direction == ControllerDirection.Right) {
                        val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()
                        val cardWidth = lastVisible?.size?.toFloat()
                            ?: unclippedCurrent.width.takeIf { it > 50f }
                            ?: 240f
                        val gap = 16f
                        val lastEnd = unclippedCurrent.right.coerceAtLeast(safeRight)
                        val overflow = (lastEnd - safeRight).coerceAtLeast(0f)
                        (overflow + cardWidth + gap + 24f)
                    } else {
                        val firstVisible = layoutInfo.visibleItemsInfo.firstOrNull()
                        val cardWidth = firstVisible?.size?.toFloat()
                            ?: unclippedCurrent.width.takeIf { it > 50f }
                            ?: 240f
                        val gap = 16f
                        val firstStart = unclippedCurrent.left.coerceAtMost(safeLeft)
                        val underflow = (safeLeft - firstStart).coerceAtLeast(0f)
                        -(underflow + cardWidth + gap + 24f)
                    }

                    activeHorizontalScrollJob?.cancel()
                    activeHorizontalScrollJob = scope.launch {
                        runCatching { rowState.animateScrollBy(scrollDelta, tween(170, easing = SnappyEaseOut)) }
                        for (attempt in 0..6) {
                            delay(30)
                            val refreshed = nodes.values.filter {
                                it.zone == activeZone &&
                                    it.isVisibleAndValid &&
                                    it.id != current.id &&
                                    (groupKey == null || it.groupKey == groupKey)
                            }
                            val newlyVisible = findBestSpatialCandidate(current, refreshed, direction)
                            if (newlyVisible != null) {
                                focusNodeInternal(newlyVisible, triggerScroll = true, suppressVerticalScroll = true, direction = direction)
                                break
                            }
                        }
                    }
                    return true
                }
            }
        }

        // Zone transitions between Navigation (Sidebar / TopBar) and Content
        if (activeZone == ControllerFocusZone.Content) {
            if (direction == ControllerDirection.Left) {
                // At the left edge of the content, hand focus back to the navigation rail. This is
                // the desktop counterpart of a sidebar: Left leaves a poster row and selects the
                // rail item closest to the current card.
                val navigationNodes = nodes.values.filter {
                    it.zone == ControllerFocusZone.Navigation && it.isVisibleAndValid
                }
                if (navigationNodes.isNotEmpty()) {
                    val target = navigationNodes.firstOrNull { it.isDefaultFocus }
                        ?: navigationNodes.minByOrNull {
                            abs(it.boundsInRoot.center.y - current.boundsInRoot.center.y)
                        }
                    if (target != null) {
                        manualSidebarOpen = true
                        focusNodeInternal(target, triggerScroll = false, direction = direction)
                        return true
                    }
                }
                return true
            } else if (direction == ControllerDirection.Up) {
                // First check if vertical list can scroll up to reveal upper content/hero
                val activeScroll = getActiveScrollable()
                val listState = activeScroll?.lazyListState
                val scrollState = activeScroll?.scrollState
                val canScrollUp = (listState != null && listState.canScrollBackward) ||
                    (scrollState != null && scrollState.canScrollBackward)
                if (canScrollUp) {
                    val scope = activeScroll?.scope ?: activeCoroutineScope ?: current.coroutineScope
                    if (scope != null) {
                        scope.launch {
                            if (listState != null) {
                                runCatching { listState.animateScrollBy(-360f, tween(160)) }
                            } else if (scrollState != null) {
                                runCatching { scrollState.animateScrollBy(-360f, tween(160)) }
                            }
                            delay(180)
                            val refreshed = nodes.values.filter {
                                it.zone == ControllerFocusZone.Content && it.isVisibleAndValid && it.id != current.id
                            }
                            val candidate = findBestSpatialCandidate(current, refreshed, ControllerDirection.Up)
                            if (candidate != null) {
                                focusNodeInternal(candidate, triggerScroll = true)
                            }
                        }
                        return true
                    }
                }
                // At the very top of Content: clamp and remain in Content zone
                return true
            } else if (direction == ControllerDirection.Down) {
                // Scroll vertical container down to compose the next shelf/row
                val activeScroll = getActiveScrollable()
                val listState = activeScroll?.lazyListState
                val scrollState = activeScroll?.scrollState
                val canScrollDown = (listState != null && listState.canScrollForward) ||
                    (scrollState != null && scrollState.canScrollForward)
                if (canScrollDown) {
                    val scope = activeScroll?.scope ?: activeCoroutineScope ?: current.coroutineScope
                    if (scope != null) {
                        scope.launch {
                            if (listState != null) {
                                runCatching { listState.animateScrollBy(360f, tween(160)) }
                            } else if (scrollState != null) {
                                runCatching { scrollState.animateScrollBy(360f, tween(160)) }
                            }
                            delay(180)
                            val refreshed = nodes.values.filter {
                                it.zone == ControllerFocusZone.Content && it.isVisibleAndValid && it.id != current.id
                            }
                            val candidate = findBestSpatialCandidate(current, refreshed, ControllerDirection.Down)
                            if (candidate != null) {
                                focusNodeInternal(candidate, triggerScroll = true)
                            }
                        }
                        return true
                    }
                }
            }
        } else if (activeZone == ControllerFocusZone.Navigation) {
            val isTopBar = current.groupKey == "top_nav" || current.id.startsWith("top_nav_")
            if (direction == ControllerDirection.Down || (!isTopBar && direction == ControllerDirection.Right)) {
                val contentNodes = nodes.values.filter { it.zone == ControllerFocusZone.Content && it.isVisibleAndValid }
                if (contentNodes.isNotEmpty()) {
                    val rememberedId = lastFocusedByZone[ControllerFocusZone.Content]
                    val target = rememberedId?.let { id -> contentNodes.firstOrNull { it.id == id } }
                        ?: contentNodes.filter { it.isDefaultFocus }
                            .minWithOrNull(
                                compareBy<ControllerFocusNode> { (it.boundsInRoot.top / 32f).toInt() }
                                    .thenBy { it.boundsInRoot.left },
                            )
                        ?: contentNodes.minWithOrNull(compareBy({ it.boundsInRoot.top }, { it.boundsInRoot.left }))
                    if (target != null) {
                        focusNodeInternal(target, triggerScroll = true)
                        return true
                    }
                }
            }
            // Left/Up at the rail edge stay in the rail instead of leaking to Compose's focus
            // search, which would select an unrelated focusable.
            if (direction == ControllerDirection.Left || direction == ControllerDirection.Up) {
                return true
            }
        }

        // At the edge of a content row (e.g. the last poster of a shelf) consume horizontal input
        // instead of leaking to Compose's focus search: the fallback moved an invisible Compose
        // focus and made the spatial ring blink on and off at the end of the row.
        if (activeZone == ControllerFocusZone.Content &&
            (direction == ControllerDirection.Left || direction == ControllerDirection.Right)
        ) {
            return true
        }

        return false
    }

    private fun findBestSpatialCandidate(
        current: ControllerFocusNode,
        candidates: List<ControllerFocusNode>,
        direction: ControllerDirection,
    ): ControllerFocusNode? {
        val from = if (current.rowLazyListState != null && current.unclippedBoundsInRoot.width > 2f) {
            current.unclippedBoundsInRoot
        } else {
            current.boundsInRoot
        }
        val fromCenter = from.center

        if (direction == ControllerDirection.Left || direction == ControllerDirection.Right) {
            // 1. First look for candidates in the same groupKey or vertically overlapping row
            val sameRowCandidates = candidates.filter { candidate ->
                val to = if (candidate.rowLazyListState != null && candidate.unclippedBoundsInRoot.width > 2f) {
                    candidate.unclippedBoundsInRoot
                } else {
                    candidate.boundsInRoot
                }
                val toCenter = to.center
                val isCorrectHorizontalDir = if (direction == ControllerDirection.Right) {
                    toCenter.x > fromCenter.x + 8f
                } else {
                    toCenter.x < fromCenter.x - 8f
                }
                if (!isCorrectHorizontalDir) return@filter false

                val sameGroup = current.groupKey != null && current.groupKey == candidate.groupKey &&
                    abs(toCenter.y - fromCenter.y) < max(from.height, to.height) * 0.85f
                val verticalOverlap = min(from.bottom, to.bottom) - max(from.top, to.top)
                val minHeight = min(from.height, to.height).coerceAtLeast(1f)
                sameGroup || (verticalOverlap / minHeight) >= 0.25f || abs(toCenter.y - fromCenter.y) <= 36f
            }

            if (sameRowCandidates.isNotEmpty()) {
                return sameRowCandidates.minByOrNull { candidate ->
                    val to = if (candidate.rowLazyListState != null && candidate.unclippedBoundsInRoot.width > 2f) {
                        candidate.unclippedBoundsInRoot
                    } else {
                        candidate.boundsInRoot
                    }
                    val toCenter = to.center
                    val dx = abs(toCenter.x - fromCenter.x)
                    val dy = abs(toCenter.y - fromCenter.y)
                    val groupBonus = if (current.groupKey != null && current.groupKey == candidate.groupKey) -50f else 0f
                    dx + dy * 3.5f + groupBonus
                }
            }
            return null
        }

        // Up or Down navigation
        val directionalCandidates = candidates.filter { candidate ->
            val isChevron = candidate.id.startsWith("view_all_pill_")
            if (isChevron) {
                // Chevrons are ONLY reachable when direction is Up AND current is on the far-right (last) card of that row
                if (direction == ControllerDirection.Up) {
                    val isCurrentChevron = current.id.startsWith("view_all_pill_")
                    val isFarRightCard = !isCurrentChevron && (
                        (current.rowItemIndex >= 0 && current.rowTotalCount > 0 && current.rowItemIndex == current.rowTotalCount - 1) ||
                        candidates.none { other ->
                            other.groupKey != null && other.groupKey == current.groupKey &&
                                other.boundsInRoot.center.x > fromCenter.x + 10f
                        }
                    )
                    val to = candidate.boundsInRoot
                    val isDirectlyAbove = to.center.y < fromCenter.y - 14f && abs(to.center.y - fromCenter.y) < 320f
                    if (!isFarRightCard || !isDirectlyAbove) return@filter false
                } else {
                    // Down navigation never targets a chevron
                    return@filter false
                }
            }

            // If current IS a chevron, pressing Down must return straight back to that row's cards
            if (current.id.startsWith("view_all_pill_") && direction == ControllerDirection.Down) {
                if (isChevron) return@filter false
            }

            val to = candidate.boundsInRoot
            val toCenter = to.center
            if (direction == ControllerDirection.Down) {
                toCenter.y > fromCenter.y + 14f && !(current.groupKey != null && current.groupKey == candidate.groupKey && abs(toCenter.y - fromCenter.y) < from.height * 0.6f)
            } else {
                toCenter.y < fromCenter.y - 14f && !(current.groupKey != null && current.groupKey == candidate.groupKey && abs(toCenter.y - fromCenter.y) < from.height * 0.6f)
            }
        }

        if (directionalCandidates.isEmpty()) return null

        // Find the closest vertical row/band in that direction first
        val nearestVerticalDistance = directionalCandidates.minOf { candidate ->
            val to = candidate.boundsInRoot
            if (direction == ControllerDirection.Down) {
                max(0f, to.top - from.bottom) + abs(to.center.y - fromCenter.y) * 0.35f
            } else {
                max(0f, from.top - to.bottom) + abs(fromCenter.y - to.center.y) * 0.35f
            }
        }

        // Consider candidates in the nearest vertical band (within a reasonable vertical tolerance)
        val bandTolerance = 110f
        val bandCandidates = directionalCandidates.filter { candidate ->
            val to = candidate.boundsInRoot
            val vDist = if (direction == ControllerDirection.Down) {
                max(0f, to.top - from.bottom) + abs(to.center.y - fromCenter.y) * 0.35f
            } else {
                max(0f, from.top - to.bottom) + abs(fromCenter.y - to.center.y) * 0.35f
            }
            vDist <= nearestVerticalDistance + bandTolerance
        }

        // If the target band belongs to a groupKey where we have a remembered focused node (and it's a horizontal shelf, not a multi-row grid), prefer the remembered node or closest X
        val bestBandCandidate = bandCandidates.minByOrNull { candidate ->
            val to = candidate.boundsInRoot
            val dy = abs(to.center.y - fromCenter.y)
            val dx = abs(to.center.x - fromCenter.x)
            val horizontalOverlap = max(0f, min(from.right, to.right) - max(from.left, to.left))
            val overlapBonus = if (horizontalOverlap > 0f) -60f else 0f
            dy * 2.2f + dx * 0.85f + overlapBonus
        }

        return bestBandCandidate
    }
}

private var autoControllerNodeCounter = 0L

/**
 * Registers global/screen-level controller action handlers for the active composition scope.
 */
@Composable
fun RegisterControllerHandler(
    key: String = "",
    screenContext: ControllerScreenContext? = null,
    onBack: (() -> Boolean)? = null,
    onBumperLeft: (() -> Boolean)? = null,
    onBumperRight: (() -> Boolean)? = null,
    onShoulderLeft: (() -> Boolean)? = null,
    onShoulderRight: (() -> Boolean)? = null,
    onTriggerLeft: (() -> Boolean)? = null,
    onTriggerRight: (() -> Boolean)? = null,
    onActionX: (() -> Boolean)? = null,
    onActionY: (() -> Boolean)? = null,
    onSecondaryAction: (() -> Boolean)? = null,
    onTertiaryAction: (() -> Boolean)? = null,
    onViewButton: (() -> Boolean)? = null,
    onMenuButton: (() -> Boolean)? = null,
    onViewAction: (() -> Boolean)? = null,
    onMenuAction: (() -> Boolean)? = null,
    onEnterNavigationZone: (() -> Unit)? = null,
    onExitNavigationZone: (() -> Unit)? = null,
) {
    val effectiveKey = remember(key) {
        key.ifEmpty { "controller_handler_${++autoControllerNodeCounter}" }
    }
    val latestBack by rememberUpdatedState(onBack)
    val latestLB by rememberUpdatedState(onBumperLeft ?: onShoulderLeft)
    val latestRB by rememberUpdatedState(onBumperRight ?: onShoulderRight)
    val latestLT by rememberUpdatedState(onTriggerLeft)
    val latestRT by rememberUpdatedState(onTriggerRight)
    val latestX by rememberUpdatedState(onActionX ?: onSecondaryAction)
    val latestY by rememberUpdatedState(onActionY ?: onTertiaryAction)
    val latestView by rememberUpdatedState(onViewButton ?: onViewAction)
    val latestMenu by rememberUpdatedState(onMenuButton ?: onMenuAction)
    val latestEnterNav by rememberUpdatedState(onEnterNavigationZone)
    val latestExitNav by rememberUpdatedState(onExitNavigationZone)

    LaunchedEffect(screenContext) {
        if (screenContext != null) {
            ControllerManager.updateScreenContext(screenContext)
        }
    }

    DisposableEffect(effectiveKey) {
        ControllerFocusEngine.registerGlobalHandlers(
            key = effectiveKey,
            handlers = ControllerGlobalHandlers(
                onBack = { latestBack?.invoke() == true },
                onBumperLeft = { latestLB?.invoke() == true },
                onBumperRight = { latestRB?.invoke() == true },
                onTriggerLeft = { latestLT?.invoke() == true },
                onTriggerRight = { latestRT?.invoke() == true },
                onActionX = { latestX?.invoke() == true },
                onActionY = { latestY?.invoke() == true },
                onViewButton = { latestView?.invoke() == true },
                onMenuButton = { latestMenu?.invoke() == true },
                onEnterNavigationZone = { latestEnterNav?.invoke() },
                onExitNavigationZone = { latestExitNav?.invoke() },
            ),
        )
        onDispose {
            ControllerFocusEngine.unregisterGlobalHandlers(effectiveKey)
        }
    }
}

/**
 * Registers a vertical LazyListState or ScrollState so the controller spatial engine
 * can automatically scroll shelves/rows into view and handle LT/RT page jumps and RS scrolling.
 *
 * The returned modifier reports the container's on-screen viewport to the engine so scroll
 * centring accounts for headers/tab rows above the list (otherwise focused rows could land
 * behind the header and appear to lose focus).
 */
@Composable
fun RegisterControllerVerticalScroll(
    lazyListState: LazyListState? = null,
    scrollState: ScrollState? = null,
    lazyGridState: LazyGridState? = null,
): Modifier {
    val isScreenActive = LocalScreenActive.current
    val isControllerActive = rememberIsControllerNavigationActive()
    val scope = rememberCoroutineScope()
    var focusVisibilityJob by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(lazyListState, scrollState, lazyGridState, isScreenActive) {
        if (isScreenActive) {
            ControllerFocusEngine.registerVerticalScrollable(
                lazyListState = lazyListState,
                scrollState = scrollState,
                lazyGridState = lazyGridState,
                scope = scope,
            )
        }
        onDispose {
            ControllerFocusEngine.unregisterVerticalScrollable(
                lazyListState = lazyListState,
                scrollState = scrollState,
                lazyGridState = lazyGridState,
            )
        }
    }
    LaunchedEffect(lazyListState, scrollState, lazyGridState, isScreenActive, isControllerActive) {
        if (!isScreenActive || !isControllerActive) return@LaunchedEffect
        var lastIndex = lazyListState?.firstVisibleItemIndex ?: lazyGridState?.firstVisibleItemIndex ?: 0
        var lastOffset = lazyListState?.firstVisibleItemScrollOffset
            ?: lazyGridState?.firstVisibleItemScrollOffset
            ?: scrollState?.value
            ?: 0
        snapshotFlow {
            val idx = lazyListState?.firstVisibleItemIndex ?: lazyGridState?.firstVisibleItemIndex ?: 0
            val off = lazyListState?.firstVisibleItemScrollOffset
                ?: lazyGridState?.firstVisibleItemScrollOffset
                ?: scrollState?.value
                ?: 0
            idx to off
        }.collect { (idx, off) ->
            val topThreshold = if (ControllerFocusEngine.isHomeTabActive) 16 else 95
            if (idx == 0 && off <= topThreshold) {
                ControllerFocusEngine.setTopBarVisibleByScroll(true)
            } else if (idx > lastIndex || (idx == lastIndex && off > lastOffset + 8)) {
                ControllerFocusEngine.setTopBarVisibleByScroll(false)
            } else if (idx < lastIndex || (idx == lastIndex && off < lastOffset - 8)) {
                ControllerFocusEngine.setTopBarVisibleByScroll(true)
            }
            // A lazy container can keep the focused item composed after it leaves the viewport,
            // which hides its ring while the list keeps scrolling. Once scrolling settles, pull the
            // selection back to the nearest visible item.
            if (ControllerManager.isNavigationActive.value) {
                focusVisibilityJob?.cancel()
                focusVisibilityJob = scope.launch {
                    delay(260)
                    ControllerFocusEngine.ensureFocusWithinActiveViewport()
                }
            }
            lastIndex = idx
            lastOffset = off
        }
    }
    return Modifier.onGloballyPositioned { coordinates ->
        if (!isScreenActive || !coordinates.isAttached) return@onGloballyPositioned
        val bounds = coordinates.boundsInRoot()
        if (bounds.height <= 0f) return@onGloballyPositioned
        ControllerFocusEngine.updateScrollableViewport(
            lazyListState = lazyListState,
            scrollState = scrollState,
            lazyGridState = lazyGridState,
            topInRoot = bounds.top,
            height = bounds.height,
            leftInRoot = bounds.left,
            width = bounds.width,
        )
    }
}

/**
 * Makes any UI element focusable and navigable by the Windows 11 Controller Spatial Navigation Engine,
 * automatically scrolling it into view when focused and drawing a high-contrast visual focus ring.
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.controllerFocusable(
    id: String = "",
    zone: ControllerFocusZone? = null,
    groupKey: String? = null,
    enabled: Boolean = true,
    isDefaultFocus: Boolean = false,
    isTextInput: Boolean = false,
    shape: Shape? = null,
    cornerRadius: Dp = 12.dp,
    focusScale: Float = 1.0f,
    scaleOnFocus: Float? = null,
    useHaloFocusRing: Boolean = false,
    hideFocusRing: Boolean = false,
    selectLabel: String = "Select",
    actionLabel: String? = null,
    secondaryActionLabel: String? = null,
    tertiaryActionLabel: String? = null,
    onFocused: (() -> Unit)? = null,
    onSecondaryAction: (() -> Unit)? = null,
    onTertiaryAction: (() -> Unit)? = null,
    onMoveUp: (() -> Boolean)? = null,
    onMoveDown: (() -> Boolean)? = null,
    onMoveLeft: (() -> Boolean)? = null,
    onMoveRight: (() -> Boolean)? = null,
    /** Appends the ambient group key to [id] so the same card in two rows gets distinct ids. */
    dedupeByGroup: Boolean = false,
    onSelect: () -> Unit,
): Modifier = composed {
    val ambientZone = LocalControllerFocusZone.current
    val ambientGroupKey = LocalControllerGroupKey.current
    val ambientRowState = LocalControllerRowLazyListState.current
    val ambientModalToken = LocalControllerModalOverlayToken.current
    val effectiveId = remember(id, ambientGroupKey, dedupeByGroup) {
        val base = id.ifEmpty { "ctrl_node_${++autoControllerNodeCounter}" }
        if (dedupeByGroup && !ambientGroupKey.isNullOrEmpty()) "$base@$ambientGroupKey" else base
    }
    val effectiveSelectLabel = actionLabel ?: selectLabel
    val effectiveFocusScale = scaleOnFocus ?: focusScale
    val isControllerActive = rememberIsControllerNavigationActive()
    val isScreenActive = LocalScreenActive.current
    val effectiveEnabled = enabled && isScreenActive

    val effectiveZone = zone ?: ambientZone
    val effectiveGroupKey = groupKey ?: ambientGroupKey

    val node = remember(effectiveId) {
        ControllerFocusNode(
            id = effectiveId,
            zone = effectiveZone,
            groupKey = effectiveGroupKey,
        )
    }

    node.zone = effectiveZone
    node.groupKey = effectiveGroupKey
    node.modalOverlayToken = ambientModalToken
    node.enabled = effectiveEnabled
    node.isDefaultFocus = isDefaultFocus
    node.isTextInput = isTextInput
    node.selectLabel = effectiveSelectLabel
    node.secondaryActionLabel = secondaryActionLabel
    node.tertiaryActionLabel = tertiaryActionLabel
    node.rowLazyListState = ambientRowState

    DisposableEffect(effectiveId, effectiveEnabled) {
        if (effectiveEnabled) {
            ControllerFocusEngine.upsertNode(node)
        } else {
            ControllerFocusEngine.removeNode(effectiveId)
        }
        onDispose {
            node.layoutCoordinates = null
            ControllerFocusEngine.removeNode(effectiveId)
        }
    }

    // Fast path when no controller/keyboard navigation is active: skip coroutineScope,
    // rememberUpdatedState wrappers, focus collectors, animations, graphicsLayer, and bounds checks.
    if (!isControllerActive) {
        node.onSelect = onSelect
        node.onSecondaryAction = onSecondaryAction
        node.onTertiaryAction = onTertiaryAction
        node.onMoveUp = onMoveUp
        node.onMoveDown = onMoveDown
        node.onMoveLeft = onMoveLeft
        node.onMoveRight = onMoveRight
        node.onFocusedWithOption = onFocused?.let { cb -> { _ -> cb() } }
        node.onFocused = onFocused
        return@composed this.onGloballyPositioned { coordinates ->
            node.layoutCoordinates = coordinates
        }
    }

    val coroutineScope = rememberCoroutineScope()
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestOnSecondary by rememberUpdatedState(onSecondaryAction)
    val latestOnTertiary by rememberUpdatedState(onTertiaryAction)
    val latestOnFocused by rememberUpdatedState(onFocused)
    val latestMoveUp by rememberUpdatedState(onMoveUp)
    val latestMoveDown by rememberUpdatedState(onMoveDown)
    val latestMoveLeft by rememberUpdatedState(onMoveLeft)
    val latestMoveRight by rememberUpdatedState(onMoveRight)

    node.onSelect = { latestOnSelect() }
    node.onSecondaryAction = latestOnSecondary
    node.onTertiaryAction = latestOnTertiary
    node.onMoveUp = latestMoveUp
    node.onMoveDown = latestMoveDown
    node.onMoveLeft = latestMoveLeft
    node.onMoveRight = latestMoveRight
    node.coroutineScope = coroutineScope
    node.onFocusedWithOption = { _ ->
        latestOnFocused?.invoke()
    }
    node.onFocused = {
        latestOnFocused?.invoke()
    }

    val isFocused by remember(effectiveId, effectiveEnabled) {
        if (!effectiveEnabled) {
            MutableStateFlow(false)
        } else {
            ControllerFocusEngine.focusedNodeId
                .map { it == effectiveId }
                .distinctUntilChanged()
        }
    }.collectAsState(initial = effectiveEnabled && ControllerFocusEngine.focusedNodeId.value == effectiveId)

    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    LaunchedEffect(isFocused) {
        if (isFocused) {
            runCatching { bringIntoViewRequester.bringIntoView() }
        }
    }

    LaunchedEffect(
        effectiveId,
        effectiveEnabled,
        effectiveZone,
        effectiveGroupKey,
        effectiveSelectLabel,
        secondaryActionLabel,
        tertiaryActionLabel,
        onSecondaryAction != null,
        onTertiaryAction != null,
    ) {
        if (effectiveEnabled) {
            ControllerFocusEngine.upsertNode(node)
        }
    }

    val isSiblingActiveInGroup by remember(effectiveGroupKey, isFocused) {
        if (isFocused || effectiveGroupKey == null) {
            MutableStateFlow(false)
        } else {
            ControllerFocusEngine.focusedNodeSnapshot
                .map { it?.groupKey == effectiveGroupKey }
                .distinctUntilChanged()
        }
    }.collectAsState(
        initial = !isFocused &&
            effectiveGroupKey != null &&
            ControllerFocusEngine.focusedNodeSnapshot.value?.groupKey == effectiveGroupKey,
    )
    val targetAlpha = if (isSiblingActiveInGroup) 0.82f else 1f
    val animatedAlpha by animateFloatAsState(
        targetValue = targetAlpha,
        animationSpec = tween(durationMillis = 150),
        label = "controller_sibling_alpha",
    )

    val scale by animateFloatAsState(
        targetValue = if (isFocused) effectiveFocusScale else 1f,
        animationSpec = tween(durationMillis = 150),
        label = "controller_focus_scale",
    )

    val sheenProgress by animateFloatAsState(
        targetValue = if (isFocused && !hideFocusRing) 1f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "controller_focus_sheen",
    )
    val ringBrush = MaterialTheme.themePalette.focusRingBrush()

    this
        .bringIntoViewRequester(bringIntoViewRequester)
        .onGloballyPositioned { coordinates ->
            val wasUnplaced = node.layoutCoordinates == null
            node.layoutCoordinates = coordinates
            if (wasUnplaced && effectiveEnabled) {
                ControllerFocusEngine.upsertNode(node)
            }
        }
        .zIndex(if (isFocused) 15f else 0f)
        .graphicsLayer {
            if (scale != 1f) {
                scaleX = scale
                scaleY = scale
            }
            if (animatedAlpha != 1f) {
                alpha = animatedAlpha
            }
        }
        .disarmKeyboardFocusOnPress()
        .drawWithContent {
            drawContent()
            if (sheenProgress > 0.01f) {
                val sheenShape = shape ?: RoundedCornerShape(cornerRadius)
                val sheenPath = Path().apply {
                    addOutline(sheenShape.createOutline(size, layoutDirection, this@drawWithContent))
                }
                clipPath(sheenPath) {
                    // Subtle artwork brightening + diagonal specular sheen on cover
                    drawRect(
                        color = Color.White.copy(alpha = 0.065f * sheenProgress),
                    )
                    drawRect(
                        brush = Brush.linearGradient(
                            colorStops = arrayOf(
                                0.0f to Color.White.copy(alpha = 0.20f * sheenProgress),
                                0.28f to Color.White.copy(alpha = 0.08f * sheenProgress),
                                0.55f to Color.Transparent,
                                1.0f to Color.White.copy(alpha = 0.04f * sheenProgress),
                            ),
                            start = Offset.Zero,
                            end = Offset(size.width, size.height),
                        ),
                    )
                }
            }
            // The ring shows only while keyboard focus is armed, so it is always on the element
            // Enter acts on. Read during draw so arming it does not recompose.
            if (isFocused && !hideFocusRing && KeyboardFocus.armed) {
                if (useHaloFocusRing) {
                    // Play Button Halo / High-Contrast Focus Ring:
                    // Rendered strictly OUTSIDE the button perimeter so it never encroaches into the white button fill or icon:
                    // 1. Dark separation ring (1.5px solid #090A10) right at the button boundary
                    // 2. Crisp white outline (1.5px solid #FFFFFF) offset outward by 1.5px
                    // 3. Diffused outer white glow (rgba(255, 255, 255, 0.55)) fading outward
                    // 4. Outer subtle drop shadow
                    val sepStrokePx = 1.5f.dp.toPx()
                    val whiteStrokePx = 1.5f.dp.toPx()
                    val glowStrokePx = 3.5f.dp.toPx()
                    val shadowStrokePx = 5.dp.toPx()

                    val outlineOffsetPx = 1.5f.dp.toPx()
                    val glowOffsetPx = 3.dp.toPx()
                    val shadowOffsetPx = 5.5f.dp.toPx()

                    if (shape != null) {
                        // 1. Boundary separation ring
                        drawOutline(
                            outline = shape.createOutline(size, layoutDirection, this),
                            color = Color(0xFF090A10),
                            style = Stroke(width = sepStrokePx),
                        )
                        // 2. White outline offset outward
                        translate(left = -outlineOffsetPx, top = -outlineOffsetPx) {
                            val expandedSize = Size(size.width + outlineOffsetPx * 2, size.height + outlineOffsetPx * 2)
                            drawOutline(
                                outline = shape.createOutline(expandedSize, layoutDirection, this),
                                color = Color.White,
                                style = Stroke(width = whiteStrokePx),
                            )
                        }
                        // 3. Diffused white glow
                        translate(left = -glowOffsetPx, top = -glowOffsetPx) {
                            val expandedSize = Size(size.width + glowOffsetPx * 2, size.height + glowOffsetPx * 2)
                            drawOutline(
                                outline = shape.createOutline(expandedSize, layoutDirection, this),
                                color = Color.White.copy(alpha = 0.55f),
                                style = Stroke(width = glowStrokePx),
                            )
                        }
                        // 4. Subtle outer shadow
                        translate(left = -shadowOffsetPx, top = -shadowOffsetPx) {
                            val expandedSize = Size(size.width + shadowOffsetPx * 2, size.height + shadowOffsetPx * 2)
                            drawOutline(
                                outline = shape.createOutline(expandedSize, layoutDirection, this),
                                color = Color.Black.copy(alpha = 0.50f),
                                style = Stroke(width = shadowStrokePx),
                            )
                        }
                    } else {
                        val radiusPx = cornerRadius.toPx()
                        // 1. Boundary separation ring
                        drawRoundRect(
                            color = Color(0xFF090A10),
                            topLeft = Offset.Zero,
                            size = size,
                            cornerRadius = CornerRadius(radiusPx, radiusPx),
                            style = Stroke(width = sepStrokePx),
                        )
                        // 2. White outline offset outward
                        drawRoundRect(
                            color = Color.White,
                            topLeft = Offset(-outlineOffsetPx, -outlineOffsetPx),
                            size = Size(size.width + outlineOffsetPx * 2, size.height + outlineOffsetPx * 2),
                            cornerRadius = CornerRadius(radiusPx + outlineOffsetPx, radiusPx + outlineOffsetPx),
                            style = Stroke(width = whiteStrokePx),
                        )
                        // 3. Diffused white glow
                        drawRoundRect(
                            color = Color.White.copy(alpha = 0.55f),
                            topLeft = Offset(-glowOffsetPx, -glowOffsetPx),
                            size = Size(size.width + glowOffsetPx * 2, size.height + glowOffsetPx * 2),
                            cornerRadius = CornerRadius(radiusPx + glowOffsetPx, radiusPx + glowOffsetPx),
                            style = Stroke(width = glowStrokePx),
                        )
                        // 4. Subtle outer shadow
                        drawRoundRect(
                            color = Color.Black.copy(alpha = 0.50f),
                            topLeft = Offset(-shadowOffsetPx, -shadowOffsetPx),
                            size = Size(size.width + shadowOffsetPx * 2, size.height + shadowOffsetPx * 2),
                            cornerRadius = CornerRadius(radiusPx + shadowOffsetPx, radiusPx + shadowOffsetPx),
                            style = Stroke(width = shadowStrokePx),
                        )
                    }
                } else {
                    // Subtle Modern Focus Ring across all cards/elements:
                    // 1. Subtle drop shadow
                    // 2. Soft diffused accent glow
                    // 3. Accent border with a dark inner band
                    val shadowStrokePx = 5.dp.toPx()
                    val glowStrokePx = 3.5f.dp.toPx()

                    if (shape != null) {
                        val outline = shape.createOutline(size, layoutDirection, this)
                        drawOutline(
                            outline = outline,
                            color = Color.Black.copy(alpha = 0.50f),
                            style = Stroke(width = shadowStrokePx),
                        )
                        drawOutline(
                            outline = outline,
                            brush = ringBrush,
                            alpha = 0.45f,
                            style = Stroke(width = glowStrokePx),
                        )
                    } else {
                        val radiusPx = cornerRadius.toPx()
                        val cr = CornerRadius(radiusPx, radiusPx)
                        drawRoundRect(
                            color = Color.Black.copy(alpha = 0.50f),
                            topLeft = Offset.Zero,
                            size = size,
                            cornerRadius = cr,
                            style = Stroke(width = shadowStrokePx),
                        )
                        drawRoundRect(
                            brush = ringBrush,
                            alpha = 0.45f,
                            topLeft = Offset.Zero,
                            size = size,
                            cornerRadius = cr,
                            style = Stroke(width = glowStrokePx),
                        )
                    }
                    // The accent border with a dark band inside it: the accent alone can sit close
                    // to light artwork, and the dark band keeps the ring visible there.
                    drawKeyboardFocusIndicator(shape ?: RoundedCornerShape(cornerRadius), 2.dp, ringBrush)
                }
            }
        }
}

/**
 * Convenience check for whether a specific controller node currently holds active spatial focus.
 */
@Composable
fun isControllerNodeFocused(id: String): Boolean {
    val isControllerActive = rememberIsControllerNavigationActive()
    if (!isControllerActive) return false
    val isFocused by remember(id) {
        ControllerFocusEngine.focusedNodeId
            .map { it == id }
            .distinctUntilChanged()
    }.collectAsState(initial = ControllerFocusEngine.focusedNodeId.value == id)
    return isFocused
}


