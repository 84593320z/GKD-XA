package li.gkd.app.service

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException

/** Writes beside the target, syncs the complete temp file, then atomically renames it into place. */
internal class AtomicFileWriter(
    private val rename: (File, File) -> Unit = { source, target ->
        Os.rename(source.absolutePath, target.absolutePath)
    },
    private val syncFile: (FileDescriptor) -> Unit = { descriptor -> descriptor.sync() },
    private val syncParent: (File) -> Unit = { parent ->
        val descriptor = Os.open(
            parent.absolutePath,
            OsConstants.O_RDONLY,
            0,
        )
        try {
            Os.fsync(descriptor)
        } finally {
            Os.close(descriptor)
        }
    },
) {
    fun write(target: File, contents: ByteArray) {
        val parent = target.absoluteFile.parentFile
            ?: throw IOException("Target has no parent directory: $target")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IOException("Unable to create parent directory: $parent")
        }
        val temporary = File.createTempFile(".${target.name}.", ".tmp", parent)
        try {
            restrictToOwner(temporary)
            FileOutputStream(temporary).use { output ->
                output.write(contents)
                output.flush()
                syncFile(output.fd)
            }
            rename(temporary, target)
            syncParent(parent)
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    fun delete(target: File) {
        if (target.exists() && !target.delete()) {
            throw IOException("Unable to delete target: $target")
        }
        val parent = target.absoluteFile.parentFile
            ?: throw IOException("Target has no parent directory: $target")
        syncParent(parent)
    }

    private fun restrictToOwner(file: File) {
        file.setReadable(false, false)
        file.setWritable(false, false)
        if (!file.setReadable(true, true) || !file.setWritable(true, true)) {
            throw IOException("Unable to restrict file permissions: $file")
        }
    }
}
