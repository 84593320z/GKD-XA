package li.gkd.app.a11y

import android.view.accessibility.AccessibilityNodeInfo
import li.gkd.app.domain.rule.BoundedBlockingOutcome
import li.gkd.selector.MatchOptions
import li.gkd.selector.Selector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.junit.runner.RunWith

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, shadows = [A11yContextTraversalNodeShadow::class])
class A11yContextTraversalTest {
    @Test
    fun successfulRootReadIsCachedWithoutASecondBinderRead() {
        val target = newNode("Target")
        val root = newNode("Root").setGeneratedTime()
        val rule = resolvedTestRules("[{matches:'*',matchRoot:true}]").single()
        var reads = 0
        val context = A11yContext(
            getRoot = { error("bounded read expected") },
            readRootOutcome = {
                reads++
                resolveActiveWindow(
                    BoundedBlockingOutcome.Completed(WindowRead(root, null)),
                    isCurrent = true,
                    onFailure = { throw it },
                )
            },
            discardRoot = { it.recycle() },
        )
        try {
            assertSame(root, context.queryRuleWithRootOutcome(rule, target).node)
            assertSame(root, context.queryRuleWithRootOutcome(rule, target).node)
            assertEquals(1, reads)
            assertSame(root, context.rootCache.value)
        } finally {
            target.recycle()
            root.recycle()
        }
    }

    @Test
    fun rootCacheInvalidationDuringReadIsReportedAsContentionAndDiscardsLateRoot() {
        val target = newNode("Target")
        val root = newNode("Root").setGeneratedTime()
        val rule = resolvedTestRules("[{matches:'*',matchRoot:true}]").single()
        var discarded = 0
        lateinit var context: A11yContext
        context = A11yContext(
            getRoot = { error("bounded read expected") },
            readRootOutcome = {
                context.rootCache.value = null
                BoundedBlockingOutcome.Completed(root)
            },
            discardRoot = {
                assertSame(root, it)
                discarded++
            },
        )
        try {
            val result = context.queryRuleWithRootOutcome(rule, target)
            assertNull(result.node)
            assertEquals(BoundedBlockingOutcome.Busy, result.rootReadOutcome)
            assertNull(context.rootCache.value)
            assertEquals(1, discarded)
        } finally {
            target.recycle()
            root.recycle()
        }
    }

    @Test
    fun clearAdvancesSnapshotEvenWhenThereIsNoCachedRoot() {
        val cache = RootNodeCache()
        val before = cache.snapshot
        cache.value = null
        assertNull(cache.value)
        assertNotSame(before, cache.snapshot)
        assertFalse(cache.replace(before, null))
    }

    @Test
    fun previousSiblingFallbackUsesPhysicalOffsetsAcrossNullSlots() {
        val before = newNode("Before")
        val target = newNode("Target")
        val parent = newNode("Parent")
        connect(parent, listOf(before, null, target), target)

        assertNull(match(target, "Before + Target"))
        assertSame(target, match(target, "Before +(2) Target"))
    }

    @Test
    fun followingSiblingFallbackUsesPhysicalOffsetsAcrossNullSlots() {
        val target = newNode("Target")
        val after = newNode("After")
        val parent = newNode("Parent")
        connect(parent, listOf(target, null, after), target)

        assertNull(match(target, "After - Target"))
        assertSame(target, match(target, "After -(2) Target"))
    }

    @Test
    fun missingTargetReturnsNoPreviousOrFollowingSiblings() {
        val before = newNode("Before")
        val after = newNode("After")
        val target = newNode("Target")
        val parent = newNode("Parent")
        connect(parent, listOf(before, null, after), target)

        assertNull(match(target, "Before +(2) Target"))
        assertNull(match(target, "After -(2) Target"))
    }

    @Test
    fun clearingRootCacheDuringValidationLeavesExcludeUnknownAndRejectsTarget() {
        val target = newNode("Target")
        val root = newNode("Root").setGeneratedTime()
        val rules = resolvedTestRules("[{matches:'*',excludeMatches:['[parent=null]']}]")
        val context = A11yContext(getRoot = { null })
        context.rootCache.value = root
        nodeShadow(root).setOnTextRead { context.rootCache.value = null }

        val result = context.queryRuleWithRootOutcome(rules.single(), target)
        var actions = 0
        forEachPriorityMatch(
            rules = rules,
            query = { result },
            onRootContention = {},
        ) { _, _ -> actions++ }

        assertNull(result.node)
        assertEquals(0, actions)
        assertNull(context.rootCache.value)
    }

    private fun match(node: AccessibilityNodeInfo, selectorSource: String): AccessibilityNodeInfo? {
        val selector = Selector.compile(selectorSource).value
        return A11yContext(getRoot = { null }).querySelfOrSelector(
            node,
            selector,
            MatchOptions(fastQuery = false),
        )
    }

    private fun connect(
        parent: AccessibilityNodeInfo,
        children: List<AccessibilityNodeInfo?>,
        target: AccessibilityNodeInfo,
    ) {
        nodeShadow(parent).setTestChildren(children)
        children.filterNotNull().forEach { nodeShadow(it).setTestParent(parent) }
        nodeShadow(target).setTestParent(parent)
    }

    private fun newNode(className: String): AccessibilityNodeInfo =
        AccessibilityNodeInfo.obtain().also { it.className = className }

    private fun nodeShadow(node: AccessibilityNodeInfo): A11yContextTraversalNodeShadow =
        Shadow.extract(node) as A11yContextTraversalNodeShadow
}

@Implements(AccessibilityNodeInfo::class)
class A11yContextTraversalNodeShadow : ShadowAccessibilityNodeInfo() {
    private var testChildren: List<AccessibilityNodeInfo?> = emptyList()
    private var testParent: AccessibilityNodeInfo? = null
    private var onTextRead: (() -> Unit)? = null

    fun setTestChildren(children: List<AccessibilityNodeInfo?>) {
        testChildren = children
    }

    fun setTestParent(parent: AccessibilityNodeInfo) {
        testParent = parent
    }

    fun setOnTextRead(callback: () -> Unit) {
        onTextRead = callback
    }

    @Implementation
    override fun getChildCount(): Int = testChildren.size

    @Implementation
    override fun getChild(index: Int): AccessibilityNodeInfo? = testChildren.getOrNull(index)

    @Implementation
    override fun getParent(): AccessibilityNodeInfo? = testParent

    @Implementation
    override fun getText(): CharSequence? {
        onTextRead?.invoke()
        return null
    }
}
