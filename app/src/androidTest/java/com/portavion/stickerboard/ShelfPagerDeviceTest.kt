package com.portavion.stickerboard

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShelfPagerDeviceTest {
    @Test
    fun horizontalDragInterceptsAndVerticalDragYieldsToInnerGrid() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        lateinit var pager: ShelfPager
        lateinit var layoutManager: LinearLayoutManager
        lateinit var snapHelper: PagerSnapHelper

        instrumentation.runOnMainSync {
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
            snapHelper = PagerSnapHelper()
            val parent = FrameLayout(context)
            pager = ShelfPager(context).apply {
                this.layoutManager = layoutManager
                adapter = TestPagesAdapter()
                snapHelper.attachToRecyclerView(this)
            }
            parent.addView(pager, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY)
            parent.measure(wSpec, hSpec)
            parent.layout(0, 0, 1080, 600)
        }

        var interceptedVertical = true
        var interceptedHorizontal = false
        instrumentation.runOnMainSync {
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 540f, 300f, 0)
            pager.onInterceptTouchEvent(down)
            val moveDown = MotionEvent.obtain(downTime, downTime + 16, MotionEvent.ACTION_MOVE, 550f, 450f, 0)
            interceptedVertical = pager.onInterceptTouchEvent(moveDown)
            val cancel = MotionEvent.obtain(downTime, downTime + 32, MotionEvent.ACTION_CANCEL, 550f, 450f, 0)
            pager.onInterceptTouchEvent(cancel)
            down.recycle()
            moveDown.recycle()
            cancel.recycle()

            val hDownTime = SystemClock.uptimeMillis()
            val hDown = MotionEvent.obtain(hDownTime, hDownTime, MotionEvent.ACTION_DOWN, 540f, 300f, 0)
            pager.onInterceptTouchEvent(hDown)
            val hMove = MotionEvent.obtain(hDownTime, hDownTime + 16, MotionEvent.ACTION_MOVE, 340f, 310f, 0)
            interceptedHorizontal = pager.onInterceptTouchEvent(hMove)
            val hCancel = MotionEvent.obtain(hDownTime, hDownTime + 32, MotionEvent.ACTION_CANCEL, 340f, 310f, 0)
            pager.onInterceptTouchEvent(hCancel)
            hDown.recycle()
            hMove.recycle()
            hCancel.recycle()
        }

        assertFalse("Vertical drag should yield to inner grid", interceptedVertical)
        assertTrue("Horizontal drag should be intercepted by ShelfPager", interceptedHorizontal)
    }

    @Test
    fun draggingPastHalfwaySnapsToAdjacentCategoryPage() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        lateinit var pager: ShelfPager
        lateinit var layoutManager: LinearLayoutManager
        lateinit var snapHelper: PagerSnapHelper

        instrumentation.runOnMainSync {
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
            snapHelper = PagerSnapHelper()
            val parent = FrameLayout(context)
            pager = ShelfPager(context).apply {
                this.layoutManager = layoutManager
                adapter = TestPagesAdapter()
                snapHelper.attachToRecyclerView(this)
            }
            parent.addView(pager, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY)
            parent.measure(wSpec, hSpec)
            parent.layout(0, 0, 1080, 600)
        }

        fun snappedPosition(): Int {
            var pos = RecyclerView.NO_POSITION
            instrumentation.runOnMainSync {
                val view = snapHelper.findSnapView(layoutManager)
                if (view != null) pos = layoutManager.getPosition(view)
            }
            return pos
        }

        assertEquals(0, snappedPosition())

        // Drag left by more than half the page width -> snaps to page 1 (Recents).
        instrumentation.runOnMainSync {
            val t = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 900f, 300f, 0)
            pager.dispatchTouchEvent(down)
            down.recycle()
            for (step in 1..6) {
                val x = 900f - step * 120f
                val move = MotionEvent.obtain(t, t + step * 16L, MotionEvent.ACTION_MOVE, x, 300f, 0)
                pager.dispatchTouchEvent(move)
                move.recycle()
            }
            val up = MotionEvent.obtain(t, t + 112L, MotionEvent.ACTION_UP, 180f, 300f, 0)
            pager.dispatchTouchEvent(up)
            up.recycle()
        }
        assertEquals(1, snappedPosition())

        // Jump to page 2 (Library), then drag right by more than half -> snaps back to page 1 (Recents).
        instrumentation.runOnMainSync {
            pager.stopScroll()
            layoutManager.scrollToPositionWithOffset(2, 0)
            pager.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            )
            pager.layout(0, 0, 1080, 600)
        }
        assertEquals(2, snappedPosition())

        instrumentation.runOnMainSync {
            val t = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 180f, 300f, 0)
            pager.dispatchTouchEvent(down)
            down.recycle()
            for (step in 1..6) {
                val x = 180f + step * 120f
                val move = MotionEvent.obtain(t, t + step * 16L, MotionEvent.ACTION_MOVE, x, 300f, 0)
                pager.dispatchTouchEvent(move)
                move.recycle()
            }
            val up = MotionEvent.obtain(t, t + 112L, MotionEvent.ACTION_UP, 900f, 300f, 0)
            pager.dispatchTouchEvent(up)
            up.recycle()
        }
        assertEquals(1, snappedPosition())
    }

    private class TestPagesAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = Shelf.entries.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val page = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            }
            val innerGrid = RecyclerView(parent.context).apply {
                layoutManager = GridLayoutManager(parent.context, 4)
                adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                    override fun getItemCount() = 24
                    override fun onCreateViewHolder(p: ViewGroup, vt: Int) = object : RecyclerView.ViewHolder(
                        View(p.context).apply {
                            layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, 180)
                            isClickable = true
                        }
                    ) {}
                    override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) = Unit
                }
            }
            page.addView(innerGrid, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            return object : RecyclerView.ViewHolder(page) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
    }
}
