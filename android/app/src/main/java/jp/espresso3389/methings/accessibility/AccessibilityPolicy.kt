package jp.espresso3389.methings.accessibility

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class AccessMode(val id: String) {
    BLOCKLIST("blocklist"),
    ALLOWLIST("allowlist"),
    UNRESTRICTED("unrestricted");

    companion object {
        fun fromId(id: String?): AccessMode =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: BLOCKLIST
    }
}

data class AccessibilityPolicy(
    val paused: Boolean = false,
    val mode: AccessMode = AccessMode.BLOCKLIST,
    val allowlistPackages: Set<String> = emptySet(),
    val blocklistPackages: Set<String> = emptySet(),
    val protectPasswords: Boolean = true,
    val protectSelf: Boolean = true,
    val protectLockScreen: Boolean = true,
    val unlockEnabled: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("paused", paused)
        put("mode", mode.id)
        put("allowlist", JSONArray(allowlistPackages.sorted()))
        put("blocklist", JSONArray(blocklistPackages.sorted()))
        put("protect_passwords", protectPasswords)
        put("protect_self", protectSelf)
        put("protect_lock_screen", protectLockScreen)
        put("unlock_enabled", unlockEnabled)
    }

    companion object {
        fun parsePackageSet(raw: Collection<String>): Set<String> =
            raw.map { it.trim() }
                .filter { it.isNotEmpty() && !it.contains(' ') }
                .toSet()
    }
}

data class RecentUiCall(
    val tool: String,
    val targetPackage: String?,
    val timestampMs: Long,
    val allowed: Boolean,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("tool", tool)
        put("package", targetPackage ?: "")
        put("timestamp_ms", timestampMs)
        put("allowed", allowed)
    }
}

sealed class AccessDecision {
    data object Allowed : AccessDecision()
    data class Denied(val code: String, val message: String) : AccessDecision()
}

object AccessibilityPolicyEvaluator {
    private val SYSTEM_LOCK_PACKAGES = setOf(
        "com.android.systemui",
        "com.android.keyguard",
    )

    fun evaluate(
        policy: AccessibilityPolicy,
        targetPackage: String?,
        isAction: Boolean,
        isKeyguardLocked: Boolean,
        selfPackage: String,
        isUnlockCall: Boolean = false,
    ): AccessDecision {
        if (policy.paused) {
            return AccessDecision.Denied(
                code = "ui_paused",
                message = "UI control is paused by the user. Resume it in Settings or from the notification.",
            )
        }

        if (isUnlockCall) {
            if (!policy.unlockEnabled) {
                return AccessDecision.Denied(
                    code = "unlock_disabled",
                    message = "Local unlock (ui_unlock) is disabled. Enable it in Settings -> UI Control & Safety.",
                )
            }
            return AccessDecision.Allowed
        }

        if (policy.protectLockScreen && isKeyguardLocked) {
            return AccessDecision.Denied(
                code = "lock_screen_protected",
                message = "Device is locked. Unlock the screen first (or enable ui_unlock in Settings).",
            )
        }

        val pkg = targetPackage?.trim().orEmpty()
        if (pkg.isNotEmpty()) {
            if (policy.protectSelf && isAction && pkg == selfPackage) {
                return AccessDecision.Denied(
                    code = "self_app_protected",
                    message = "Direct UI actions on me.things ($selfPackage) are blocked by policy. Disable 'Protect me.things UI' in Settings to override.",
                )
            }

            if (policy.protectLockScreen && isKeyguardLocked && pkg in SYSTEM_LOCK_PACKAGES) {
                return AccessDecision.Denied(
                    code = "lock_screen_protected",
                    message = "Lock screen UI is protected.",
                )
            }

            when (policy.mode) {
                AccessMode.ALLOWLIST -> {
                    if (pkg !in policy.allowlistPackages) {
                        return AccessDecision.Denied(
                            code = "app_not_allowed",
                            message = "App '$pkg' is not in the Accessibility allowlist. Add it in Settings -> UI Control & Safety.",
                        )
                    }
                }
                AccessMode.BLOCKLIST -> {
                    if (pkg in policy.blocklistPackages) {
                        return AccessDecision.Denied(
                            code = "app_blocked",
                            message = "App '$pkg' is blocked by the Accessibility blocklist.",
                        )
                    }
                }
                AccessMode.UNRESTRICTED -> {
                    // Explicit user opt-in: allow all apps (password/self/lock-screen toggles still apply independently).
                }
            }
        } else if (policy.mode == AccessMode.ALLOWLIST) {
            return AccessDecision.Denied(
                code = "unknown_package_denied",
                message = "Active window package could not be determined under allowlist mode.",
            )
        }

        return AccessDecision.Allowed
    }
}

class AccessibilityPolicyStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _policy = MutableStateFlow(load())
    val policy: StateFlow<AccessibilityPolicy> = _policy.asStateFlow()

    private val _recentCalls = MutableStateFlow<List<RecentUiCall>>(emptyList())
    val recentCalls: StateFlow<List<RecentUiCall>> = _recentCalls.asStateFlow()

    private val callLock = Any()

    private fun load(): AccessibilityPolicy {
        return AccessibilityPolicy(
            paused = prefs.getBoolean(KEY_PAUSED, false),
            mode = AccessMode.fromId(prefs.getString(KEY_MODE, AccessMode.BLOCKLIST.id)),
            allowlistPackages = prefs.getStringSet(KEY_ALLOWLIST, emptySet())?.toSet() ?: emptySet(),
            blocklistPackages = prefs.getStringSet(KEY_BLOCKLIST, emptySet())?.toSet() ?: emptySet(),
            protectPasswords = prefs.getBoolean(KEY_PROTECT_PASSWORDS, true),
            protectSelf = prefs.getBoolean(KEY_PROTECT_SELF, true),
            protectLockScreen = prefs.getBoolean(KEY_PROTECT_LOCK_SCREEN, true),
            unlockEnabled = prefs.getBoolean(KEY_UNLOCK_ENABLED, false),
        )
    }

    fun update(newPolicy: AccessibilityPolicy) {
        val normalized = newPolicy.copy(
            allowlistPackages = AccessibilityPolicy.parsePackageSet(newPolicy.allowlistPackages),
            blocklistPackages = AccessibilityPolicy.parsePackageSet(newPolicy.blocklistPackages),
        )
        prefs.edit()
            .putBoolean(KEY_PAUSED, normalized.paused)
            .putString(KEY_MODE, normalized.mode.id)
            .putStringSet(KEY_ALLOWLIST, normalized.allowlistPackages)
            .putStringSet(KEY_BLOCKLIST, normalized.blocklistPackages)
            .putBoolean(KEY_PROTECT_PASSWORDS, normalized.protectPasswords)
            .putBoolean(KEY_PROTECT_SELF, normalized.protectSelf)
            .putBoolean(KEY_PROTECT_LOCK_SCREEN, normalized.protectLockScreen)
            .putBoolean(KEY_UNLOCK_ENABLED, normalized.unlockEnabled)
            .apply()
        _policy.value = normalized
    }

    fun setPaused(paused: Boolean): AccessibilityPolicy {
        val next = _policy.value.copy(paused = paused)
        update(next)
        return next
    }

    fun togglePaused(): AccessibilityPolicy = setPaused(!_policy.value.paused)

    fun recordCall(tool: String, targetPackage: String?, allowed: Boolean, nowMs: Long = System.currentTimeMillis()) {
        synchronized(callLock) {
            val next = (listOf(RecentUiCall(tool, targetPackage, nowMs, allowed)) + _recentCalls.value)
                .take(MAX_RECENT_CALLS)
            _recentCalls.value = next
        }
    }

    companion object {
        private const val PREFS_NAME = "methings_a11y_policy"
        private const val KEY_PAUSED = "paused"
        private const val KEY_MODE = "mode"
        private const val KEY_ALLOWLIST = "allowlist"
        private const val KEY_BLOCKLIST = "blocklist"
        private const val KEY_PROTECT_PASSWORDS = "protect_passwords"
        private const val KEY_PROTECT_SELF = "protect_self"
        private const val KEY_PROTECT_LOCK_SCREEN = "protect_lock_screen"
        private const val KEY_UNLOCK_ENABLED = "unlock_enabled"
        private const val MAX_RECENT_CALLS = 10
    }
}
