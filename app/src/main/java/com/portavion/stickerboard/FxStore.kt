package com.portavion.stickerboard

/**
 * One [StickerFx] as the shop lists it. [priceLabel] is the launch price, shown struck through while
 * the beta is free. [packId] names the [FxPack] that also contains it, or null for a standalone single.
 */
data class FxProduct(
    val fx: StickerFx,
    val sku: String,
    val priceLabel: String,
    val packId: String?,
    val isStarter: Boolean,
    val isNew: Boolean,
    val descriptionRes: Int,
)

/** Several animations sold together. [retailPriceLabel] is what [items] cost bought one by one. */
data class FxPack(
    val id: String,
    val sku: String,
    val titleRes: Int,
    val taglineRes: Int,
    val items: List<StickerFx>,
    val priceLabel: String,
    val retailPriceLabel: String,
    val savingsPercent: Int,
    val isNew: Boolean,
    val gradientStart: Long,
    val gradientMid: Long,
    val gradientEnd: Long,
)

/** Where tapping an [AnnouncementBanner] leads. */
sealed interface BannerTarget {
    /** The detail sheet of the pack with [packId]. */
    data class Pack(val packId: String) : BannerTarget

    /** The detail sheet of one animation. */
    data class Single(val fx: StickerFx) : BannerTarget

    /** The shop with no sheet open. */
    data object Shop : BannerTarget
}

/** A dismissible announcement on the library screen. */
data class AnnouncementBanner(
    val id: String,
    val tagRes: Int,
    val titleRes: Int,
    val bodyRes: Int,
    val ctaRes: Int,
    val previewFx: StickerFx,
    val target: BannerTarget,
)

/** Which products the shop lists. */
enum class FxStoreFilter { All, Packs, Singles, Owned }

/** The detail sheet open over the shop. */
sealed interface ShopSheet {
    /** One animation. */
    data class Single(val fx: StickerFx) : ShopSheet

    /** A pack with every animation in it. */
    data class Pack(val pack: FxPack) : ShopSheet
}

/** Everything the shop offers. The catalog ships with the app, so nothing is fetched. */
object FxCatalog {
    private const val SINGLE_PRICE = "$0.99"

    /** Every pack, in display order. */
    val packs: List<FxPack> = listOf(
        FxPack(
            id = "arcade",
            sku = "fx_pack_arcade",
            titleRes = R.string.shop_pack_arcade,
            taglineRes = R.string.shop_pack_arcade_tagline,
            items = listOf(StickerFx.Polychrome, StickerFx.Glitch, StickerFx.AcidMelt),
            priceLabel = "$1.99",
            retailPriceLabel = "$2.97",
            savingsPercent = 33,
            isNew = true,
            gradientStart = 0xFF24263A,
            gradientMid = 0xFF3A2E8C,
            gradientEnd = 0xFF7D2AE8,
        ),
        FxPack(
            id = "mood",
            sku = "fx_pack_mood",
            titleRes = R.string.shop_pack_mood,
            taglineRes = R.string.shop_pack_mood_tagline,
            items = listOf(StickerFx.LoveCrush, StickerFx.SadRain),
            priceLabel = "$1.49",
            retailPriceLabel = "$1.98",
            savingsPercent = 25,
            isNew = false,
            gradientStart = 0xFF24263A,
            gradientMid = 0xFF8E245F,
            gradientEnd = 0xFF374B7D,
        ),
    )

    /** Every animation: the free starters, then the ones the shop unlocks. */
    val products: List<FxProduct> = listOf(
        starter(StickerFx.Hellfire, R.string.fx_hellfire_description),
        starter(StickerFx.Kirakira, R.string.fx_kirakira_description),
        single(StickerFx.Polychrome, R.string.fx_polychrome_description, isNew = true),
        single(StickerFx.Glitch, R.string.fx_glitch_description, isNew = true),
        single(StickerFx.AcidMelt, R.string.fx_acid_melt_description, isNew = true),
        single(StickerFx.LoveCrush, R.string.fx_love_crush_description),
        single(StickerFx.SadRain, R.string.fx_sad_rain_description),
        single(StickerFx.Intensifies, R.string.fx_intensifies_description),
    )

    /** The animations that start locked. */
    val storeProducts: List<FxProduct> = products.filterNot { it.isStarter }

    /** Every announcement, most important first. */
    val banners: List<AnnouncementBanner> = listOf(
        AnnouncementBanner(
            id = "drop_arcade_pack",
            tagRes = R.string.shop_banner_new_drop,
            titleRes = R.string.shop_banner_arcade_title,
            bodyRes = R.string.shop_banner_arcade_body,
            ctaRes = R.string.shop_banner_try,
            previewFx = StickerFx.Polychrome,
            target = BannerTarget.Pack("arcade"),
        ),
    )

    /** The product for [fx], or null for [StickerFx.None], which is not an animation. */
    fun product(fx: StickerFx): FxProduct? = products.find { it.fx == fx }

    /** The pack with [id], or null when there is none. */
    fun pack(id: String): FxPack? = packs.find { it.id == id }

    /** The pack that contains [fx], or null when it is only sold on its own. */
    fun packFor(fx: StickerFx): FxPack? = packs.find { fx in it.items }

    private fun starter(fx: StickerFx, descriptionRes: Int) = FxProduct(
        fx = fx,
        sku = "fx_${fx.id}",
        priceLabel = "$0.00",
        packId = null,
        isStarter = true,
        isNew = false,
        descriptionRes = descriptionRes,
    )

    private fun single(fx: StickerFx, descriptionRes: Int, isNew: Boolean = false) = FxProduct(
        fx = fx,
        sku = "fx_${fx.id}",
        priceLabel = SINGLE_PRICE,
        packId = packFor(fx)?.id,
        isStarter = false,
        isNew = isNew,
        descriptionRes = descriptionRes,
    )
}

/** What this install has unlocked, and which announcements it has dismissed. */
data class FxEntitlements(
    val unlockedIds: Set<String> = emptySet(),
    val dismissedBannerIds: Set<String> = emptySet(),
) {
    /** Whether [fx] can be saved and sent. [StickerFx.None] and the starters always can. */
    fun isUnlocked(fx: StickerFx): Boolean =
        fx == StickerFx.None || fx.id in unlockedIds || FxCatalog.product(fx)?.isStarter == true

    /** Whether every animation in [pack] is unlocked, together or one by one. */
    fun isPackUnlocked(pack: FxPack): Boolean = pack.items.all(::isUnlocked)

    /** How many animations in [pack] are unlocked. */
    fun ownedCountInPack(pack: FxPack): Int = pack.items.count(::isUnlocked)

    /** How many animations in the shop are still locked. */
    fun lockedStoreCount(): Int = FxCatalog.storeProducts.count { !isUnlocked(it.fx) }

    /** These entitlements with [fx] unlocked. */
    fun unlock(fx: StickerFx): FxEntitlements =
        if (isUnlocked(fx)) this else copy(unlockedIds = unlockedIds + fx.id)

    /** These entitlements with everything in [pack] unlocked. */
    fun unlockPack(pack: FxPack): FxEntitlements = pack.items.fold(this, FxEntitlements::unlock)

    /** These entitlements with the banner [bannerId] hidden. */
    fun dismissBanner(bannerId: String): FxEntitlements = copy(dismissedBannerIds = dismissedBannerIds + bannerId)

    /** The first banner that isn't dismissed and still leads to something locked, or null. */
    fun activeBanner(): AnnouncementBanner? = FxCatalog.banners.firstOrNull { banner ->
        banner.id !in dismissedBannerIds && when (val target = banner.target) {
            is BannerTarget.Pack -> FxCatalog.pack(target.packId)?.let { !isPackUnlocked(it) } == true
            is BannerTarget.Single -> !isUnlocked(target.fx)
            BannerTarget.Shop -> true
        }
    }

    /** A fresh install's entitlements: only the starters, with every banner back. */
    fun resetToStarter(): FxEntitlements = FxEntitlements()
}
