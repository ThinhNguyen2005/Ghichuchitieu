package com.notepay.data.local

import android.content.pm.PackageManager
import com.google.common.truth.Truth.assertThat
import com.notepay.BuildConfig
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayNotificationSecuritySmokeTest {
    @Test
    fun verifyPlayFlavorExcludesNotificationComponents() {
        assertThat(BuildConfig.FLAVOR).isEqualTo("play")

        val context = RuntimeEnvironment.getApplication()
        assertThat(context.packageName).isEqualTo(BuildConfig.APPLICATION_ID)
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or
                PackageManager.GET_SERVICES or
                PackageManager.GET_PROVIDERS or
                PackageManager.GET_RECEIVERS,
        )

        val permissions = packageInfo.requestedPermissions.orEmpty().toList()
        assertThat(permissions).contains("android.permission.INTERNET")
        assertThat(permissions).doesNotContain("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE")
        assertThat(permissions).doesNotContain("android.permission.READ_SMS")

        val internalProviders = packageInfo.providers.orEmpty()
            .filter { provider -> provider.packageName == context.packageName }
        assertThat(internalProviders).isNotEmpty()
        assertThat(internalProviders.all { provider -> !provider.exported }).isTrue()

        assertThat(packageInfo.receivers.orEmpty().none { receiver ->
            receiver.name == "com.notepay.service.NotificationActionReceiver"
        }).isTrue()
        assertThat(packageInfo.services.orEmpty().none { service ->
            service.name == "com.notepay.service.NotePayNotificationListenerService"
        }).isTrue()
        assertThat(packageInfo.services.orEmpty().none { service ->
            service.permission == "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"
        }).isTrue()
    }
}
