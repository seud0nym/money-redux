"""Schema tests for schema/0009_bill_links.sql (applied on top of 0001 to 0008).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0009.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / n for n in ("0001_staging.sql", "0002_classifications_loyalty.sql", "0003_investments.sql",
                              "0004_loans.sql", "0005_budgets.sql", "0006_institutions.sql",
                              "0007_payees_classifications.sql", "0008_source_identity.sql",
                              "0009_bill_links.sql")]


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    db.execute("INSERT INTO account (id, name, kind, opened_on) VALUES (1, 'CANARY-account', 'bank', '2026-01-01')")
    return db


def add_schedule(db, sid=1, **extra):
    cols = {"id": sid, "account_id": 1, "amount_cents": -1200, "frequency": "monthly",
            "start_on": "2026-01-31", "next_due_on": "2026-02-28", **extra}
    db.execute(f"INSERT INTO schedule ({', '.join(cols)}) VALUES ({', '.join('?' * len(cols))})", list(cols.values()))


def add_txn(db, tid=100, **extra):
    cols = {"id": tid, "account_id": 1, "posted_on": "2026-02-28", "amount_cents": -1200, **extra}
    db.execute(f"INSERT INTO txn ({', '.join(cols)}) VALUES ({', '.join('?' * len(cols))})", list(cols.values()))


def rejected(fn):
    try:
        fn()
    except sqlite3.IntegrityError:
        return True
    return False


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 9


def test_txn_links_to_a_schedule_with_its_occurrence_and_source_iinst():
    db = connect()
    add_schedule(db)
    add_txn(db, schedule_id=1, schedule_occurrence_on="2026-02-28", src_bill_iinst=1)
    assert db.execute("SELECT schedule_id, schedule_occurrence_on, src_bill_iinst FROM txn").fetchone() == (
        1, "2026-02-28", 1)


def test_txn_schedule_defaults_to_null():
    db = connect()
    add_txn(db)
    assert db.execute("SELECT schedule_id, schedule_occurrence_on, src_bill_iinst FROM txn").fetchone() == (
        None, None, None)


def test_unknown_schedule_id_is_rejected():
    db = connect()
    assert rejected(lambda: add_txn(db, schedule_id=999))


def test_deleting_a_schedule_clears_the_link():
    db = connect()
    add_schedule(db)
    add_txn(db, schedule_id=1, schedule_occurrence_on="2026-02-28")
    db.execute("DELETE FROM schedule WHERE id = 1")
    assert db.execute("SELECT schedule_id FROM txn").fetchone() == (None,)


def test_bad_occurrence_date_is_rejected():
    for bad in ("2026-02-30", "2026-1-5"):
        db = connect()
        add_schedule(db)
        assert rejected(lambda: add_txn(db, schedule_id=1, schedule_occurrence_on=bad)), bad


def test_amount_method_defaults_to_fixed():
    db = connect()
    add_schedule(db)
    assert db.execute("SELECT amount_method, estimate_count FROM schedule").fetchone() == ("fixed", None)


def test_amount_method_accepts_every_documented_value():
    db = connect()
    for i, m in enumerate(("fixed", "average", "card_spending", "loan"), start=1):
        add_schedule(db, i, amount_method=m)


def test_amount_method_rejects_unknown_value():
    db = connect()
    assert rejected(lambda: add_schedule(db, amount_method="estimated"))


def test_estimate_count_must_be_positive():
    db = connect()
    assert rejected(lambda: add_schedule(db, amount_method="average", estimate_count=0))
    add_schedule(db, 2, amount_method="average", estimate_count=1)


def test_source_columns_hold_raw_values():
    db = connect()
    add_schedule(db, src_est_inst=3, src_cc_pmt=1)
    assert db.execute("SELECT src_est_inst, src_cc_pmt FROM schedule").fetchone() == (3, 1)


def test_check_amount_method_flags_mismatch_only():
    db = connect()
    add_schedule(db, 1)  # fixed, no count: good
    add_schedule(db, 2, amount_method="average", estimate_count=3)  # good
    assert db.execute("SELECT schedule_id FROM v_chk_schedule_amount_method").fetchall() == []
    add_schedule(db, 3, amount_method="average")  # average without a count
    add_schedule(db, 4, amount_method="fixed", estimate_count=2)  # count without average
    assert sorted(r[0] for r in db.execute("SELECT schedule_id FROM v_chk_schedule_amount_method")) == [3, 4]


def test_check_txn_schedule_flags_occurrence_without_schedule():
    db = connect()
    add_schedule(db)
    add_txn(db, 100)  # unlinked: good
    add_txn(db, 101, schedule_id=1, schedule_occurrence_on="2026-02-28")  # good
    add_txn(db, 102, schedule_id=1)  # linked, occurrence unknown: good
    assert db.execute("SELECT txn_id FROM v_chk_txn_schedule").fetchall() == []
    add_txn(db, 103, schedule_occurrence_on="2026-02-28")
    assert db.execute("SELECT txn_id FROM v_chk_txn_schedule").fetchall() == [(103,)]


if __name__ == "__main__":
    tests = [v for k, v in sorted(globals().items()) if k.startswith("test_")]
    failed = 0
    for t in tests:
        try:
            t()
        except AssertionError as e:
            failed += 1
            print("FAIL", t.__name__, type(e).__name__)
    print(f"{len(tests) - failed}/{len(tests)}")
    sys.exit(1 if failed else 0)
