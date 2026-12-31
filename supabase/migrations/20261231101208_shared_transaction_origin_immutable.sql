-- Preserve financial row identity, including when an OWNER has authority in both
-- wallets. RLS must still authorize the original row and the resulting row.
-- An ordinary permitted edit/upsert may update amount, category, note, dates.
-- No existing row is rewritten and no owner is inferred during migration.
CREATE FUNCTION private.enforce_shared_transaction_origin()
RETURNS trigger
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = ''
AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.operation_id IS DISTINCT FROM OLD.operation_id
        OR NEW.wallet_id IS DISTINCT FROM OLD.wallet_id
        OR NEW.created_by IS DISTINCT FROM OLD.created_by
    THEN
        RAISE EXCEPTION USING
            ERRCODE = '42501',
            MESSAGE = 'Shared transaction identity is immutable';
    END IF;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION private.enforce_shared_transaction_origin() FROM PUBLIC, anon, authenticated;
CREATE TRIGGER enforce_shared_transaction_origin
    BEFORE UPDATE ON public.shared_transactions
    FOR EACH ROW
    EXECUTE FUNCTION private.enforce_shared_transaction_origin();
