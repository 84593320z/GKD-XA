package li.gkd.app.util

import android.system.ErrnoException
import android.system.OsConstants

/** Classify one cause only. Android's Os.open/fsync can report errno directly. */
internal fun Throwable.isPermissionDenial(): Boolean = when (this) {
    is SecurityException, is java.nio.file.AccessDeniedException, is kotlin.io.AccessDeniedException -> true
    is ErrnoException -> errno == OsConstants.EACCES || errno == OsConstants.EPERM
    else -> false
}
