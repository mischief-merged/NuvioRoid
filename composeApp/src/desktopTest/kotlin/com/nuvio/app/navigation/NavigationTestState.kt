package com.nuvio.app.navigation

import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.controller.ControllerScreenContext
import com.nuvio.app.core.ui.DesktopMenuActions
import org.junit.rules.ExternalResource

/** Wrap the composition rule so globals are reset after all nodes have been disposed. */
class NavigationTestState : ExternalResource() {
    override fun before() = clear()
    override fun after() = clear()

    private fun clear() {
        com.nuvio.app.core.ui.PosterZoomAnchorHolder.consume()
        com.nuvio.app.core.ui.PosterZoomOverlayCoordinator.hide()
        ControllerManager.forceDeactivateController()
        ControllerFocusEngine.deferNavigationToCompose = false
        ControllerFocusEngine.isHomeTabActive = false
        ControllerFocusEngine.clearFocus()
        // New route identities also clear manual navigation ownership and saved focus groups.
        ControllerFocusEngine.onRouteOrTabChanged(Any())
        ControllerFocusEngine.onRouteOrTabChanged(Any())
        ControllerFocusEngine.setNavigationZoneExpanded(false)
        ControllerFocusEngine.clearFocus()
        ControllerManager.updateScreenContext(ControllerScreenContext())
        DesktopMenuActions.actions = emptyMap()
        DesktopMenuActions.isProfileSwitching = { false }
        DesktopMenuActions.profileSwitching = false
        DesktopMenuActions.shellAvailable = false
        DesktopMenuActions.canGoBack = false
        DesktopMenuActions.platformModalOpen = false
        DesktopMenuActions.spatialModalOpen = false
        DesktopMenuActions.localBack = false
    }
}
