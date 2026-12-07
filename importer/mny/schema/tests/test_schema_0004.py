"""Schema tests for schema/0004_loans.sql (applied on top of 0001 to 0003).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0004.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / "0001_staging.sql", HERE / "0002_classifications_loyalty.sql", HERE / "0003_investments.sql",
           HERE / "0004_loans.sql"]


def connect():
    db = sqlite3.connect(":memory:")
    db.execute("PRAGMA foreign_keys = ON")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    db.execute("INSERT INTO account (id, name, kind, opened_on) VALUES (1, 'CANARY Loan', 'loan', '2020-01-01')")
    db.execute("INSERT INTO account (id, name, kind, opened_on) VALUES (2, 'CANARY Bank', 'bank', '2020-01-01')")
    return db


def rejects(db, sql):
    try:
        db.execute(sql)
    except sqlite3.IntegrityError:
        return True
    return False


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 4


def test_loan_terms():
    db = connect()
    db.execute("INSERT INTO loan VALUES (1, 5900000, 676481, 0, 336, NULL)")
    assert rejects(db, "INSERT INTO loan VALUES (1, 1, 1, 1, 1, NULL)"), "one row per account"
    assert rejects(db, "INSERT INTO loan VALUES (2, -1, 1, 1, 1, NULL)"), "negative rate"
    assert rejects(db, "INSERT INTO loan VALUES (99, 1, 1, 1, 1, NULL)"), "unknown account"


def test_price_source():
    db = connect()
    db.execute("INSERT INTO security (id, name) VALUES (1, 'CANARY Bond')")
    db.execute("INSERT INTO security_price (security_id, as_of, price_micros) VALUES (1, '2020-01-01', 1000000)")
    assert db.execute("SELECT source FROM security_price").fetchone()[0] == "list"
    db.execute("INSERT INTO security_price (security_id, as_of, price_micros, source)"
               " VALUES (1, '2020-01-02', 1000000, 'transaction')")
    assert rejects(db, "INSERT INTO security_price (security_id, as_of, price_micros, source)"
                       " VALUES (1, '2020-01-03', 1, 'guess')")


def test_schedule_without_account():
    db = connect()
    db.execute("INSERT INTO schedule (id, account_id, amount_cents, frequency, start_on, next_due_on)"
               " VALUES (1, NULL, -2200, 'monthly', '2020-01-01', '2020-02-01')")
    db.execute("INSERT INTO schedule_split (schedule_id, split_no, amount_cents) VALUES (1, 0, -2200)")
    assert db.execute("SELECT COUNT(*) FROM v_chk_schedule_totals").fetchone()[0] == 0


TESTS = [test_version, test_loan_terms, test_price_source, test_schedule_without_account]

if __name__ == "__main__":
    failed = 0
    for t in TESTS:
        try:
            t()
            print("PASS", t.__name__)
        except Exception as e:  # noqa: BLE001 - test runner
            failed += 1
            print("FAIL", t.__name__, type(e).__name__)
    print(f"{len(TESTS) - failed}/{len(TESTS)}")
    sys.exit(1 if failed else 0)
