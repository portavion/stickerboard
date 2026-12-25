package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EditorSessionTest {
    @Test
    fun savedStickerOpensDirectlyOnStyleStageWithoutRestartingAdjust() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "editor-session-test-${System.nanoTime()}").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val store = StickerStore(File(dir, "stickers"), File(dir, "cache"))
            val original = (store.import(pngBytes(Color.BLUE).inputStream()) as ImportResult.Saved).sticker
            val savedLookBitmap = solidBitmap(Color.RED)
            val savedSticker = store.saveLook(original, savedLookBitmap, StickerFx.Hellfire)!!

            val session = EditorSession.start(context, scope, savedSticker)
            val ready = awaitReady(session)
            val step = ready.step as EditorStep.StyleStage

            assertEquals(CutoutState.Idle, step.cutout)
            assertEquals(Style.Saved, step.activeStyle)
            assertEquals(StickerFx.Hellfire, step.fx)
            assertEquals(setOf(Style.Saved, Style.Original), step.previews.keys)
            assertFalse(ready.canSave)
            assertFalse(ready.needsCutoutModel)

            session.pickFx(StickerFx.Kirakira)
            val tweaked = session.state as Editor.Ready
            assertEquals(SaveAction.Write(Style.Saved), tweaked.saveAction)
            assertTrue(tweaked.canSave)

            session.backToAdjust()
            val adjust = session.state as Editor.Ready
            assertTrue(adjust.step is EditorStep.Adjust)
            assertTrue(adjust.needsCutoutModel)

            session.backToSaved()
            val returned = session.state as Editor.Ready
            val returnedStyle = returned.step as EditorStep.StyleStage
            assertEquals(CutoutState.Idle, returnedStyle.cutout)
            assertEquals(StickerFx.Kirakira, returnedStyle.fx)
            assertFalse(returned.needsCutoutModel)

            var didSave = false
            session.save(store, onSaved = { didSave = true }, onFailed = { error("save failed") })
            awaitCondition { didSave }
            val persisted = store.list().single()
            assertEquals(StickerFx.Kirakira, persisted.fx)
            assertTrue(persisted.look != null)
            session.cancel()
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun uneditedStickerStillOpensOnAdjust() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "editor-session-unedited-${System.nanoTime()}").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val store = StickerStore(File(dir, "stickers"), File(dir, "cache"))
            val unedited = (store.import(pngBytes(Color.GREEN).inputStream()) as ImportResult.Saved).sticker

            val session = EditorSession.start(context, scope, unedited)
            val ready = awaitReady(session)

            assertTrue(ready.step is EditorStep.Adjust)
            assertTrue(ready.needsCutoutModel)
            session.cancel()
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private suspend fun awaitReady(session: EditorSession): Editor.Ready {
        awaitCondition { session.state is Editor.Ready }
        return session.state as Editor.Ready
    }

    private suspend fun awaitCondition(predicate: () -> Boolean) {
        repeat(100) {
            if (predicate()) return
            delay(20)
        }
        error("Timed out waiting for editor state")
    }

    private fun solidBitmap(color: Int): Bitmap =
        Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun pngBytes(color: Int): ByteArray =
        ByteArrayOutputStream().apply {
            solidBitmap(color).compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
}
