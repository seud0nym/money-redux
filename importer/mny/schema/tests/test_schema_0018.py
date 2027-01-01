"""Schema tests for schema/0018_source_file_id.sql (applied on top of 0001 to 0017).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0018.py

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
                              "0016_full_account_numbers.sql", "0017_category_flags.sql",
                              "0018_source_file_id.sql")]


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 18


def test_source_file_id_is_a_meta_key():
    db = connect()
    db.execute("INSERT INTO meta (key, value) VALUES ('source_file_id', ?)", ("ab" * 32,))
    assert db.execute("SELECT value FROM meta WHERE key = 'source_file_id'").fetchone() == ("ab" * 32,)


if __name__ == "__main__":
    tests = [v for k, v in sorted(globals().items()) if k.startswith("test_")]
    failed = 0
    for t in tests:
        try:
            t()
        except AssertionError as e:
            failed += 1
            print("FAIL", t.__name__, e)
    print(f"{len(tests) - failed}/{len(tests)}")
    sys.exit(1 if failed else 0)
