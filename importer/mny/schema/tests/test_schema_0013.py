"""Schema tests for schema/0013_schedule_line_transfer.sql (applied on top of 0001 to 0012).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0013.py

All data here is synthetic.
"""
from __future__ import annotations

import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / n for n in ("0001_staging.sql", "0002_classifications_loyalty.sql", "0003_investments.sql",
                              "0004_loans.sql", "0005_budgets.sql", "0006_institutions.sql",
                              "0007_payees_classifications.sql", "0008_source_identity.sql",
                              "0009_bill_links.sql", "0010_holding_values.sql", "0011_card_payment.sql",
                              "0012_category_grouping.sql", "0013_schedule_line_transfer.sql")]

BANK, LOAN, SAVINGS = 1, 2, 3


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    for id, kind in ((BANK, "bank"), (LOAN, "loan"), (SAVINGS, "bank")):
        db.execute("INSERT INTO account (id, name, kind, opened_on) VALUES (?, ?, ?, '2026-01-01')",
                   (id, f"CANARY-account-{id}", kind))
    db.execute("INSERT INTO loan (account_id) VALUES (?)", (LOAN,))
    return db


def schedule(db, *line_accounts, account: int | None = BANK, method="fixed"):
    """Schedule 1, with a line of -100 for each transfer account (None: not a transfer)."""
    db.execute("INSERT INTO schedule (id, account_id, amount_cents, frequency, start_on, next_due_on, amount_method)"
               " VALUES (1, ?, ?, 'monthly', '2026-01-31', '2026-02-28', ?)",
               (account, -100 * len(line_accounts), method))
    for no, to in enumerate(line_accounts):
        db.execute("INSERT INTO schedule_split (schedule_id, split_no, amount_cents, transfer_account_id)"
                   " VALUES (1, ?, -100, ?)", (no, to))
    return db


def problems(db):
    return db.execute("SELECT schedule_id FROM v_chk_schedule_line_transfers").fetchall()


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 13


def test_a_line_is_not_a_transfer_unless_it_names_an_account():
    db = schedule(connect())
    db.execute("INSERT INTO schedule_split (schedule_id, split_no, amount_cents) VALUES (1, 0, 0)")
    assert db.execute("SELECT transfer_account_id FROM schedule_split").fetchone() == (None,)


def test_a_loan_payment_names_its_loan_on_the_principal_line():
    assert problems(schedule(connect(), LOAN, None, method="loan")) == []


def test_a_loan_payment_from_no_account_is_allowed():
    assert problems(schedule(connect(), LOAN, None, account=None, method="loan")) == []


def test_a_transfer_line_to_another_account_is_allowed_on_any_schedule():
    assert problems(schedule(connect(), None, SAVINGS)) == []


def test_a_line_to_the_schedules_own_account_is_found():
    assert problems(schedule(connect(), None, BANK)) == [(1,)]


def test_a_loan_payment_without_a_line_to_a_loan_is_found():
    assert problems(schedule(connect(), None, None, method="loan")) == [(1,)]
    assert problems(schedule(connect(), SAVINGS, None, method="loan")) == [(1,)]


def test_an_unknown_account_is_rejected():
    try:
        schedule(connect(), 999)
    except sqlite3.IntegrityError:
        return
    assert False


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
