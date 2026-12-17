package com.santa.app

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.santa.core.data.BuildSettings
import com.santa.domain.ConversationRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Named

@HiltAndroidApp
class SantaApplication : Application() {
    @Inject
    lateinit var conversation: ConversationRepository

    override fun onCreate() {
        super.onCreate()
        // Connected only while the app is on screen. The process lifecycle, unlike the
        // activity's, is not interrupted by rotation.
        val process = ProcessLifecycleOwner.get()
        process.lifecycleScope.launch {
            process.repeatOnLifecycle(Lifecycle.State.STARTED) { conversation.maintainConnection() }
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
object BuildModule {
    @Provides
    fun buildSettings() = BuildSettings(BuildConfig.DEFAULT_BACKEND_URL)

    @Provides
    @Named("allowCleartext")
    fun allowCleartext(): Boolean = BuildConfig.ALLOW_CLEARTEXT
}
