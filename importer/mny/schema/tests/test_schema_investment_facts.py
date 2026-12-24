"""Tests for importer/mny/scripts/investment-facts.sql, the counts-only script of issues 67 and 95, run on the full staging
schema so that a schema change that breaks the script fails here.
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_investment_facts.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = sorted(HERE.glob("[0-9][0-9][0-9][0-9]_*.sql"))
SCRIPT = HERE.parent / "scripts" / "investment-facts.sql"


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


# Canary values in every column the script reads or could print: large, unusual numbers that no count can match.
ACCT_1, ACCT_2, SEC, PAYEE = 880101, 880202, 990505, 770707
DATE = "1987-06-05"
CANARY_NUMBERS = {ACCT_1, ACCT_2, SEC, PAYEE, 9876543, 9876544, 9876545, 31415926, 27182818, 555555, 1234567}
CANARY_NUMBERS |= set(range(660010, 660017)) | set(range(660030, 660032))  # transaction ids
CANARY_NUMBERS |= {440001, 440002, 440003}  # lot ids


def seed(db):
    db.execute("PRAGMA foreign_keys = OFF")  # the transfer pair links forward; checked below with foreign_key_check
    for a, name in ((ACCT_1, "CANARY_INV_ONE"), (ACCT_2, "CANARY_INV_TWO")):
        db.execute("INSERT INTO account (id,name,kind,opened_on) VALUES (?,?,'investment',?)", (a, name, DATE))
    db.execute("INSERT INTO security (id,name,symbol,kind) VALUES (?,'CANARY_SEC','CANARY_SYM','other')", (SEC,))
    db.execute("INSERT INTO payee (id,name) VALUES (?,'CANARY_PAYEE_7f3a')", (PAYEE,))
    # id, account, security, act, amount, transfer partner, quantity, commission, lot type
    for r in [
        (660010, ACCT_1, SEC, 1, 9876543, None, 31415926, 555555, -1),  # buy
        (660011, ACCT_1, -1, 3, -9876544, None, None, None, None),      # dividend, Money's "no security"
        (660012, ACCT_1, None, 2, -9876545, None, 31415926, 0, 1),      # sell with no security: V2 would refuse it
        (660013, ACCT_1, SEC, 33, 0, 660014, 27182818, None, 1),        # transfer out, paired with 660014
        (660014, ACCT_2, SEC, 32, 0, 660013, 27182818, None, -1),       # transfer in, paired with 660013
        (660015, ACCT_1, SEC, 32, 0, None, 31415926, None, -1),         # transfer in, unlinked
        (660016, ACCT_1, SEC, 33, 0, 660015, 31415926, None, -1),       # links to 660015, which does not link back
    ]:
        db.execute("INSERT INTO investment_txn (id,account_id,posted_on,src_security_id,src_act,amount_cents,"
                   "transfer_investment_id,quantity_e6,commission_cents,src_lot_type,payee_id,memo,price_micros)"
                   " VALUES (?,?,?,?,?,?,?,?,?,?,?,'CANARY_MEMO_91bc',1234567)", r[:2] + (DATE,) + r[2:] + (PAYEE,))
    # Lots, one open and one closed, with canary ids, quantities and dates.
    db.execute("INSERT INTO investment_lot (id,account_id,security_id,quantity_e6,opened_on,closed_on,src_open_htrn,"
               "src_close_htrn,src_open_lot_id,src_type) VALUES (440001,?,?,31415926,?,NULL,660010,NULL,NULL,0),"
               " (440002,?,?,27182818,?,?,660013,660016,440003,1)", (ACCT_1, SEC, DATE, ACCT_1, SEC, DATE, DATE))
    db.commit()
    assert db.execute("PRAGMA foreign_key_check").fetchall() == [], "seed keeps the foreign keys"
    db.execute("PRAGMA foreign_keys = ON")


def run_script(db, cells=None):
    """The script's result sets, keyed by their chk label: a list of rows as dicts, each without the label.
    If cells is a list, every (column, value) the script outputs is appended to it."""
    sql = "\n".join(line for line in SCRIPT.read_text(encoding="utf-8").splitlines() if not line.startswith("."))
    out = {}
    for stmt in sql.split(";"):
        if not any(line.strip() and not line.strip().startswith("--") for line in stmt.splitlines()):
            continue
        cur = db.execute(stmt)
        names = [d[0] for d in cur.description]
        for row in cur.fetchall():
            if cells is not None:
                cells.extend(zip(names, row))
            d = dict(zip(names, row))
            out.setdefault(d.pop("chk"), []).append(d)
    return out


def by_act(result, label):
    return {r.pop("src_act"): r for r in result[label]}


def add_bad_rows(db):
    """Rows that make every section-5 counter nonzero: negative quantity, price and commission, no activity, and an
    activity code outside Money's table. The caller rolls back."""
    db.execute("INSERT INTO investment_txn (id,account_id,posted_on,src_security_id,src_act,amount_cents,quantity_e6,"
               "price_micros,commission_cents,memo) VALUES (660030,?,?,?,NULL,-9876543,-31415926,-1234567,-555555,"
               "'CANARY_MEMO_91bc'), (660031,?,?,?,77,9876544,27182818,1234567,555555,'CANARY_MEMO_91bc')",
               (ACCT_1, DATE, SEC, ACCT_1, DATE, SEC))


def test_output_is_counts_only(db):
    cells = []
    add_bad_rows(db)
    try:
        run_script(db, cells)
    finally:
        db.rollback()
    sections = {"1 amount sign", "2 security", "3a transfer", "3b pairs", "4 lot type", "4b lot src_type",
                "5 negatives", "6 holdings and lots"}
    assert sections == {v for n, v in cells if n == "chk"}, "every section ran"
    names = {n for n, _ in cells}
    assert all(n.startswith("n_") or n in ("chk", "src_act", "src_lot_type", "src_type", "v2_rule") for n in names), \
        f"only codes and counts: {sorted(names)}"
    for n, v in cells:
        assert v is None or isinstance(v, (int, str)), f"{n} is a count, a code or a label"
        if isinstance(v, str):
            assert "CANARY" not in v and DATE not in v and (n == "chk" or v in ("allowed", "required")), \
                f"{n} holds only a label"
        elif v is not None:
            assert abs(v) not in CANARY_NUMBERS, f"{n} holds no id, amount, quantity or price"
            if n in ("src_act", "src_lot_type", "src_type"):
                assert -1 <= v <= 99, f"{n} is a Money code"


def test_amount_signs(db):
    signs = by_act(run_script(db), "1 amount sign")
    assert signs[1] == {"n_rows": 1, "n_neg": 0, "n_zero": 0, "n_pos": 1, "n_void": 0}, signs[1]
    assert signs[3]["n_neg"] == 1 and signs[32]["n_zero"] == 2, signs


def test_security(db):
    sec = by_act(run_script(db), "2 security")
    assert sec[2]["n_null"] == 1 and sec[2]["v2_rule"] == "required", sec[2]
    assert sec[3]["n_negative"] == 1 and sec[3]["n_null"] == 0 and sec[3]["v2_rule"] == "allowed", sec[3]
    assert sec[1]["n_negative"] == 0 and sec[1]["n_dangling"] == 0, "no NULL counts where every value is null"


def test_dangling_security(db):
    db.execute("PRAGMA foreign_keys = OFF")
    db.execute("INSERT INTO investment_txn (id,account_id,posted_on,src_security_id,src_act,amount_cents)"
               " VALUES (660020,?,?,99,13,0)", (ACCT_1, DATE))
    sec = by_act(run_script(db), "2 security")
    db.rollback()
    db.execute("PRAGMA foreign_keys = ON")
    assert sec[13]["n_dangling"] == 1, sec[13]


def test_transfers(db):
    res = run_script(db)
    xfer = by_act(res, "3a transfer")
    assert xfer[32]["n_rows"] == 2 and xfer[32]["n_unlinked"] == 1, xfer[32]
    assert xfer[33]["n_unlinked"] == 0 and xfer[33]["n_partner_missing"] == 0, xfer[33]
    pairs = res["3b pairs"][0]
    assert pairs["n_linked"] == 3 and pairs["n_not_paired"] == 1, pairs
    assert pairs["n_same_account"] == 0 and pairs["n_wrong_activity"] == 0, pairs


def test_lot_types_and_negatives(db):
    res = run_script(db)
    lots = {(r["src_lot_type"], r["src_act"]): r["n_rows"] for r in res["4 lot type"]}
    assert lots[(-1, 32)] == 2 and lots[(1, 33)] == 1 and lots[(None, 3)] == 1, lots
    assert {r["src_type"]: r["n_lots"] for r in res["4b lot src_type"]} == {0: 1, 1: 1}, res["4b lot src_type"]
    assert res["5 negatives"][0] == {"n_neg_quantity": 0, "n_neg_price": 0, "n_neg_commission": 0,
                                     "n_null_act": 0, "n_unknown_act": 0}, res["5 negatives"]
    add_bad_rows(db)
    try:
        neg = run_script(db)["5 negatives"][0]
    finally:
        db.rollback()
    assert neg == {"n_neg_quantity": 1, "n_neg_price": 1, "n_neg_commission": 1, "n_null_act": 1,
                   "n_unknown_act": 1}, neg


def test_holdings_and_lots(db):
    assert run_script(db)["6 holdings and lots"] == [
        {"n_ever_held": 2, "n_held": 2, "n_held_lots_match": 0, "n_held_no_lots": 1, "n_held_lots_differ": 1,
         "n_sold_no_lots": 0}]
    # Three more securities in one account: lots that match beside a sold one, a full sale with no lot, and an empty
    # lot (Money's for a short sale), which is no lot. A void buy counts nowhere.
    db.execute("INSERT INTO security (id,name,symbol,kind) VALUES (990506,'CANARY_SEC','CANARY_SYM','other'),"
               " (990507,'CANARY_SEC','CANARY_SYM','other'), (990508,'CANARY_SEC','CANARY_SYM','other')")
    for i, (sec, act, quantity, void) in enumerate([
        (990506, 1, 5000000, 0), (990506, 2, 2000000, 0), (990506, 1, 7000000, 1),
        (990507, 1, 5000000, 0), (990507, 2, 5000000, 0),
        (990508, 21, 1000000, 0),
    ]):
        db.execute("INSERT INTO investment_txn (id,account_id,posted_on,src_security_id,src_act,amount_cents,"
                   "quantity_e6,is_void) VALUES (?,?,?,?,?,0,?,?)", (660040 + i, ACCT_2, DATE, sec, act, quantity, void))
    for i, (sec, quantity, closed) in enumerate([(990506, 3000000, None), (990506, 2000000, DATE), (990508, 0, None)]):
        db.execute("INSERT INTO investment_lot (id,account_id,security_id,quantity_e6,opened_on,closed_on)"
                   " VALUES (?,?,?,?,?,?)", (440010 + i, ACCT_2, sec, quantity, DATE, closed))
    try:
        res = run_script(db)["6 holdings and lots"]
    finally:
        db.rollback()
    assert res == [{"n_ever_held": 5, "n_held": 4, "n_held_lots_match": 1, "n_held_no_lots": 2,
                    "n_held_lots_differ": 1, "n_sold_no_lots": 1}], res


TESTS = [test_output_is_counts_only, test_amount_signs, test_security, test_dangling_security, test_transfers,
         test_lot_types_and_negatives, test_holdings_and_lots]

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
            print("ERROR", t.__name__, "->", type(e).__name__)
    print(f"\n{len(TESTS) - failed}/{len(TESTS)} passed")
    sys.exit(1 if failed else 0)
