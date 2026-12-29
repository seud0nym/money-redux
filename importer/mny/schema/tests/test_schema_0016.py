"""Schema tests for schema/0016_full_account_numbers.sql (applied on top of 0001 to 0015).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0016.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / n for n in ("0001_staging.sql", "0002_classifications_loyalty.sql", "0003_investments.sql",
                              "0004_loans.sql", "0005_budgets.sql", "0006_institutions.sql",
                              "0007_payees_classifications.sql", "0008_source_identity.sql",
                              "0009_bill_links.sql", "0010_holding_values.sql", "0011_card_payment.sql",
                              "0012_category_grouping.sql", "0013_schedule_line_transfer.sql",
                              "0014_auto_enter_days.sql", "0015_account_numbers.sql",
                              "0016_full_account_numbers.sql")]


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


def account(db, state, last4, full):
    db.execute("INSERT INTO account (id, name, kind, opened_on, src_type, account_number_state, account_number_last4,"
               " account_number_full) VALUES (1, 'CANARY-account', 'bank', '2026-01-31', 0, ?, ?, ?)",
               (state, last4, full))
    return db


def rejected(state, last4, full):
    try:
        account(connect(), state, last4, full)
    except sqlite3.IntegrityError:
        return True
    return False


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 16


def test_only_a_decoded_number_may_have_the_whole_one():
    for full in (None, "00-0042", "0" * 40):
        db = account(connect(), "decoded", "0042", full)
        assert db.execute("SELECT account_number_full FROM account").fetchone() == (full,)
    assert rejected("none", None, "00-0042")
    assert rejected("locked", None, "00-0042")


def test_an_empty_or_too_long_number_is_rejected():
    assert rejected("decoded", "0042", "")
    assert rejected("decoded", "0042", "0" * 41)


if __name__ == "__main__":
    tests = [v for k, v in sorted(globals().items()) if k.startswith("test_") and callable(v)]
    failed = 0
    for t in tests:
        try:
            t()
        except AssertionError as e:
            failed += 1
            print("FAIL", t.__name__, type(e).__name__)
    print(f"{len(tests) - failed}/{len(tests)}")
    sys.exit(1 if failed else 0)
