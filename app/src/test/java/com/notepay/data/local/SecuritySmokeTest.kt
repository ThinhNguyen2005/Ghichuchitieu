package com.notepay.data.local

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.notepay.BuildConfig
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.google.common.truth.Truth.assertThat

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecuritySmokeTest {

    @Test
    fun verifyNoDangerousPermissionsDeclared() {
        val context = RuntimeEnvironment.getApplication()
        val packageManager = context.packageManager
        val packageInfo = packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )

        val requestedPermissions = packageInfo.requestedPermissions ?: emptyArray()

        // Cả bản play và full đều có INTERNET
        assertThat(requestedPermissions.toList()).contains("android.permission.INTERNET")

        // Bản play không xin quyền đọc SMS / lắng nghe thông báo ngầm
        if (!context.packageName.contains(".full")) {
            assertThat(requestedPermissions.toList()).doesNotContain("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE")
        }
        assertThat(requestedPermissions.toList()).doesNotContain("android.permission.READ_SMS")
    }

    @Test
    fun verifyDataProtectionSettings() {
        val context = RuntimeEnvironment.getApplication()
        val appInfo = context.applicationInfo

        // allowBackup phải bằng false để tránh ADB backup exploit
        val isBackupAllowed = (appInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP) != 0
        assertThat(isBackupAllowed).isFalse()

        assertThat(appInfo.flags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC).isEqualTo(0)
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PROVIDERS
        )
        val internalProviders = packageInfo.providers.orEmpty()
            .filter { provider -> provider.packageName == context.packageName }

        assertThat(internalProviders.map { it.name }).containsAtLeast(
            "androidx.core.content.FileProvider",
            "androidx.startup.InitializationProvider"
        )
        assertThat(internalProviders.all { provider -> !provider.exported }).isTrue()
    }

    @Test
    fun verifyFullFlavorNotificationComponents() {
        if (BuildConfig.FLAVOR != "full") return

        val context = RuntimeEnvironment.getApplication()
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or
                PackageManager.GET_SERVICES or
                PackageManager.GET_PROVIDERS or
                PackageManager.GET_RECEIVERS,
        )

        val permissions = packageInfo.requestedPermissions.orEmpty().toList()
        assertThat(permissions).contains("android.permission.INTERNET")
        assertThat(permissions).doesNotContain("android.permission.READ_SMS")

        val internalProviders = packageInfo.providers.orEmpty()
            .filter { provider -> provider.packageName == context.packageName }
        assertThat(internalProviders).isNotEmpty()
        assertThat(internalProviders.all { provider -> !provider.exported }).isTrue()

        val actionReceivers = packageInfo.receivers.orEmpty().filter { receiver ->
            receiver.name == "com.notepay.service.NotificationActionReceiver"
        }
        assertThat(actionReceivers).hasSize(1)
        assertThat(actionReceivers.single().exported).isFalse()

        val notificationListeners = packageInfo.services.orEmpty().filter { service ->
            service.name == "com.notepay.service.NotePayNotificationListenerService"
        }
        assertThat(notificationListeners).hasSize(1)
        assertThat(notificationListeners.single().permission)
            .isEqualTo("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE")
    }

    @Test
    fun verifyPlayFlavorExcludesNotificationComponents() {
        if (BuildConfig.FLAVOR == "full") return

        val context = RuntimeEnvironment.getApplication()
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

    @Test
    fun verifyTargetSdkAndWidgetRefreshBroadcastHardening() {
        val context = RuntimeEnvironment.getApplication()
        assertThat(context.applicationInfo.targetSdkVersion).isEqualTo(36)

        val refreshReceivers = context.packageManager.queryBroadcastReceivers(
            Intent("com.notepay.action.REFRESH_WIDGETS"),
            0,
        )
        assertThat(refreshReceivers).isEmpty()
    }
}
