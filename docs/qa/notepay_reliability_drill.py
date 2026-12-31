"""Offline, synthetic-only rehearsal of #125 incident decisions.

No arguments, no access to existing databases/devices, no app network or telemetry.
The exported schema establishes table names/constraints only. This is not an
Android Room, WorkManager, provider, migration-path, or crash acceptance test.
"""
from contextlib import closing
import json
import sqlite3
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCHEMA = ROOT / "app/schemas/com.notepay.data.local.NotePayDatabase/12.json"
NOW_MS = 1_000_000
RETRY_LIMIT = 5  # Snapshot of SyncOutboxProcessor.DEFAULT_MAX_RETRIES on main 3b9bea5.


def initialize(connection):
    connection.execute("PRAGMA foreign_keys=ON")
    schema = json.loads(SCHEMA.read_text(encoding="utf-8"))["database"]
    for entity in schema["entities"]:
        table = entity["tableName"]
        for entry in [entity, *entity["indices"]]:
            connection.execute(entry["createSql"].replace("${TABLE_NAME}", table))
    connection.execute("PRAGMA user_version=12")
    connection.commit()


def insert_operation(connection, operation_id, status, retries, created):
    connection.execute(
        """INSERT INTO sync_outbox
           (operation_id, entity_type, entity_id, wallet_remote_id, action, payload_json,
            status, retry_count, created_at_epoch_ms, updated_at_epoch_ms)
           VALUES (?, 'TRANSACTION', 'fixture', 'fixture', 'UPSERT', '{}', ?, ?, ?, ?)""",
        (operation_id, status, retries, created, created),
    )


def queue_state(connection, now_ms):
    # Do not export payload_json, last_error, wallet_remote_id, or operation IDs.
    pending, failed, exhausted, oldest, future = connection.execute(
        """SELECT
           COUNT(CASE WHEN status = 'PENDING' THEN 1 END),
           COUNT(CASE WHEN status = 'FAILED' THEN 1 END),
           COUNT(CASE WHEN retry_count >= ? THEN 1 END),
           MIN(created_at_epoch_ms),
           COUNT(CASE WHEN created_at_epoch_ms > ? THEN 1 END)
           FROM sync_outbox WHERE status IN ('PENDING','FAILED')""",
        (RETRY_LIMIT, now_ms),
    ).fetchone()
    return {
        "pending": pending,
        "failed": failed,
        "exhausted": exhausted,
        "oldest_ms": None if oldest is None or future else now_ms - oldest,
        "clock_invalid": future > 0,
    }


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def stuck_sync():
    with closing(sqlite3.connect(":memory:")) as connection:
        initialize(connection)
        require(queue_state(connection, NOW_MS)["oldest_ms"] is None, "empty age must be unavailable")
        insert_operation(connection, "fixture-pending", "PENDING", 0, NOW_MS - 60_000)
        insert_operation(connection, "fixture-exhausted", "FAILED", RETRY_LIMIT, NOW_MS - 600_000)
        insert_operation(connection, "fixture-synced", "SYNCED", 0, NOW_MS - 900_000)
        state = queue_state(connection, NOW_MS)
        require(
            state == {
                "pending": 1, "failed": 1, "exhausted": 1,
                "oldest_ms": 600_000, "clock_invalid": False,
            },
            "retry-exhausted data still counts; synced data does not",
        )
        # Fault drill: a clock jump must not accidentally produce a reassuring age.
        require(queue_state(connection, NOW_MS - 1_000_000)["clock_invalid"], "clock jump missed")
        require(queue_state(connection, NOW_MS - 1_000_000)["oldest_ms"] is None, "invalid age shown")
        # No row mutations for diagnosis; the held operation remains available for app recovery.
        require(connection.execute("SELECT count(*) FROM sync_outbox").fetchone()[0] == 3, "data lost")
        print("PASS stuck sync: exhausted retained, 2 outstanding, oldest=600000ms; empty/clock invalid unavailable")


def migration_abort():
    with closing(sqlite3.connect(":memory:")) as connection:
        initialize(connection)
        insert_operation(connection, "fixture-pending", "PENDING", 1, NOW_MS - 1000)
        connection.commit()
        before = connection.execute("SELECT * FROM sync_outbox").fetchall()
        try:
            with connection:
                connection.execute("BEGIN")
                connection.execute("CREATE TABLE drill_uncommitted_schema (id INTEGER)")
                connection.execute("PRAGMA user_version=13")
                insert_operation(connection, "fixture-pending", "FAILED", 5, NOW_MS)
        except sqlite3.IntegrityError:
            pass
        else:
            raise AssertionError("fault did not abort")
        require(connection.execute("PRAGMA user_version").fetchone()[0] == 12, "version changed")
        require(connection.execute("SELECT * FROM sync_outbox").fetchall() == before, "outbox changed")
        require(
            connection.execute(
                "SELECT count(*) FROM sqlite_master WHERE name='drill_uncommitted_schema'"
            ).fetchone()[0] == 0,
            "partial schema change remained",
        )
        require(not connection.execute("PRAGMA foreign_key_check").fetchall(), "foreign key error")
        require(connection.execute("PRAGMA integrity_check").fetchone()[0] == "ok", "database invalid")
        print("PASS migration abort: injected duplicate-key failure rolls back schema, version and pending row")


def post_commit_exit():
    # Only the new temporary fixture is opened by the child, never a user's app database.
    with tempfile.TemporaryDirectory(prefix="notepay-reliability-fixture-") as tmp:
        path = Path(tmp) / "fixture.db"
        with closing(sqlite3.connect(path)) as connection:
            initialize(connection)
        child = subprocess.run(
            [sys.executable, "-c", """
import os, sqlite3, sys
db = sqlite3.connect(sys.argv[1])
db.execute("PRAGMA journal_mode=WAL")
db.execute("INSERT INTO sync_outbox (operation_id,entity_type,entity_id,wallet_remote_id,action,payload_json,status,retry_count,created_at_epoch_ms,updated_at_epoch_ms) VALUES ('fixture-crash','TRANSACTION','fixture','fixture','UPSERT','{}','PENDING',0,1,1)")
db.commit()
os._exit(23)
""", str(path)],
            check=False,
        )
        require(child.returncode == 23, "fixture did not exit at expected boundary")
        with closing(sqlite3.connect(path)) as connection:
            require(queue_state(connection, NOW_MS)["pending"] == 1, "committed operation lost")
            require(connection.execute("PRAGMA integrity_check").fetchone()[0] == "ok", "database invalid")
            require(not connection.execute("PRAGMA foreign_key_check").fetchall(), "foreign key error")
        print("PASS abrupt fixture exit: single committed pending operation survives reopen")


if __name__ == "__main__":
    require(len(sys.argv) == 1, "no external paths or arguments are accepted")
    stuck_sync()
    migration_abort()
    post_commit_exit()
    print(f"3/3 synthetic SQLite incident drills passed; SQLite {sqlite3.sqlite_version}; Android acceptance NOT RUN")
