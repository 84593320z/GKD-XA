package li.gkd.app

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.ViewModelProvider
import li.gkd.app.util.FolderUtils
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MainActivityColdStartupTest {
    @Test
    fun activityCreatesAndQueuesLaunchIntentBeforeStorageIsReady() {
        assertFalse(FolderUtils.isStorageReady)
        assertFalse(appRuntimeReady.isCompleted)

        val launchIntent = Intent(Intent.ACTION_MAIN)
        val controller = Robolectric.buildActivity(MainActivity::class.java, launchIntent).create()
        try {
            val activity = controller.get()
            val requests = ViewModelProvider(activity)[LaunchIntentDispatchViewModel::class.java]
            assertTrue(requests.hasOutstandingRequests())
            assertNull(activity.intent.action)
            assertFalse(FolderUtils.isStorageReady)
            assertFalse(appRuntimeReady.isCompleted)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun interruptedLaunchHintSurvivesAnotherCreationBeforeRuntimeIsReady() {
        val launchIntent = Intent(Intent.ACTION_MAIN)
        val initial = Robolectric.buildActivity(MainActivity::class.java, launchIntent).create()
        val interruptedState = Bundle()
        try {
            initial.saveInstanceState(interruptedState)
        } finally {
            initial.destroy()
        }

        val restored = Robolectric.buildActivity(MainActivity::class.java, launchIntent).create(interruptedState)
        try {
            val requests = ViewModelProvider(restored.get())[LaunchIntentDispatchViewModel::class.java]
            assertFalse(requests.hasOutstandingRequests())

            val nextState = Bundle()
            restored.saveInstanceState(nextState)
            assertTrue(nextState.getBoolean("li.gkd.app.MainActivity.interruptedLaunchIntent"))
        } finally {
            restored.destroy()
        }
    }
}
