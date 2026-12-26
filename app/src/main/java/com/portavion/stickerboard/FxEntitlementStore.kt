package com.portavion.stickerboard

import android.content.Context
import android.content.SharedPreferences

/** Keeps [FxEntitlements] on this phone, shared by the app and the keyboard. Each change returns the new value. */
class FxEntitlementStore private constructor(private val prefs: SharedPreferences) {
    /** The entitlements on disk. */
    fun read(): FxEntitlements = update { it }

    /** Unlocks [fx]. */
    fun unlock(fx: StickerFx): FxEntitlements = update { it.unlock(fx) }

    /** Unlocks every animation in [pack]. */
    fun unlockPack(pack: FxPack): FxEntitlements = update { it.unlockPack(pack) }

    /** Hides the banner [bannerId] for good. */
    fun dismissBanner(bannerId: String): FxEntitlements = update { it.dismissBanner(bannerId) }

    /** Locks everything but the starters and brings every banner back. */
    fun resetToStarter(): FxEntitlements = update { it.resetToStarter() }

    private fun update(step: (FxEntitlements) -> FxEntitlements): FxEntitlements = synchronized(this) {
        val current = FxEntitlements(
            unlockedIds = prefs.getStringSet(KEY_UNLOCKED, null).orEmpty().toSet(),
            dismissedBannerIds = prefs.getStringSet(KEY_DISMISSED, null).orEmpty().toSet(),
        )
        val next = step(current)
        if (next != current) {
            prefs.edit()
                .putStringSet(KEY_UNLOCKED, next.unlockedIds)
                .putStringSet(KEY_DISMISSED, next.dismissedBannerIds)
                .apply()
        }
        next
    }

    companion object {
        private const val PREFS = "fx_store"
        private const val KEY_UNLOCKED = "unlocked"
        private const val KEY_DISMISSED = "dismissed_banners"

        private val lock = Any()
        private var instance: FxEntitlementStore? = null

        /** The one store for this process. */
        fun of(context: Context): FxEntitlementStore = synchronized(lock) {
            instance ?: FxEntitlementStore(
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ).also { instance = it }
        }
    }
}
