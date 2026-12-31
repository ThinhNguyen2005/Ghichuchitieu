package com.notepay.di

import com.notepay.data.backup.AndroidRestorePlatformReconciler
import com.notepay.data.backup.RestoreAdmission
import com.notepay.data.backup.RestorePlatformReconciler
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.security.AndroidKeystoreSecretCipher
import com.notepay.data.security.BinarySecretCipher
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

/** Staged binding against owner v15 gate. Do not install in main independently. */
@Singleton
class LedgerRestoreAdmission @Inject constructor(
    private val authority: LedgerAuthority,
) : RestoreAdmission {
    override suspend fun <T> restoreExclusive(block: suspend () -> T): T =
        authority.withRestoreExclusive(block)

    // A read snapshot shares serialization, but does not invalidate a valid actor.
    override suspend fun <T> localPortableRead(block: suspend () -> T): T =
        authority.withPortableReadExclusive(block)
}

@Module
@InstallIn(SingletonComponent::class)
abstract class BackupRecoveryModule {
    @Binds
    @Singleton
    abstract fun restoreAdmission(impl: LedgerRestoreAdmission): RestoreAdmission

    @Binds
    @Singleton
    abstract fun restorePlatformReconciler(impl: AndroidRestorePlatformReconciler): RestorePlatformReconciler

    @Binds
    @Singleton
    abstract fun binarySecretCipher(impl: AndroidKeystoreSecretCipher): BinarySecretCipher
}
