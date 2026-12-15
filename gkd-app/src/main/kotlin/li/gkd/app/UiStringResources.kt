package li.gkd.app

import android.app.Application
import androidx.annotation.StringRes
import java.util.Locale

/** Resolve against the current configuration on every read, including reads from services. */
internal object UiStringResources {
    @Volatile
    private var application: Application? = null

    fun attach(application: Application) {
        this.application = application
    }

    // A plain JVM caller or an Application still being constructed has no Resources yet.
    fun text(@StringRes id: Int, fallback: String): String =
        application?.getString(id) ?: fallback

    fun format(@StringRes id: Int, fallback: String, vararg args: Any?): String =
        application?.getString(id, *args) ?: String.format(Locale.ROOT, fallback, *args)
}
