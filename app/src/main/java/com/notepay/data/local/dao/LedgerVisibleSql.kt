package com.notepay.data.local.dao

internal object LedgerVisibleSql {
    const val WALLET = """(
        (w.scope_key='LOCAL' AND w.is_shared=0 AND w.remote_id IS NULL
            AND w.shared_role IS NULL AND w.sync_status='LOCAL_ONLY')
        OR (:accountScope IS NOT NULL AND substr(w.scope_key,1,8)='ACCOUNT:'
            AND w.scope_key=:accountScope AND w.is_shared=1
            AND w.remote_id IS NOT NULL AND length(trim(w.remote_id))>0
            AND w.shared_role IN ('OWNER','EDITOR','VIEWER'))
    )"""
    const val TRANSACTIONS =
        " FROM transactions t JOIN wallets w ON w.id=t.wallet_id AND w.scope_key=t.scope_key" +
            " WHERE t.deleted_at_epoch_ms IS NULL AND " + WALLET

    // Debt and bill-split bookkeeping is personal; collaboration has no
    // authoritative server debt relation. Preserve unverified historical rows
    // in a separate read-only recovery projection, not normal financial totals.
    const val LOCAL_WALLET = """
        w.scope_key='LOCAL' AND w.is_shared=0 AND w.remote_id IS NULL
            AND w.shared_role IS NULL AND w.sync_status='LOCAL_ONLY'
    """
    const val LOCAL_DEBT_BASE = """d.scope_key='LOCAL' AND
        (d.wallet_id IS NULL OR EXISTS (SELECT 1 FROM wallets w WHERE w.id=d.wallet_id AND """ +
        LOCAL_WALLET + "))"

    private const val LOCAL_DEBT_CURRENCY =
        """COALESCE((SELECT currency_code FROM wallets WHERE id=d.wallet_id AND scope_key='LOCAL'),'VND')"""

    private const val LOCAL_PAYMENT_VALID = """p.scope_key='LOCAL' AND p.amount_cents>0
        AND (p.wallet_id IS NULL OR EXISTS (
            SELECT 1 FROM wallets w WHERE w.id=p.wallet_id AND """ + LOCAL_WALLET +
        " AND w.currency_code=" + LOCAL_DEBT_CURRENCY + """))
        AND (p.transaction_id IS NULL OR (p.wallet_id IS NOT NULL AND EXISTS (
            SELECT 1 FROM transactions t WHERE t.id=p.transaction_id AND t.scope_key='LOCAL'
                AND t.wallet_id=p.wallet_id AND t.amount_cents=p.amount_cents
                AND t.type=CASE d.type WHEN 'LEND' THEN 'INCOME' ELSE 'EXPENSE' END
                AND t.deleted_at_epoch_ms IS NULL AND t.is_internal_transfer=0 AND t.transfer_group_id IS NULL
        ) AND (SELECT COUNT(*) FROM debt_payments q WHERE q.transaction_id=p.transaction_id)=1
          AND NOT EXISTS (SELECT 1 FROM bill_splits s WHERE s.transaction_id=p.transaction_id OR s.reconciliation_tx_id=p.transaction_id)))"""

    const val LOCAL_DEBT = LOCAL_DEBT_BASE + """ AND d.type IN ('LEND','BORROW') AND d.original_amount_cents>0
        AND NOT EXISTS (SELECT 1 FROM debt_payments p WHERE p.debt_id=d.id AND NOT (""" +
        LOCAL_PAYMENT_VALID + "))"
    const val LOCAL_PAYMENT = """p.scope_key='LOCAL' AND EXISTS (
        SELECT 1 FROM debts d WHERE d.id=p.debt_id AND """ + LOCAL_DEBT + ")"

    // Only exact verified account + current visible membership may expose
    // account-linked recovery history. No ownership inference via numeric IDs.
    const val DEBT_RECOVERY = """((d.scope_key='LOCAL' AND NOT (""" + LOCAL_DEBT + """))
        OR (:accountScope IS NOT NULL AND d.scope_key=:accountScope AND EXISTS (
            SELECT 1 FROM wallets w WHERE w.id=d.wallet_id AND w.scope_key=d.scope_key AND """ + WALLET + ")))"
    const val DEBT_RECOVERY_PROJECTION = """SELECT d.id AS debtId,
        CASE WHEN d.scope_key!='LOCAL' OR (""" + LOCAL_DEBT_BASE + """) THEN d.person_name ELSE NULL END AS personName,
        (SELECT COUNT(*) FROM debt_payments p WHERE p.debt_id=d.id AND p.scope_key=d.scope_key) AS recordedPaymentCount,
        CASE WHEN d.scope_key='LOCAL' THEN 0 ELSE 1 END AS isSharedHistory
        FROM debts d WHERE """ + DEBT_RECOVERY + " ORDER BY d.id"

    // LOCAL review counts only. UNKNOWN contributes separate counts, never raw rows.
    const val LOCAL_DEBT_REVIEW_METADATA =
        "SELECT (SELECT COUNT(*) FROM debts d WHERE d.scope_key='LOCAL' AND NOT (" +
            LOCAL_DEBT + ")) AS localReviewDebts," +
            "(SELECT COUNT(*) FROM debt_payments p WHERE p.scope_key='LOCAL' AND EXISTS (" +
            "SELECT 1 FROM debts d WHERE d.id=p.debt_id AND d.scope_key='LOCAL' AND NOT (" +
            LOCAL_DEBT + "))) AS localReviewPayments," +
            "(SELECT COUNT(*) FROM debts WHERE scope_key='QUARANTINE') AS unknownDebts," +
            "(SELECT COUNT(*) FROM debt_payments WHERE scope_key='QUARANTINE') AS unknownPayments"

    const val LOCAL_SPLIT = """
        FROM bill_splits s JOIN transactions t ON t.id=s.transaction_id AND t.scope_key=s.scope_key
        JOIN wallets w ON w.id=t.wallet_id AND w.scope_key=t.scope_key
        WHERE s.scope_key='LOCAL' AND t.deleted_at_epoch_ms IS NULL AND """ + LOCAL_WALLET + """
        AND (s.reconciliation_tx_id IS NULL OR EXISTS (
          SELECT 1 FROM transactions rt JOIN wallets rw ON rt.wallet_id=rw.id AND rt.scope_key=rw.scope_key
          WHERE rt.id=s.reconciliation_tx_id AND rt.scope_key=s.scope_key
            AND rt.deleted_at_epoch_ms IS NULL AND rw.is_shared=0
            AND rw.remote_id IS NULL AND rw.shared_role IS NULL AND rw.sync_status='LOCAL_ONLY'))
    """
}
