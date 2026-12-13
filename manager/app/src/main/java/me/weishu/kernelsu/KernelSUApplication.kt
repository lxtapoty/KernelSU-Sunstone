package me.weishu.kernelsu

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import android.system.Os
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import com.ghost.df.BootScheduler
import com.ghost.df.DfService
import com.ghost.df.KeepAliveHelper
import me.weishu.kernelsu.data.repository.SettingsRepositoryImpl
import me.weishu.kernelsu.ui.viewmodel.SuperUserViewModel
import okhttp3.Cache
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

lateinit var ksuApp: KernelSUApplication

class KernelSUApplication : Application(), ViewModelStoreOwner {

    companion object {
        private const val WATCHDOG_RESTART_COOLDOWN_MS = 15_000L

        fun setEnableOnBackInvokedCallback(appInfo: ApplicationInfo, enable: Boolean) {
            try {
                val applicationInfoClass = ApplicationInfo::class.java
                val method = applicationInfoClass.getDeclaredMethod("setEnableOnBackInvokedCallback", Boolean::class.javaPrimitiveType)
                method.isAccessible = true
                method.invoke(appInfo, enable)
            } catch (error: ReflectiveOperationException) {
                Log.w("KernelSUApplication", "Could not configure predictive back", error)
            }
        }
    }

    lateinit var okhttpClient: OkHttpClient
    val updateHttpClient: OkHttpClient by lazy {
        okhttpClient.newBuilder().dispatcher(Dispatcher()).build()
    }
    private val appViewModelStore by lazy { ViewModelStore() }
    private val initialized = AtomicBoolean(false)

    private fun isUserUnlocked(): Boolean =
        getSystemService(UserManager::class.java)?.isUserUnlocked == true

    override fun onCreate() {
        super.onCreate()
        ksuApp = this

        if (isUserUnlocked()) {
            initializeAfterUnlock()
        } else {
            // Defer credential-encrypted initialization until user unlocks the device.
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (isUserUnlocked()) {
                        runCatching { unregisterReceiver(this) }
                        initializeAfterUnlock()
                    }
                }
            }
            val filter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
        }
    }

    private fun initializeAfterUnlock() {
        if (!initialized.compareAndSet(false, true)) {
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val enable = SettingsRepositoryImpl().enablePredictiveBack
            HiddenApiBypass.addHiddenApiExemptions("Landroid/content/pm/ApplicationInfo;->setEnableOnBackInvokedCallback")
            setEnableOnBackInvokedCallback(applicationInfo, enable)
        }

        val superUserViewModel = ViewModelProvider(this)[SuperUserViewModel::class.java]
        superUserViewModel.loadAppList()

        val webroot = File(dataDir, "webroot")
        if (!webroot.exists()) {
            webroot.mkdir()
        }

        val isMainProcess = runCatching { getProcessName() == packageName }.getOrDefault(true)
        if (isMainProcess) {
            runCatching { BootScheduler.schedule(this) }
            runCatching { KeepAliveHelper.scheduleKeepAliveAlarm(this, KeepAliveHelper.ALARM_INTERVAL_MS) }
            registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
                private var lastAttemptElapsed = 0L
                override fun onActivityResumed(activity: Activity) {
                    val now = SystemClock.elapsedRealtime()
                    if (!DfService.isRunning() && (lastAttemptElapsed == 0L || now - lastAttemptElapsed >= WATCHDOG_RESTART_COOLDOWN_MS)) {
                        lastAttemptElapsed = now
                        runCatching { DfService.startWatchdog(applicationContext) }
                    }
                }
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            })
        }

        // Provide working env for rust's temp_dir()
        Os.setenv("TMPDIR", cacheDir.absolutePath, true)

        okhttpClient =
            OkHttpClient.Builder().cache(Cache(File(cacheDir, "okhttp"), 10 * 1024 * 1024))
                .addInterceptor { block ->
                    block.proceed(
                        block.request().newBuilder()
                            .header("User-Agent", "KernelSU/${BuildConfig.VERSION_CODE}")
                            .header("Accept-Language", Locale.getDefault().toLanguageTag()).build()
                    )
                }.build()
    }

    override val viewModelStore: ViewModelStore
        get() = appViewModelStore
}
