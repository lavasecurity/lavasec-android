package com.lavasec.app.reactnative

import android.app.Activity
import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import com.facebook.react.bridge.BridgeReactContext
import com.facebook.react.internal.featureflags.ReactNativeFeatureFlags
import com.facebook.react.internal.featureflags.ReactNativeFeatureFlagsForTests
import com.facebook.react.views.scroll.ReactScrollView
import com.lavasec.app.security.NativePasscodeField
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The shipping passcode form inside React Native's own ScrollView, on the compact emulator screen.
 * PasscodeRoot first reserves 160 for the form and corrects it to 48 once native has measured it.
 * That correction moves the form down without resizing its field, so Android's own reveal, which
 * follows the field's measurement, does not run again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 36], application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
class NativePasscodeRevealTest {
    private var originalFlags: Pair<Any, Any>? = null
    private lateinit var page: Page

    @Before fun mountForm() {
        // Each test restarts uptime, but Android's animation clock remembers the previous test.
        // Going back in time makes a scroll jump to its end, which would hide a missing reveal.
        frames(((uptime - SystemClock.uptimeMillis()) / FRAME_MILLIS).toInt() + 1)
        // RN's own seam for JVM tests without JNI; upstream defaults stay unchanged.
        val flags = ReactNativeFeatureFlags::class.java
        originalFlags = checkNotNull(flags.getDeclaredField("accessorProvider").apply { isAccessible = true }.get(null)) to
            checkNotNull(flags.getDeclaredField("accessor").apply { isAccessible = true }.get(null))
        ReactNativeFeatureFlagsForTests.setUp()
        page = Page(Robolectric.buildActivity(Activity::class.java).setup().get())
        page.form.bind(); page.settle()
        assertTrue("Fabric focuses the field before its first frame exists", page.field.hasFocus() && page.field.height == 0)
    }

    @After fun retireForm() {
        page.close()
        uptime = SystemClock.uptimeMillis()
        val previous = originalFlags ?: return
        val flags = ReactNativeFeatureFlags::class.java
        flags.getDeclaredField("accessorProvider").apply { isAccessible = true }.set(null, previous.first)
        flags.getDeclaredField("accessor").apply { isAccessible = true }.set(null, previous.second)
    }

    @Test fun `the form height correction keeps the field above an open keyboard`() {
        page.commit(viewport = KEYBOARD_OPEN, formHeight = 160)
        page.assertFieldFullyVisible()
        page.commit(viewport = KEYBOARD_OPEN, formHeight = 48)
        page.assertFieldFullyVisible()
    }

    @Test fun `a height correction during the first scroll still ends with the field visible`() {
        page.commit(viewport = KEYBOARD_CLOSED, formHeight = 160)
        page.commit(viewport = KEYBOARD_OPEN, formHeight = 160, settleFrames = 4)
        page.commit(viewport = KEYBOARD_OPEN, formHeight = 48)
        page.assertFieldFullyVisible()
    }

    @Test fun `a keyboard that opens after the height correction keeps the field visible`() {
        page.commit(viewport = KEYBOARD_CLOSED, formHeight = 160)
        page.commit(viewport = KEYBOARD_CLOSED, formHeight = 48)
        assertEquals("Nothing needs scrolling while the whole page fits", 0, page.scroll.scrollY)
        page.commit(viewport = KEYBOARD_OPEN, formHeight = 48)
        page.assertFieldFullyVisible()
    }

    @Test fun `scrolling by hand is never undone and a retired form leaves the page alone`() {
        page.commit(viewport = KEYBOARD_OPEN, formHeight = 48)
        page.assertFieldFullyVisible()
        page.scroll.scrollTo(0, 0); page.settle()
        assertEquals("Reading the heading must not be undone", 0, page.scroll.scrollY)
        page.form.retire()
        page.commit(viewport = KEYBOARD_OPEN - 20, formHeight = 48)
        assertEquals("A retired form never scrolls the page", 0, page.scroll.scrollY)
    }

    /** Applies one Fabric commit's changed frames, one view at a time and parent first. */
    private class Page(private val activity: Activity) {
        val field = NativePasscodeField(activity) { true }.apply { setSingleLine() }
        private val visit = NativePasscodeFormVisit(activity, field, { true }, {}).also(NativePasscodeForms::register)
        val form = LavaPasscodeFormView(activity).apply { suppliedActivity = activity; ownerID = visit.id }
        private val content = FabricGroup(activity).apply { addView(form) }
        @Suppress("DEPRECATION")
        val scroll = ReactScrollView(BridgeReactContext(activity)).apply {
            addView(content)
            // No JS runs here: RN's own throttle holds back its scroll events, not the scrolling.
            scrollEventThrottle = Int.MAX_VALUE
            lastScrollDispatchTime = System.currentTimeMillis()
        }

        init { activity.setContentView(FabricGroup(activity).apply { addView(scroll) }); settle() }

        /** PasscodeScreen centres its column: 24 padding, four 28 gaps, a 48 symbol, text, form. */
        fun commit(viewport: Int, formHeight: Int, settleFrames: Int = 45) {
            val column = 24 + 48 + 4 * 28 + TEXT_HEIGHT + formHeight + 24
            val page = maxOf(viewport, 384, column)
            val formTop = 24 + 28 + 48 + 28 + TEXT_HEIGHT + 28 + (page - column) / 2
            scroll.frame(0, 0, 288, viewport)
            content.frame(0, 0, 288, page)
            form.frame(24, formTop, 240, formHeight)
            settle(settleFrames)
        }

        fun settle(count: Int = 45) = frames(count) { scroll.computeScroll() }

        fun assertFieldFullyVisible() {
            val bounds = Rect(0, 0, field.width, field.height)
            scroll.offsetDescendantRectToMyCoords(field, bounds)
            val visible = scroll.scrollY..scroll.scrollY + scroll.height
            assertTrue("The field keeps its full touch target: $bounds", bounds.height() >= 48)
            assertTrue("The focused field $bounds must be inside the visible page $visible",
                bounds.top in visible && bounds.bottom in visible)
        }

        fun close() { visit.close(); activity.finish() }

        private fun View.frame(left: Int, top: Int, width: Int, height: Int) {
            if (this.left == left && this.top == top && this.width == width && this.height == height) return
            measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            layout(left, top, left + width, top + height)
        }

        /** Like ReactViewGroup: Fabric owns every child frame, so this never places them itself. */
        private class FabricGroup(activity: Activity) : FrameLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
                setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) = Unit
        }
    }

    private companion object {
        const val FRAME_MILLIS = 16L
        const val KEYBOARD_CLOSED = 488
        const val KEYBOARD_OPEN = 229
        const val TEXT_HEIGHT = 60
        var uptime = 0L

        /** Robolectric does not draw, so [draw] advances the platform's own scroll animation. */
        fun frames(count: Int, draw: () -> Unit = {}) = repeat(count) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MILLIS))
            draw()
        }
    }
}
