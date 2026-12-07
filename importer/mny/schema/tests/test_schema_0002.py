"""Schema tests for schema/0002_classifications_loyalty.sql (applied on top of 0001).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0002.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / "0001_staging.sql", HERE / "0002_classifications_loyalty.sql"]


def connect():
    db = sqlite3.connect(":memory:")
    db.execute("PRAGMA foreign_keys = ON")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


def rejects(db, sql, params=()):
    try:
        db.execute(sql, params)
    except sqlite3.IntegrityError:
        return True
    return False


def rows(db, sql):
    return db.execute(sql).fetchall()


def seed(db):
    db.execute("INSERT INTO account (id,name,kind,opened_on) VALUES (1,'Acct One','bank','2000-01-01')")
    db.execute("INSERT INTO account (id,name,kind,opened_on) VALUES (2,'Acct Two','bank','2000-01-01')")
    db.execute("INSERT INTO category (id,name,kind) VALUES (1,'Cat A','expense')")
    db.execute("INSERT INTO txn (id,account_id,posted_on,amount_cents) VALUES (10,1,'2025-01-01',-1000)")
    db.execute("INSERT INTO txn_split (txn_id,split_no,category_id,amount_cents) VALUES (10,0,1,-400),(10,1,NULL,-600)")
    db.execute("INSERT INTO txn (id,account_id,posted_on,amount_cents) VALUES (20,2,'2025-01-01',600)")
    db.execute("INSERT INTO txn_split (txn_id,split_no,amount_cents) VALUES (20,0,600)")
    db.execute("INSERT INTO classification (id,name,src_fld) VALUES (1,'Class One',46),(2,'Class Two',-1)")
    db.execute("INSERT INTO classification_value (id,classification_id,name) VALUES (100,1,'Value A'),(101,1,'Value B')")
    db.execute("INSERT INTO loyalty_program (id,name) VALUES (1,'Program One')")
    db.commit()


def test_version(db):
    assert rows(db, "PRAGMA user_version") == [(2,)]


def test_txn_classification(db):
    db.execute("INSERT INTO txn_classification (txn_id,slot,value_id) VALUES (10,1,100)")
    assert rejects(db, "INSERT INTO txn_classification (txn_id,slot,value_id) VALUES (10,1,101)"), "one value per slot"
    assert rejects(db, "INSERT INTO txn_classification (txn_id,slot,value_id) VALUES (10,3,101)"), "slot is 1 or 2"
    assert rejects(db, "INSERT INTO txn_classification (txn_id,slot,value_id) VALUES (10,2,999)"), "value must exist"
    db.rollback()


def test_split_classification(db):
    db.execute("INSERT INTO txn_split_classification (txn_id,split_no,slot,value_id) VALUES (10,1,1,100)")
    assert rejects(db, "INSERT INTO txn_split_classification (txn_id,split_no,slot,value_id) VALUES (10,7,1,100)"), \
        "split line must exist"
    assert rejects(db, "INSERT INTO txn_split_classification (txn_id,split_no,slot,value_id) VALUES (10,1,1,101)"), \
        "one value per slot"
    db.execute("DELETE FROM txn_split WHERE txn_id = 10 AND split_no = 1")
    assert rows(db, "SELECT COUNT(*) FROM txn_split_classification") == [(0,)], "cascades with the split line"
    db.rollback()


def test_split_transfer_check(db):
    db.execute("INSERT INTO split_transfer (txn_id,split_no,transfer_txn_id) VALUES (10,1,20)")
    assert rows(db, "SELECT * FROM v_chk_split_transfers") == []
    db.execute("UPDATE txn SET amount_cents = 500 WHERE id = 20")
    assert rows(db, "SELECT txn_id, split_no FROM v_chk_split_transfers") == [(10, 1)], "amounts must be opposite"
    db.rollback()
    assert rejects(db, "INSERT INTO split_transfer (txn_id,split_no,transfer_txn_id) VALUES (10,5,20)"), \
        "split line must exist"
    db.rollback()


def test_split_transfer_same_account_flagged(db):
    db.execute("INSERT INTO txn (id,account_id,posted_on,amount_cents) VALUES (21,1,'2025-01-01',600)")
    db.execute("INSERT INTO split_transfer (txn_id,split_no,transfer_txn_id) VALUES (10,1,21)")
    assert rows(db, "SELECT transfer_txn_id FROM v_chk_split_transfers") == [(21,)]
    db.rollback()


def test_loyalty(db):
    db.execute("INSERT INTO loyalty_award (id,program_id,account_id,awarded_on,units_e6) VALUES (1,1,1,'2020-02-03',1500000)")
    db.execute("INSERT INTO loyalty_award (id,program_id,awarded_on,units_e6,expires_on) VALUES (2,1,'2020-02-03',-1,NULL)")
    assert rejects(db, "INSERT INTO loyalty_award (id,program_id,awarded_on,units_e6) VALUES (3,9,'2020-02-03',1)"), \
        "program must exist"
    assert rejects(db, "INSERT INTO loyalty_award (id,program_id,awarded_on,units_e6) VALUES (4,1,'2020-02-30',1)"), \
        "date validated"
    assert rejects(db, "INSERT INTO loyalty_award (id,program_id,awarded_on,units_e6) VALUES (5,1,'2020-02-03',1.5)"), \
        "units are integer x1e6"
    db.rollback()


def test_views_clean(db):
    for view in ("v_chk_transfers", "v_chk_split_totals", "v_chk_schedule_totals", "v_chk_split_transfers"):
        assert rows(db, f"SELECT * FROM {view}") == [], view


TESTS = [test_version, test_txn_classification, test_split_classification, test_split_transfer_check, test_split_transfer_same_account_flagged,
         test_loyalty, test_views_clean]

if __name__ == "__main__":
    db = connect()
    seed(db)
    failed = 0
    for t in TESTS:
        try:
            t(db)
            print("PASS", t.__name__)
        except AssertionError as e:
            failed += 1
            print("FAIL", t.__name__, "->", e)
        except sqlite3.Error as e:
            failed += 1
            print("ERROR", t.__name__, "->", type(e).__name__, e)
    print(f"\n{len(TESTS) - failed}/{len(TESTS)} passed")
    sys.exit(1 if failed else 0)
