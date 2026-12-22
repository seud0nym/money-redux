"""Schema tests for schema/0011_card_payment.sql (applied on top of 0001 to 0010).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0011.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / n for n in ("0001_staging.sql", "0002_classifications_loyalty.sql", "0003_investments.sql",
                              "0004_loans.sql", "0005_budgets.sql", "0006_institutions.sql",
                              "0007_payees_classifications.sql", "0008_source_identity.sql",
                              "0009_bill_links.sql", "0010_holding_values.sql", "0011_card_payment.sql")]


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


def add(db, kind="credit_card", **extra):
    cols = {"id": 1, "name": "CANARY-account", "kind": kind, "opened_on": "2026-01-01", "opening_balance_cents": 0,
            **extra}
    db.execute(f"INSERT INTO account ({', '.join(cols)}) VALUES ({', '.join('?' * len(cols))})", list(cols.values()))
    return db


def rejected(**extra):
    try:
        add(connect(), **extra)
    except sqlite3.IntegrityError:
        return True
    return False


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 11


def test_columns_default_to_null():
    db = add(connect())
    assert db.execute("SELECT is_paid_in_full, statement_day, last_statement_on, src_cpm FROM account").fetchone() == (
        None, None, None, None)


def test_card_values_are_accepted():
    for paid in (0, 1):
        add(connect(), is_paid_in_full=paid, src_cpm=paid)
    for day, on in ((1, "2026-03-01"), (31, "2026-02-28"), (-1, "2026-11-30")):
        add(connect(), is_paid_in_full=1, statement_day=day, last_statement_on=on, src_cpm=1)


def test_bad_values_are_rejected():
    assert rejected(is_paid_in_full=2)
    for day in (0, 32, -2):
        assert rejected(statement_day=day), day
    for on in ("2026-02-30", "2026-1-5", "not-a-date"):
        assert rejected(last_statement_on=on), on


def test_only_a_credit_card_has_them():
    for kind in ("bank", "cash", "liability", "loan"):
        assert rejected(kind=kind, is_paid_in_full=0), kind
        assert rejected(kind=kind, statement_day=15), kind
        assert rejected(kind=kind, last_statement_on="2026-03-15"), kind
        add(connect(), kind=kind, src_cpm=-1)


def test_check_view_wants_a_day_and_its_date_together():
    view = "SELECT account_id FROM v_chk_card_statement_day"
    assert add(connect()).execute(view).fetchall() == []
    assert add(connect(), statement_day=15, last_statement_on="2026-03-15").execute(view).fetchall() == []
    assert add(connect(), statement_day=15).execute(view).fetchall() == [(1,)]
    assert add(connect(), last_statement_on="2026-03-15").execute(view).fetchall() == [(1,)]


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
