package com.notepay.data.local

import androidx.lifecycle.SavedStateHandle
import com.notepay.domain.model.StaleLedgerDraftException
import kotlinx.coroutines.CancellationException

/**
 * ViewModel owns the exact permit selected when a draft/navigation item opens.
 * Durable origin fields reject an old SavedStateHandle after restore/process restart.
 * A null authority is reserved for existing isolated UI unit tests; production Hilt supplies it.
 */
class LedgerUiOrigin(
    private val authority: LedgerAuthority?,
    state: SavedStateHandle? = null,
    legacyDraftPresent: Boolean = false,
) {
    private val original: LedgerAuthority.Permit? = if (authority==null) null else {
        val savedEpoch=state?.get<String>(ORIGIN_EPOCH)
        val unprovenLegacyDraft = legacyDraftPresent || state?.get<Boolean>("tx_form_has_draft")==true ||
            state?.get<Boolean>("wallet_draft_active")==true || state?.get<Boolean>("transfer_form_visible")==true ||
            state?.contains("onboarding_step")==true || state?.contains("onboarding_wallet_name")==true
        if (savedEpoch!=null) authority.permitForOrigin(savedEpoch,state?.get<String>(ORIGIN_SCOPE))
        else if (unprovenLegacyDraft) null
        else authority.permit.value?.also {
            state?.set(ORIGIN_EPOCH,it.epoch)
            state?.set(ORIGIN_SCOPE,it.accountScope)
        }
    }

    suspend fun <T> run(action: suspend () -> T): T =
        if (authority==null) action()
        else authority.withOrigin(original ?: throw StaleLedgerDraftException(),action)

    suspend fun <T> result(action: suspend () -> T): Result<T> = try {
        Result.success(run(action))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }

    suspend fun <T> localSettings(action: suspend () -> T): T =
        run { if (authority == null) action() else authority.mutateLocalSettings(action) }

    fun snapshot(): LedgerAuthority.Permit? = original?.takeIf { isCurrent() }

    fun isCurrent(): Boolean = authority==null || original!=null && authority.permit.value===original

    companion object {
        private const val ORIGIN_EPOCH="ledger_origin_epoch_v15"
        private const val ORIGIN_SCOPE="ledger_origin_scope_v15"
    }
}
