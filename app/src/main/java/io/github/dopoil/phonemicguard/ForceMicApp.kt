package io.github.dopoil.phonemicguard

import android.app.Application
import android.os.Handler
import android.os.Looper
import io.github.dopoil.phonemicguard.config.UiPrefsStore
import com.google.android.material.color.DynamicColors
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet

class ForceMicApp : Application() {

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)

        runCatching {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    xposedService = service
                    UiPrefsStore.syncPendingToRemote(this@ForceMicApp)
                    notifyServiceChanged(service)
                }

                override fun onServiceDied(service: XposedService) {
                    if (xposedService === service) {
                        xposedService = null
                    }
                    notifyServiceChanged(null)
                }
            })
        }
    }

    companion object {
        private val mainHandler = Handler(Looper.getMainLooper())
        private val listeners = CopyOnWriteArraySet<(XposedService?) -> Unit>()

        @Volatile
        var xposedService: XposedService? = null
            private set

        fun addServiceListener(listener: (XposedService?) -> Unit) {
            listeners.add(listener)
        }

        fun removeServiceListener(listener: (XposedService?) -> Unit) {
            listeners.remove(listener)
        }

        fun frameworkLabel(): String? {
            val svc = xposedService ?: return null
            return runCatching {
                "${svc.frameworkName} ${svc.frameworkVersion} (API ${svc.apiVersion})"
            }.getOrNull()
        }

        private fun notifyServiceChanged(service: XposedService?) {
            mainHandler.post {
                for (l in listeners) {
                    runCatching { l(service) }
                }
            }
        }
    }
}
