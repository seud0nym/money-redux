"""Schema tests for schema/0017_category_flags.sql (applied on top of 0001 to 0016).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0017.py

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
                              "0016_full_account_numbers.sql", "0017_category_flags.sql")]


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


def add(db, **extra):
    cols = {"id": 1, "name": "CANARY-category", "kind": "expense", **extra}
    db.execute(f"INSERT INTO category ({', '.join(cols)}) VALUES ({', '.join('?' * len(cols))})", list(cols.values()))
    return db


def rejected(**extra):
    try:
        add(connect(), **extra)
    except sqlite3.IntegrityError:
        return True
    return False


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 17


def test_a_category_has_no_flags_or_type_unless_given():
    row = add(connect()).execute("SELECT is_tax_related, is_hidden, expense_type, src_ltype FROM category").fetchone()
    assert row == (0, 0, None, None)


def test_flags_are_0_or_1():
    for column in ("is_tax_related", "is_hidden"):
        assert add(connect(), **{column: 1}).execute(f"SELECT {column} FROM category").fetchone() == (1,)
        assert rejected(**{column: 2})
        assert rejected(**{column: None})


def test_an_expense_is_necessary_discretionary_or_neither():
    for value in ("necessary", "discretionary", None):
        db = add(connect(), expense_type=value)
        assert db.execute("SELECT expense_type FROM category").fetchone() == (value,)
    assert rejected(expense_type="other")
    assert rejected(expense_type="")


def test_income_has_no_expense_type():
    assert not rejected(kind="income")
    assert rejected(kind="income", expense_type="necessary")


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
