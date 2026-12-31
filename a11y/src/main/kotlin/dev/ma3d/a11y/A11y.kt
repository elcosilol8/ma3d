package dev.ma3d.a11y

/** A UI element as accessibility tooling sees it. */
public data class A11yNode(
    public val id: String,
    public val label: String,
    public val role: String,
    public val focusable: Boolean,
    public val children: List<A11yNode> = emptyList(),
)

public data class A11yIssue(
    public val nodeId: String,
    public val problem: String,
)

/** Static accessibility checks over a UI tree: labels, roles, focus order. */
public object A11yAudit {
    public fun audit(root: A11yNode): List<A11yIssue> {
        val issues = mutableListOf<A11yIssue>()
        val seenIds = mutableSetOf<String>()

        fun visit(node: A11yNode) {
            if (!seenIds.add(node.id)) {
                issues.add(A11yIssue(node.id, "duplicate id"))
            }
            if (node.focusable && node.label.isBlank()) {
                issues.add(A11yIssue(node.id, "focusable element without label"))
            }
            if (node.role.isBlank()) {
                issues.add(A11yIssue(node.id, "missing role"))
            }
            node.children.forEach(::visit)
        }
        visit(root)
        return issues
    }

    /** Keyboard focus order: depth-first, focusable nodes only. */
    public fun focusOrder(root: A11yNode): List<String> {
        val order = mutableListOf<String>()

        fun visit(node: A11yNode) {
            if (node.focusable) order.add(node.id)
            node.children.forEach(::visit)
        }
        visit(root)
        return order
    }
}

/** WCAG contrast ratio between two sRGB colors packed as 0xRRGGBB. */
public object Contrast {
    public fun ratio(
        foreground: Int,
        background: Int,
    ): Double {
        val l1 = luminance(foreground)
        val l2 = luminance(background)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    public fun passesAa(
        foreground: Int,
        background: Int,
    ): Boolean = ratio(foreground, background) >= 4.5

    private fun luminance(rgb: Int): Double {
        fun channel(value: Int): Double {
            val c = value / 255.0
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        val r = channel((rgb shr 16) and 0xFF)
        val g = channel((rgb shr 8) and 0xFF)
        val b = channel(rgb and 0xFF)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }
}
