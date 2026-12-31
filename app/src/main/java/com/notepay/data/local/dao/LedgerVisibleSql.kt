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

    const val PAYMENT_LINKS = """((p.wallet_id IS NULL OR EXISTS (
          SELECT 1 FROM wallets w WHERE w.id=p.wallet_id AND w.scope_key=p.scope_key AND """ + WALLET +
        """)) AND (p.transaction_id IS NULL OR EXISTS (
          SELECT 1 FROM transactions t JOIN wallets w ON w.id=t.wallet_id AND w.scope_key=t.scope_key
          WHERE t.id=p.transaction_id AND t.scope_key=p.scope_key AND t.deleted_at_epoch_ms IS NULL AND """ + WALLET + ")))"

    const val DEBT = """((d.scope_key='LOCAL' AND d.wallet_id IS NULL)
        OR (d.wallet_id IS NOT NULL AND EXISTS (
          SELECT 1 FROM wallets w WHERE w.id=d.wallet_id AND w.scope_key=d.scope_key AND """ + WALLET + """)))
        AND NOT EXISTS (SELECT 1 FROM debt_payments p WHERE p.debt_id=d.id AND
            NOT (p.scope_key=d.scope_key AND """ + PAYMENT_LINKS + "))"
    const val PAYMENT = """(EXISTS (SELECT 1 FROM debts d WHERE d.id=p.debt_id AND d.scope_key=p.scope_key AND """ +
        DEBT + ") AND " + PAYMENT_LINKS + ")"

    // Debt/split operations remain device-local until their collaboration policy exists.
    const val LOCAL_WALLET = """
        w.scope_key='LOCAL' AND w.is_shared=0 AND w.remote_id IS NULL
            AND w.shared_role IS NULL AND w.sync_status='LOCAL_ONLY'
    """
    const val LOCAL_DEBT = """d.scope_key='LOCAL' AND
        (d.wallet_id IS NULL OR EXISTS (SELECT 1 FROM wallets w WHERE w.id=d.wallet_id AND """ +
        LOCAL_WALLET + "))"
    const val LOCAL_PAYMENT = """p.scope_key='LOCAL' AND
        EXISTS (SELECT 1 FROM debts d WHERE d.id=p.debt_id AND """ + LOCAL_DEBT + """)
        AND (p.wallet_id IS NULL OR EXISTS (SELECT 1 FROM wallets w WHERE w.id=p.wallet_id AND """ +
        LOCAL_WALLET + """))
        AND (p.transaction_id IS NULL OR EXISTS (
          SELECT 1 FROM transactions t JOIN wallets w ON t.wallet_id=w.id AND t.scope_key=w.scope_key
            WHERE t.id=p.transaction_id AND t.deleted_at_epoch_ms IS NULL AND """ + LOCAL_WALLET + "))"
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
