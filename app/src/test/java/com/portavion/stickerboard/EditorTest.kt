package com.portavion.stickerboard

import org.junit.Assert.assertEquals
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
}
