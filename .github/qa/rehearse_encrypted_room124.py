"""Native SQLCipher 4.22.0 synthetic proof only, no Android/Room or production DB access.

Build the pinned official CLI first; only repository schema JSON and generated temp DBs
are read. No database/path/key input accepted. Random fixture keys sent over stdin,
never printed or written to files. No real migration, uploads, or dependency changes.
"""
import argparse
from hashlib import sha256
import json
import os
from pathlib import Path
import secrets
import shutil
import sqlite3
import subprocess
import struct
from zipfile import ZipFile
import tempfile

SCHEMA_SHA = '52928fdfdccfbe943859fa3f5cf3064b5be87f3316a0e67ae2fce876f4ede744'
AAR_SHA = 'a3e7a7b853436fb00114b27e3e61724b1fe8dc67a03cdc24f62047d235839615'
TABLES = ('wallets', 'transactions', 'bill_splits', 'subscriptions', 'debts', 'debt_payments', 'sync_outbox')
MARKER = b'NP124-SYNTHETIC-ONLY-MARKER-71bc'


def digest(path):
    return sha256(path.read_bytes()).hexdigest()


def sql_literal(value):
    return "'" + str(value).replace("'", "''") + "'"


def raw_key(key):
    return '"x\'' + key + '\'"'


def run(cli, database, statements, key=None, expect_failure=False):
    prefix = f'PRAGMA key = {raw_key(key)};\n' if key else ''
    result = subprocess.run([str(cli), '-batch', '-bail', str(database)],
                            input=prefix + statements, capture_output=True, text=True, timeout=30)
    if expect_failure:
        if result.returncode == 0:
            raise AssertionError('expected native SQLCipher operation to fail')
        return result.stderr
    if result.returncode != 0:
        raise AssertionError('native SQLCipher operation failed (raw diagnostic withheld)')
    output = result.stdout.strip()
    if key:
        # SQLCipher 4.22.0 PRAGMA key emits one acknowledgement before query output.
        if output == "ok":
            return ""
        if not output.startswith("ok\n"):
            raise AssertionError("missing native key acknowledgement")
        return output.removeprefix("ok\n")
    return output


def seed(path, schema):
    if path.exists():
        raise AssertionError('fixture must be new')
    with sqlite3.connect(path) as db:
        db.execute('PRAGMA foreign_keys=ON')
        for entity in schema['entities']:
            table = entity['tableName']
            db.execute(entity['createSql'].replace('${TABLE_NAME}', table))
            for index in entity['indices']:
                db.execute(index['createSql'].replace('${TABLE_NAME}', table))
        for sql in schema['setupQueries']:
            db.execute(sql)
        db.execute('PRAGMA user_version=12')
        db.execute("INSERT INTO wallets(id,name,initial_balance_cents,icon_key,color_key,is_active,created_at) VALUES(1,'NP124 synthetic wallet',100000,'cash','blue',1,1)")
        db.execute("INSERT INTO wallets(id,name,initial_balance_cents,icon_key,color_key,is_active,created_at,currency_code,is_shared,remote_id) VALUES(2,'NP124 synthetic shared',50000,'cash','blue',1,1,'VND',1,'fixture-wallet')")
        rows = [
            (1, 15000, 'EXPENSE', 1, 'LOCAL_ONLY', None, None),
            (2, 30000, 'INCOME', 1, 'LOCAL_ONLY', None, None),
            (3, 8000, 'EXPENSE', 2, 'PENDING', 'op1', None),
            (4, 9000, 'EXPENSE', 2, 'FAILED', 'op2', None),
            (5, 1000, 'INCOME', 2, 'SYNCED', 'op3', None),
            (6, 1234, 'EXPENSE', 2, 'PENDING', 'op4', 7),
        ]
        db.executemany("INSERT INTO transactions(id,amount_cents,type,wallet_id,sync_status,operation_id,deleted_at_epoch_ms,category,note,occurred_at,created_at) VALUES(?,?,?,?,?,?,?,'FOOD',?,1,1)",
                       [(*row, MARKER.decode()) for row in rows])
        db.execute("INSERT INTO bill_splits(id,transaction_id,debtor_name,amount_cents,is_paid,memo_code,created_at) VALUES(1,1,'fixture debtor',5000,0,'fixture memo',1)")
        db.execute("INSERT INTO subscriptions(id,name,amount_cents,category,next_due_date,repeat_months,remind_days_before,note,is_active,created_at) VALUES(1,'fixture sub',2000,'FOOD',5,1,1,'fixture',1,1)")
        db.execute("INSERT INTO debts(id,person_name,type,original_amount_cents,wallet_id,created_at,note,is_settled) VALUES(1,'fixture person','LEND',40000,1,1,'fixture',0)")
        db.execute("INSERT INTO debt_payments(id,debt_id,amount_cents,wallet_id,paid_at,note,transaction_id) VALUES(1,1,30000,1,1,'fixture',2)")
        db.executemany("INSERT INTO sync_outbox(operation_id,entity_type,entity_id,wallet_remote_id,action,payload_json,status,retry_count,created_at_epoch_ms,updated_at_epoch_ms) VALUES(?,'TRANSACTION',?,'fixture-wallet','UPSERT','{}',?,?,1,2)",
                       [('op1','3','PENDING',0),('op2','4','FAILED',3),('op3','5','SYNCED',0),('op4','6','PENDING',1)])
        assert db.execute('PRAGMA integrity_check').fetchall() == [('ok',)]
        assert db.execute('PRAGMA foreign_key_check').fetchall() == []
    # Context manager commits but does not close sqlite3 connection automatically.
    db.close()


def snapshot(cli, path, key=None):
    queries = ['PRAGMA user_version;', 'PRAGMA integrity_check;', 'PRAGMA foreign_key_check;',
               'SELECT type,name,tbl_name,sql FROM sqlite_master WHERE name NOT LIKE \'sqlite_%\' ORDER BY type,name;']
    for table in (*TABLES, 'room_master_table', 'sqlite_sequence'):
        queries.append(f'SELECT * FROM {table} ORDER BY rowid;')
    queries.append("SELECT w.id,w.initial_balance_cents+coalesce(sum(CASE WHEN t.type='INCOME' THEN t.amount_cents ELSE -t.amount_cents END),0) FROM wallets w LEFT JOIN transactions t ON t.wallet_id=w.id AND t.deleted_at_epoch_ms IS NULL GROUP BY w.id ORDER BY w.id;")
    queries.append('SELECT status,count(*),sum(retry_count) FROM sync_outbox GROUP BY status ORDER BY status;')
    # Compare full actual outputs in memory, never return sensitive fixture rows to terminal.
    return run(cli, path, '\n'.join(queries), key)


def export(cli, source, destination, key, page_limit=None):
    if destination.exists():
        raise AssertionError('stage must be new')
    sql = f'ATTACH DATABASE {sql_literal(destination)} AS encrypted KEY {raw_key(key)};\n'
    if page_limit:
        sql += f'PRAGMA encrypted.max_page_count={page_limit};\n'
    sql += "SELECT sqlcipher_export('encrypted');\nPRAGMA encrypted.user_version=12;\nDETACH DATABASE encrypted;"
    return run(cli, source, sql, expect_failure=page_limit is not None)


def interrupted_write(cli, source, destination, key):
    # Deterministic staged partial conversion: commit only a temporary table, then
    # start a real uncommitted encrypted write and terminate before publication.
    proc = subprocess.Popen([str(cli), '-batch', '-bail', str(source)], stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, bufsize=1)
    try:
        proc.stdin.write(f'ATTACH DATABASE {sql_literal(destination)} AS encrypted KEY {raw_key(key)};\n'
                         'CREATE TABLE encrypted.partial_fixture(value TEXT);\nBEGIN;\n'
                         "INSERT INTO encrypted.partial_fixture VALUES('uncommitted');\nSELECT 'stage_ready';\n")
        proc.stdin.flush()
        # select timeout prevents hanging if CLI fails before marker.
        import select
        if not select.select([proc.stdout], [], [], 10)[0] or proc.stdout.readline().strip() != 'stage_ready':
            raise AssertionError('interrupted-stage marker missing')
        if proc.poll() is not None:
            raise AssertionError('native process not alive at interruption')
        proc.kill()
        proc.wait(timeout=5)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=5)
        proc.stdin.close()
        proc.stdout.close()


def inspect_aar(path):
    if digest(path) != AAR_SHA:
        raise AssertionError('unexpected published AAR digest')
    abis = {'arm64-v8a', 'armeabi-v7a', 'x86', 'x86_64'}
    results = {}
    with ZipFile(path) as aar:
        libraries = [name for name in aar.namelist() if name.endswith('.so')]
        if set(libraries) != {f'jni/{abi}/libsqlcipher.so' for abi in abis} or len(libraries) != len(abis):
            raise AssertionError('unexpected native library matrix')
        for name in libraries:
            blob = aar.read(name)
            if blob[:4] != b'\x7fELF' or blob[4] not in (1, 2) or blob[5] not in (1, 2):
                raise AssertionError('invalid ELF header')
            order = '<' if blob[5] == 1 else '>'
            if blob[4] == 2:
                offset = struct.unpack_from(order + 'Q', blob, 32)[0]
                size, count = struct.unpack_from(order + 'HH', blob, 54)
                fmt = order + 'IIQQQQQQ'
            else:
                offset = struct.unpack_from(order + 'I', blob, 28)[0]
                size, count = struct.unpack_from(order + 'HH', blob, 42)
                fmt = order + 'IIIIIIII'
            aligns = []
            for index in range(count):
                header = struct.unpack_from(fmt, blob, offset + index * size)
                if header[0] != 1:
                    continue
                file_start, virtual_start = (header[2], header[3]) if blob[4] == 2 else (header[1], header[2])
                align = header[-1]
                if align < 16384 or (virtual_start - file_start) % 16384 != 0:
                    raise AssertionError('16 KiB ELF load segment alignment failed')
                aligns.append(align)
            if not aligns:
                raise AssertionError('ELF had no load segment')
            results[name.split('/')[1]] = {'load_segments': len(aligns), 'minimum_alignment': min(aligns),
                                          'sha256': sha256(blob).hexdigest()}
    return {'aar_sha256': AAR_SHA, 'aar_bytes': path.stat().st_size, 'elf_load_segments': results,
            'apk_aab_packaging_android_runtime': 'NOT_RUN'}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sqlcipher-cli', type=Path, required=True, help='Pinned official native 4.22.0 CLI binary only')
    parser.add_argument('--android-aar', type=Path, help='Optional exact published 4.22.0 AAR, ELF inspection only')
    args = parser.parse_args()
    cli = args.sqlcipher_cli.resolve(strict=True)
    schema_path = Path(__file__).resolve().parents[2] / 'app/schemas/com.notepay.data.local.NotePayDatabase/12.json'
    if digest(schema_path) != SCHEMA_SHA:
        raise SystemExit('pinned synthetic schema mismatch; do not use arbitrary database')
    schema = json.loads(schema_path.read_text())['database']
    assert set(e['tableName'] for e in schema['entities']) == set(TABLES)
    version = run(cli, ':memory:', 'PRAGMA cipher_version;')
    if version != '4.22.0 community':
        raise SystemExit('require pinned SQLCipher Community 4.22.0')
    # Process-private scratch; no existing DB path accepted.
    os.umask(0o077)
    controls = []
    with tempfile.TemporaryDirectory(prefix='notepay124-synthetic-') as scratch:
        root = Path(scratch)
        source, encrypted = root / 'fixture-plain.db', root / 'fixture-encrypted.db'
        key, wrong, next_key = (secrets.token_hex(32) for _ in range(3))
        seed(source, schema)
        plain_hash = digest(source)
        initial = snapshot(cli, source)
        assert initial.startswith('12\nok\n') and '527f4c2e7698b6dff23106a99e85ddb6' in initial
        assert MARKER in source.read_bytes()
        export(cli, source, encrypted, key)
        assert plain_hash == digest(source)
        assert not encrypted.read_bytes().startswith(b'SQLite format 3\x00') and MARKER not in encrypted.read_bytes()
        assert snapshot(cli, encrypted, key) == initial
        assert run(cli, encrypted, 'PRAGMA cipher_integrity_check;', key) == ''
        assert run(cli, encrypted, 'PRAGMA integrity_check;', key) == 'ok'
        assert run(cli, encrypted, 'PRAGMA foreign_key_check;', key) == ''
        controls.append('native_export_reopen_full_rows_schema_relations_outbox')
        encrypted_hash = digest(encrypted)
        run(cli, encrypted, 'SELECT count(*) FROM transactions;', wrong, expect_failure=True)
        run(cli, encrypted, 'SELECT count(*) FROM transactions;', expect_failure=True)
        assert digest(encrypted) == encrypted_hash and snapshot(cli, encrypted, key) == initial
        controls.append('wrong_or_missing_key_fails_no_data_mutation')
        low_disk = root / 'fixture-page-budget.db'
        failure = export(cli, source, low_disk, key, page_limit=2)
        assert 'database or disk is full' in failure.lower() and digest(source) == plain_hash
        assert snapshot(cli, source) == initial
        controls.append('native_max_page_count_sqlite_full_source_preserved')
        interrupted = root / 'fixture-interrupted.db'
        interrupted_write(cli, source, interrupted, key)
        assert digest(source) == plain_hash and snapshot(cli, source) == initial
        assert run(cli, interrupted, 'SELECT count(*) FROM partial_fixture;', key) == '0'
        run(cli, interrupted, 'SELECT count(*) FROM transactions;', key, expect_failure=True)
        controls.append('killed_native_partial_stage_uncommitted_write_rollback')
        recovered = root / 'restore-copy.db'
        shutil.copyfile(encrypted, recovered)
        assert digest(recovered) == encrypted_hash
        run(cli, recovered, 'SELECT count(*) FROM transactions;', wrong, expect_failure=True)
        assert snapshot(cli, recovered, key) == initial
        controls.append('ciphertext_copy_recovery_requires_key')
        run(cli, recovered, f'PRAGMA rekey = {raw_key(next_key)};', key)
        run(cli, recovered, 'SELECT count(*) FROM transactions;', key, expect_failure=True)
        assert snapshot(cli, recovered, next_key) == initial
        assert digest(encrypted) == encrypted_hash and digest(source) == plain_hash
        controls.append('native_rotation_copy_old_key_rejected_new_key_valid')
        result = {'mode': 'NATIVE_SQLCIPHER_SYNTHETIC_ONLY', 'cipher_version': version,
                  'schema_sha256': SCHEMA_SHA, 'source_unchanged': True, 'controls': controls,
                  'sizes_fixture_bytes': {'plain': source.stat().st_size, 'encrypted': encrypted.stat().st_size},
                  'android_room_keystore_16k_performance': 'NOT_RUN'}
    if args.android_aar:
        result['android_aar_static'] = inspect_aar(args.android_aar)
    print(json.dumps(result, indent=2))


if __name__ == '__main__':
    main()
