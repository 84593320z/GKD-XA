package li.gkd.app

import android.app.Activity
import android.app.Instrumentation
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.util.Log

/** Only compiled into the opt-in, test-only APK; no JUnit or AndroidX test dependencies. */
class PerfCheckInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val code = try {
            val flags = targetContext.applicationInfo.flags
            check(flags and ApplicationInfo.FLAG_TEST_ONLY != 0 && flags and ApplicationInfo.FLAG_DEBUGGABLE == 0)
            checkMissingBodyAndAiRoundTrip()
            result.putString(REPORT_KEY_STREAMRESULT, "GKD perf: subscription, backup, Main, CIO, AI passed\n")
            Activity.RESULT_OK
        } catch (error: Throwable) {
            result.putString(REPORT_KEY_STREAMRESULT, Log.getStackTraceString(error))
            Activity.RESULT_CANCELED
        }
        finish(code, result)
    }
}
