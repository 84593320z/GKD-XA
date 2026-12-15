package li.gkd.app.priv

import android.os.IBinder
import priv.kit.core.binder.PrivilegeBinderWrapper

class CompatServiceBinder(
    private val serviceName: String,
) {
    @Volatile
    private var cached: IBinder? = null

    fun get(): IBinder {
        cached?.takeIf { it.pingBinder() }?.let { return it }
        val binder = try {
            PrivilegeBinderWrapper.fromSystemService(serviceName)
        } catch (e: Throwable) {
            throw IllegalStateException("$serviceName 服务 binder 获取失败：${e.message}", e)
        } ?: throw IllegalStateException("$serviceName 服务 binder 为空")
        cached = binder
        return binder
    }
}
