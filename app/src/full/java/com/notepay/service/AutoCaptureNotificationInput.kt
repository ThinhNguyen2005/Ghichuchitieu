package com.notepay.service

import android.os.Bundle
import android.service.notification.StatusBarNotification
import com.notepay.BuildConfig
import com.notepay.data.datastore.KnownBankApps
import com.notepay.data.datastore.LearnedCaptureDecision
import com.notepay.data.datastore.NotificationCaptureStore
import com.notepay.domain.notification.BankNotificationClassifier
import com.notepay.domain.notification.ClassifiedNotification
import com.notepay.domain.notification.LearnedNotificationDecision
import com.notepay.domain.notification.NotificationDecision

internal fun NotePayNotificationListenerService.resolveSourcePackage(sbn: StatusBarNotification?): String? {
    if (sbn == null) return null
    val rawPackageName = sbn.packageName
    val isTpBankDebugSimulation = BuildConfig.DEBUG &&
        rawPackageName == applicationContext.packageName &&
        sbn.notification.channelId == "tpbank_simulation_channel"
    return when {
        isTpBankDebugSimulation -> KnownBankApps.TPBANK_PACKAGE
        rawPackageName == applicationContext.packageName -> null
        else -> rawPackageName
    }
}

internal fun extractNotificationBody(extras: Bundle): String? {
    val text = extras.getCharSequence("android.text")?.toString()
    val bigText = extras.getCharSequence("android.bigText")?.toString()
    // Trích xuất android.textLines (InboxStyle) thường dùng cho tin nhắn nhiều dòng của ngân hàng
    val textLinesStr = extras.getCharSequenceArray("android.textLines")
        ?.joinToString("\n") { it.toString() }
    return listOfNotNull(text, bigText, textLinesStr).maxByOrNull { it.length }
}

internal suspend fun classifyNotification(
    packageName: String,
    title: String?,
    textToParse: String?,
    captureStore: NotificationCaptureStore?,
    scopeFingerprint: (String) -> String = { it },
): ClassifiedNotification {
    val preliminary = BankNotificationClassifier.classify(packageName, title, textToParse)
    if (preliminary.decision == NotificationDecision.REJECTED) return preliminary

    val learnedDecision = if (captureStore != null) {
        when (captureStore.learnedDecision(scopeFingerprint(preliminary.fingerprint.orEmpty()))) {
            LearnedCaptureDecision.APPROVED -> LearnedNotificationDecision.APPROVED
            LearnedCaptureDecision.REJECTED -> LearnedNotificationDecision.REJECTED
            LearnedCaptureDecision.NONE -> LearnedNotificationDecision.NONE
        }
    } else {
        LearnedNotificationDecision.NONE
    }
    val classified = if (learnedDecision == LearnedNotificationDecision.NONE) {
        preliminary
    } else {
        BankNotificationClassifier.classify(
            packageName = packageName,
            title = title,
            body = textToParse,
            learnedDecision = learnedDecision,
            learnedFingerprint = preliminary.fingerprint,
        )
    }
    return classified.copy(fingerprint = classified.fingerprint?.let(scopeFingerprint))
}
