package com.portavion.stickerboard

import org.junit.Assert.assertEquals
import org.junit.Test

class EditorTest {
    private val cutout = Style.Styled(Look.Cutout)
    private val dieCut = Style.Styled(Look.DieCut)
    private val styles = listOf(Style.Original, Style.Saved, cutout, dieCut)

    @Test
    fun uprightStickerWithoutASavedLookWritesAnythingButTheOriginal() {
        val expected = mapOf(
            Style.Original to SaveAction.None,
            Style.Saved to SaveAction.Write(Style.Saved, QuarterTurn.Zero),
            cutout to SaveAction.Write(cutout, QuarterTurn.Zero),
            dieCut to SaveAction.Write(dieCut, QuarterTurn.Zero),
        )
        assertEquals(expected, styles.associateWith { resolveSaveAction(hasSavedLook = false, it, QuarterTurn.Zero) })
    }

    @Test
    fun uprightStickerWithASavedLookClearsItForTheOriginal() {
        val expected = mapOf(
            Style.Original to SaveAction.ClearLook,
            Style.Saved to SaveAction.None,
            cutout to SaveAction.Write(cutout, QuarterTurn.Zero),
            dieCut to SaveAction.Write(dieCut, QuarterTurn.Zero),
        )
        assertEquals(expected, styles.associateWith { resolveSaveAction(hasSavedLook = true, it, QuarterTurn.Zero) })
    }

    @Test
    fun turnedStickerIsAlwaysWritten() {
        for (hasSavedLook in listOf(false, true)) {
            for (style in styles) {
                for (turn in listOf(QuarterTurn.Clockwise90, QuarterTurn.HalfTurn, QuarterTurn.CounterClockwise90)) {
                    assertEquals(SaveAction.Write(style, turn), resolveSaveAction(hasSavedLook, style, turn))
                }
            }
        }
    }
}
