package jp.espresso3389.methings.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityPolicyTest {

    private val selfPkg = "jp.espresso3389.methings.v2"

    @Test
    fun pausedBlocksAllAccessIncludingUnlock() {
        val policy = AccessibilityPolicy(paused = true, unlockEnabled = true)
        val read = AccessibilityPolicyEvaluator.evaluate(
            policy = policy,
            targetPackage = "com.android.calculator2",
            isAction = false,
            isKeyguardLocked = false,
            selfPackage = selfPkg,
        )
        assertTrue(read is AccessDecision.Denied && read.code == "ui_paused")

        val unlock = AccessibilityPolicyEvaluator.evaluate(
            policy = policy,
            targetPackage = null,
            isAction = true,
            isKeyguardLocked = true,
            selfPackage = selfPkg,
            isUnlockCall = true,
        )
        assertTrue(unlock is AccessDecision.Denied && unlock.code == "ui_paused")
    }

    @Test
    fun blocklistBlocksListedAppAndAllowsOthers() {
        val policy = AccessibilityPolicy(
            mode = AccessMode.BLOCKLIST,
            blocklistPackages = setOf("com.example.bank"),
        )
        val blocked = AccessibilityPolicyEvaluator.evaluate(
            policy = policy,
            targetPackage = "com.example.bank",
            isAction = false,
            isKeyguardLocked = false,
            selfPackage = selfPkg,
        )
        assertTrue(blocked is AccessDecision.Denied && blocked.code == "app_blocked")

        val allowed = AccessibilityPolicyEvaluator.evaluate(
            policy = policy,
            targetPackage = "com.android.calculator2",
            isAction = true,
            isKeyguardLocked = false,
            selfPackage = selfPkg,
        )
        assertEquals(AccessDecision.Allowed, allowed)
    }

    @Test
    fun allowlistOnlyAllowsExplicitPackages() {
        val policy = AccessibilityPolicy(
            mode = AccessMode.ALLOWLIST,
            allowlistPackages = setOf("com.android.calculator2"),
        )
        val allowed = AccessibilityPolicyEvaluator.evaluate(
            policy = policy,
            targetPackage = "com.android.calculator2",
            isAction = true,
            isKeyguardLocked = false,
            selfPackage = selfPkg,
        )
        assertEquals(AccessDecision.Allowed, allowed)

        val denied = AccessibilityPolicyEvaluator.evaluate(
            policy = policy,
            targetPackage = "com.android.settings",
            isAction = false,
            isKeyguardLocked = false,
            selfPackage = selfPkg,
        )
        assertTrue(denied is AccessDecision.Denied && denied.code == "app_not_allowed")

        val unknown = AccessibilityPolicyEvaluator.evaluate(
            policy = policy,
            targetPackage = null,
            isAction = false,
            isKeyguardLocked = false,
            selfPackage = selfPkg,
        )
        assertTrue(unknown is AccessDecision.Denied && unknown.code == "unknown_package_denied")
    }

    @Test
    fun selfProtectionBlocksActionsButAllowsReads() {
        val policy = AccessibilityPolicy(protectSelf = true)
        val action = AccessibilityPolicyEvaluator.evaluate(
            policy = policy,
            targetPackage = selfPkg,
            isAction = true,
            isKeyguardLocked = false,
            selfPackage = selfPkg,
        )
        assertTrue(action is AccessDecision.Denied && action.code == "self_app_protected")

        val read = AccessibilityPolicyEvaluator.evaluate(
            policy = policy,
            targetPackage = selfPkg,
            isAction = false,
            isKeyguardLocked = false,
            selfPackage = selfPkg,
        )
        assertEquals(AccessDecision.Allowed, read)
    }

    @Test
    fun lockScreenProtectionAndUnlockOptIn() {
        val lockedDefault = AccessibilityPolicy(protectLockScreen = true, unlockEnabled = false)
        val normalOnLock = AccessibilityPolicyEvaluator.evaluate(
            policy = lockedDefault,
            targetPackage = "com.android.systemui",
            isAction = false,
            isKeyguardLocked = true,
            selfPackage = selfPkg,
        )
        assertTrue(normalOnLock is AccessDecision.Denied && normalOnLock.code == "lock_screen_protected")

        val unlockDenied = AccessibilityPolicyEvaluator.evaluate(
            policy = lockedDefault,
            targetPackage = "com.android.systemui",
            isAction = true,
            isKeyguardLocked = true,
            selfPackage = selfPkg,
            isUnlockCall = true,
        )
        assertTrue(unlockDenied is AccessDecision.Denied && unlockDenied.code == "unlock_disabled")

        val unlockAllowed = AccessibilityPolicyEvaluator.evaluate(
            policy = lockedDefault.copy(unlockEnabled = true),
            targetPackage = "com.android.systemui",
            isAction = true,
            isKeyguardLocked = true,
            selfPackage = selfPkg,
            isUnlockCall = true,
        )
        assertEquals(AccessDecision.Allowed, unlockAllowed)
    }

    @Test
    fun parsePackageSetTrimsAndDropsInvalidEntries() {
        val parsed = AccessibilityPolicy.parsePackageSet(
            listOf(" com.a.b ", "", "invalid pkg", "com.c.d", "com.a.b")
        )
        assertEquals(setOf("com.a.b", "com.c.d"), parsed)
    }
}
