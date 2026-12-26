package com.portavion.stickerboard

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorTest {
    private val cutout = Style.Styled(Look.Cutout)
    private val dieCut = Style.Styled(Look.DieCut)
    private val styles = listOf(Style.Original, Style.Saved, cutout, dieCut)

    @Test
    fun uneditedPhotoWithoutASavedLookWritesAnythingButTheOriginal() {
        val expected = mapOf(
            Style.Original to SaveAction.None,
            Style.Saved to SaveAction.Write(Style.Saved),
            cutout to SaveAction.Write(cutout),
            dieCut to SaveAction.Write(dieCut),
        )
        assertEquals(expected, styles.associateWith { resolveSaveAction(hasSavedLook = false, it, photoEdited = false) })
    }

    @Test
    fun uneditedPhotoWithASavedLookClearsItForTheOriginal() {
        val expected = mapOf(
            Style.Original to SaveAction.ClearLook,
            Style.Saved to SaveAction.None,
            cutout to SaveAction.Write(cutout),
            dieCut to SaveAction.Write(dieCut),
        )
        assertEquals(expected, styles.associateWith { resolveSaveAction(hasSavedLook = true, it, photoEdited = false) })
    }

    @Test
    fun editedPhotoIsAlwaysWritten() {
        for (hasSavedLook in listOf(false, true)) {
            for (style in styles) {
                assertEquals(SaveAction.Write(style), resolveSaveAction(hasSavedLook, style, photoEdited = true))
            }
        }
    }

    @Test
    fun fxChangesWriteSavedLookAndNeverClearAnActiveEffect() {
        assertEquals(
            SaveAction.None,
            resolveSaveAction(
                hasSavedLook = true,
                chosen = Style.Saved,
                photoEdited = false,
                fx = StickerFx.Hellfire,
                savedFx = StickerFx.Hellfire,
            ),
        )
        assertEquals(
            SaveAction.Write(Style.Saved),
            resolveSaveAction(
                hasSavedLook = true,
                chosen = Style.Saved,
                photoEdited = false,
                fx = StickerFx.None,
                savedFx = StickerFx.Hellfire,
            ),
        )
        assertEquals(
            SaveAction.Write(Style.Saved),
            resolveSaveAction(
                hasSavedLook = true,
                chosen = Style.Saved,
                photoEdited = false,
                fx = StickerFx.Kirakira,
                savedFx = StickerFx.Hellfire,
            ),
        )
        assertEquals(
            SaveAction.Write(Style.Original),
            resolveSaveAction(
                hasSavedLook = true,
                chosen = Style.Original,
                photoEdited = false,
                fx = StickerFx.Hellfire,
                savedFx = StickerFx.Hellfire,
            ),
        )
        assertEquals(
            SaveAction.ClearLook,
            resolveSaveAction(
                hasSavedLook = true,
                chosen = Style.Original,
                photoEdited = false,
                fx = StickerFx.None,
                savedFx = StickerFx.Hellfire,
            ),
        )
    }

    @Test
    fun aLockedEffectIsNeverSavedUntilItIsUnlocked() {
        val locked = FxEntitlements()
        val unlocked = locked.unlock(StickerFx.Polychrome)
        for (hasSavedLook in listOf(false, true)) {
            for (photoEdited in listOf(false, true)) {
                for (style in styles) {
                    val save = { entitlements: FxEntitlements ->
                        resolveSaveAction(
                            hasSavedLook,
                            style,
                            photoEdited,
                            fx = StickerFx.Polychrome,
                            isFxUnlocked = entitlements.isUnlocked(StickerFx.Polychrome),
                        )
                    }
                    assertEquals(SaveAction.Locked, save(locked))
                    assertEquals(SaveAction.Write(style), save(unlocked))
                }
            }
        }
    }

    @Test
    fun loadingASavedStickerDoesNotWarmTheCutoutModel() {
        val original = ImageFile(File("photo.png"), ImageFormat.PNG)
        val look = ImageFile(File("looks/photo.png"), ImageFormat.PNG)
        val unedited = Sticker(original, look = null)
        val saved = Sticker(original, look = look, fx = StickerFx.Hellfire)

        assertTrue(Editor.Loading(unedited).needsCutoutModel)
        assertFalse(Editor.Loading(saved).needsCutoutModel)
        assertFalse(Editor.Unreadable(unedited).needsCutoutModel)
        assertFalse(Editor.Unreadable(saved).needsCutoutModel)
    }
}
