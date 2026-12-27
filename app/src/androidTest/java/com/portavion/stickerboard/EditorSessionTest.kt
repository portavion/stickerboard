package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EditorSessionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "editor-session-test-${System.nanoTime()}")
    private val store = StickerStore(File(dir, "stickers"), File(dir, "cache"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val starter = FxEntitlements()

    /** Stops editor work and removes this test's stickers. */
    @After
    fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test
    fun savedStickerOpensDirectlyOnStyleStageWithoutRestartingAdjust() = runBlocking {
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
        assertFalse(ready.canSave(starter))
        assertFalse(ready.needsCutoutModel)

        session.pickFx(StickerFx.Kirakira)
        val tweaked = session.state as Editor.Ready
        assertEquals(SaveAction.Write(Style.Saved), tweaked.saveAction(starter))
        assertTrue(tweaked.canSave(starter))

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

        assertTrue(awaitSave { saved, failed -> session.save(store, starter, saved, failed) })
        val persisted = store.list().single()
        assertEquals(StickerFx.Kirakira, persisted.fx)
        assertTrue(persisted.look != null)
    }

    /** A blocked look deletion must leave the editor open for both ways of restoring the original. */
    @Test
    fun failedClearCanBeRetried() = runBlocking {
        val original = (store.import(pngBytes(Color.BLUE).inputStream()) as ImportResult.Saved).sticker
        val sticker = store.saveLook(original, solidBitmap(Color.RED))!!
        val session = EditorSession.start(context, scope, sticker)
        awaitReady(session)
        session.pick(Style.Original)
        val blocker = File(sticker.look!!.file.parentFile, "${sticker.stem}.fx")
        assertTrue(blocker.mkdir())
        assertFalse(awaitSave { saved, failed -> session.save(store, starter, saved, failed) })
        assertTrue((session.state as Editor.Ready).canSave(starter))
        assertFalse(awaitSave { saved, failed -> session.useOriginal(store, saved, failed) })
        assertEquals(sticker, store.list().single())
        assertTrue(blocker.delete())
        assertTrue(awaitSave { saved, failed -> session.useOriginal(store, saved, failed) })
        assertEquals(original, store.list().single())
    }

    @Test
    fun uneditedStickerStillOpensOnAdjust() = runBlocking {
        val unedited = (store.import(pngBytes(Color.GREEN).inputStream()) as ImportResult.Saved).sticker

        val session = EditorSession.start(context, scope, unedited)
        val ready = awaitReady(session)

        assertTrue(ready.step is EditorStep.Adjust)
        assertTrue(ready.needsCutoutModel)
        val savedPhoto = awaitSave { saved, failed ->
            session.edit { it.withCrop(CropRect(0f, 0f, 0.5f, 1f)) }
            session.proceedToStyles()
            session.save(store, starter, saved, failed)
            val saving = (session.state as Editor.Ready).step as EditorStep.StyleStage
            assertTrue(saving.saving)
            assertEquals(CutoutState.Paused, saving.cutout)
        }
        assertTrue(savedPhoto)
        val look = StickerStore.decode(store.list().single().look!!, maxPx = 1024)!!
        assertEquals(16, look.width)
        assertEquals(32, look.height)
    }

    private suspend fun awaitSave(start: (onSaved: () -> Unit, onFailed: () -> Unit) -> Unit): Boolean {
        val result = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) { start({ result.complete(true) }, { result.complete(false) }) }
        return withTimeout(5000) { result.await() }
    }

    private suspend fun awaitReady(session: EditorSession): Editor.Ready = withTimeout(5000) {
        while (session.state is Editor.Loading) delay(20)
        session.state as Editor.Ready
    }

    private fun solidBitmap(color: Int): Bitmap =
        Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun pngBytes(color: Int): ByteArray =
        ByteArrayOutputStream().apply {
            solidBitmap(color).compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
}
