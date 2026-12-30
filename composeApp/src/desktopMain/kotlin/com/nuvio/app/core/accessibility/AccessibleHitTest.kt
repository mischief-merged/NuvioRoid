package com.nuvio.app.core.accessibility

import java.awt.Point
import javax.accessibility.Accessible
import javax.accessibility.AccessibleComponent
import javax.accessibility.AccessibleRole

/**
 * Finds the control under a point for pointer-based assistive apps (Voice Control, Switch Control,
 * hover text). The pinned UI bridge calls this from its patched hit test; see
 * `desktop-accessibility.gradle.kts`.
 */
object AccessibleHitTest {
    /** Overlapping siblings are asked topmost first: the one listed later is drawn over the earlier. */
    @JvmStatic
    fun at(self: Accessible, point: Point): Accessible? {
        val context = self.accessibleContext ?: return null
        for (index in context.accessibleChildrenCount - 1 downTo 0) {
            val child = context.getAccessibleChild(index) ?: continue
            val component = child.accessibleContext as? AccessibleComponent ?: continue
            component.getAccessibleAt(point)?.let { return it }
        }
        return if ((context as? AccessibleComponent)?.contains(point) == true) self else null
    }

    /**
     * Whether a node may answer for a point itself. A plain background or layout box has no name,
     * action or role; letting it claim points hid the controls drawn over it.
     */
    @JvmStatic
    fun claimsPoints(self: Accessible): Boolean {
        val context = self.accessibleContext ?: return false
        if (!context.accessibleName.isNullOrBlank() || !context.accessibleDescription.isNullOrBlank()) return true
        if ((context.accessibleAction?.accessibleActionCount ?: 0) > 0) return true
        return context.accessibleRole !in decorativeRoles
    }

    private val decorativeRoles = setOf(AccessibleRole.UNKNOWN, AccessibleRole.PANEL, AccessibleRole.GROUP_BOX, AccessibleRole.FILLER)
}
