"""Schema tests for schema/0015_account_numbers.sql (applied on top of 0001 to 0014).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0015.py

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
                              "0014_auto_enter_days.sql", "0015_account_numbers.sql")]


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


def account(db, state, last4):
    db.execute("INSERT INTO account (id, name, kind, opened_on, src_type, account_number_state, account_number_last4)"
               " VALUES (1, 'CANARY-account', 'bank', '2026-01-31', 0, ?, ?)", (state, last4))
    return db


def rejected(state, last4):
    try:
        account(connect(), state, last4)
    except sqlite3.IntegrityError:
        return True
    return False


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 15


def test_no_number_unless_given():
    db = connect()
    db.execute("INSERT INTO account (id, name, kind, opened_on, src_type)"
               " VALUES (1, 'CANARY-account', 'bank', '2026-01-31', 0)")
    assert db.execute("SELECT account_number_state, account_number_last4 FROM account").fetchone() == ("none", None)


def test_each_state():
    for state, last4 in (("none", None), ("locked", None), ("decoded", "7"), ("decoded", "0042")):
        db = account(connect(), state, last4)
        assert db.execute("SELECT account_number_state, account_number_last4 FROM account").fetchone() == (state, last4)


def test_only_a_decoded_number_has_an_end():
    assert rejected("decoded", None)
    assert rejected("none", "0042")
    assert rejected("locked", "0042")


def test_a_longer_or_empty_end_and_other_states_are_rejected():
    assert rejected("decoded", "00042")
    assert rejected("decoded", "")
    assert rejected("CANARY", None)
    assert rejected(None, None)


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
