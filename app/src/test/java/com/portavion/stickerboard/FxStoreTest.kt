package com.portavion.stickerboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FxStoreTest {
    private val fresh = FxEntitlements()
    private val arcade = FxCatalog.pack("arcade")!!
    private val mood = FxCatalog.pack("mood")!!

    @Test
    fun onlyTheStartersAreUnlockedOnAFreshInstall() {
        assertEquals(
            setOf(StickerFx.None, StickerFx.Hellfire, StickerFx.Kirakira),
            StickerFx.entries.filterTo(HashSet(), fresh::isUnlocked),
        )
        assertEquals(6, fresh.lockedStoreCount())
    }

    @Test
    fun theShopListsEveryAnimationOnceWithItsPack() {
        assertEquals(StickerFx.effects.toSet(), FxCatalog.products.map { it.fx }.toSet())
        assertEquals(FxCatalog.products.size, FxCatalog.products.distinctBy { it.fx.id }.size)
        assertEquals(
            mapOf(
                StickerFx.Polychrome to "arcade",
                StickerFx.Glitch to "arcade",
                StickerFx.AcidMelt to "arcade",
                StickerFx.LoveCrush to "mood",
                StickerFx.SadRain to "mood",
                StickerFx.Intensifies to null,
            ),
            FxCatalog.storeProducts.associate { it.fx to FxCatalog.packFor(it.fx)?.id },
        )
        assertEquals(arcade, FxCatalog.packFor(StickerFx.Glitch))
        assertNull(FxCatalog.packFor(StickerFx.Intensifies))
        assertNull(FxCatalog.product(StickerFx.None))
    }

    @Test
    fun unlockingOneAnimationLeavesTheRestLocked() {
        val owned = fresh.unlock(StickerFx.Glitch)
        assertTrue(owned.isUnlocked(StickerFx.Glitch))
        assertFalse(owned.isUnlocked(StickerFx.Polychrome))
        assertEquals(5, owned.lockedStoreCount())
        assertEquals(1, owned.ownedCountInPack(arcade))
        assertFalse(owned.isPackUnlocked(arcade))
        assertEquals(0, owned.ownedCountInPack(mood))
    }

    @Test
    fun unlockingAPackUnlocksEverythingInIt() {
        val owned = fresh.unlock(StickerFx.Glitch).unlockPack(arcade)
        assertTrue(owned.isPackUnlocked(arcade))
        assertEquals(3, owned.ownedCountInPack(arcade))
        assertFalse(owned.isPackUnlocked(mood))
        assertEquals(3, owned.lockedStoreCount())
    }

    @Test
    fun buyingEverySingleInAPackOwnsThePack() {
        assertTrue(fresh.unlock(StickerFx.LoveCrush).unlock(StickerFx.SadRain).isPackUnlocked(mood))
    }

    @Test
    fun unlockingTwiceChangesNothing() {
        val single = fresh.unlock(StickerFx.Glitch)
        assertEquals(single, single.unlock(StickerFx.Glitch))
        val pack = fresh.unlockPack(arcade)
        assertEquals(pack, pack.unlockPack(arcade))
        assertEquals(fresh, fresh.unlock(StickerFx.None).unlock(StickerFx.Hellfire))
    }

    @Test
    fun theDropBannerLeadsToTheArcadePack() {
        val banner = fresh.activeBanner()!!
        assertEquals("drop_arcade_pack", banner.id)
        assertEquals("arcade", banner.packId)
    }

    @Test
    fun theDropBannerHidesOnceDismissed() {
        assertNull(fresh.dismissBanner("drop_arcade_pack").activeBanner())
        assertEquals("drop_arcade_pack", fresh.dismissBanner("another").activeBanner()?.id)
    }

    @Test
    fun theDropBannerHidesOnceThePackIsFullyUnlocked() {
        assertEquals("drop_arcade_pack", fresh.unlock(StickerFx.Polychrome).activeBanner()?.id)
        assertNull(fresh.unlockPack(arcade).activeBanner())
    }

    @Test
    fun resettingLocksTheShopAndBringsTheBannerBack() {
        val reset = fresh.unlockPack(arcade).unlockPack(mood).dismissBanner("drop_arcade_pack").resetToStarter()
        assertEquals(6, reset.lockedStoreCount())
        assertTrue(reset.isUnlocked(StickerFx.Hellfire))
        assertEquals("drop_arcade_pack", reset.activeBanner()?.id)
    }
}
