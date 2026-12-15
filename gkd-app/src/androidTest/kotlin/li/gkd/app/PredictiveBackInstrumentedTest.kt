package li.gkd.app

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.util.Log
import android.widget.FrameLayout
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.ui.home.SettingsVm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Opt in with -e gkdGestureTest true on a disposable gesture-navigation emulator. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class PredictiveBackInstrumentedTest {
    @Test
    fun edgeGestureFollowsSettingAcrossRecreation() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("gkdGestureTest") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val resolver = instrumentation.targetContext.contentResolver
        assertEquals("Select gesture navigation", 2, Settings.Secure.getInt(resolver, "navigation_mode", -1))
        runBlocking { withTimeout(120_000) { appRuntimeReady.await() } }
        val original = storeFlow.value.enablePredictiveBack
        val vm = SettingsVm()
        try {
            // MainActivity clears its launch Intent to prevent replay. ActivityScenario
            // compares that Intent to its original and ignores the resulting activity.
            instrumentation.startActivitySync(
                Intent(instrumentation.targetContext, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
            for (enabled in listOf(false, true, false)) {
                val previous = runBlocking(Dispatchers.Main) {
                    val activity = withTimeout(15_000) { MainActivity.awaitCurrentResumed() }
                    vm.setPredictiveBack(enabled)
                    activity.recreate()
                    activity
                }
                val starts = AtomicInteger()
                val progress = AtomicInteger()
                val commits = AtomicInteger()
                val finished = CountDownLatch(1)
                lateinit var surface: FrameLayout
                runBlocking(Dispatchers.Main) {
                    val activity = withTimeout(15_000) {
                        while (MainActivity.currentResumedOrNull() === previous) delay(30)
                        MainActivity.awaitCurrentResumed()
                    }
                    assertEquals(enabled, storeFlow.value.enablePredictiveBack)
                    // Isolate the real Activity dispatcher from dialogs (including first run)
                    // without accepting terms or saving navigation state in the test profile.
                    surface = FrameLayout(activity)
                    activity.setContentView(surface)
                    activity.onBackPressedDispatcher.addCallback(activity, object : OnBackPressedCallback(true) {
                        override fun handleOnBackStarted(backEvent: BackEventCompat) { starts.incrementAndGet() }
                        override fun handleOnBackProgressed(backEvent: BackEventCompat) { progress.incrementAndGet() }
                        override fun handleOnBackPressed() {
                            commits.incrementAndGet()
                            finished.countDown()
                        }
                    })
                }
                runBlocking(Dispatchers.Main) {
                    withTimeout(15_000) {
                        while (!surface.hasWindowFocus() || !surface.isLaidOut) delay(50)
                    }
                }
                instrumentation.waitForIdleSync()
                val y = surface.height / 2
                val swipe = "input touchscreen swipe 1 $y ${surface.width * 3 / 4} $y 600"
                ParcelFileDescriptor.AutoCloseInputStream(
                    instrumentation.uiAutomation.executeShellCommand(swipe),
                ).use { it.readBytes() }
                val received = finished.await(10, TimeUnit.SECONDS)
                instrumentation.waitForIdleSync()
                val result = "enabled=$enabled starts=$starts progress=$progress commits=$commits"
                Log.i("GkdBackTest", result)
                assertTrue(result, received)
                assertEquals(result, 1, commits.get())
                assertEquals(result, if (enabled) 1 else 0, starts.get())
                assertEquals(result, enabled, progress.get() > 0)
            }
        } finally {
            instrumentation.runOnMainSync {
                vm.setPredictiveBack(original)
                MainActivity.currentResumedOrNull()?.finish()
            }
        }
    }
}
