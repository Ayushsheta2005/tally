#!/usr/bin/env python3
"""Mutation check: disable one safety mechanism at a time and confirm the test suite notices.

A test suite that still passes with a mechanism switched off is not testing that mechanism.
Each mutant is a single textual edit; the file is restored from git afterwards.
Writes docs/MUTATIONS.md. Run from the repository root with Postgres up.
"""
import os
import re
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
J = "app/src/main/java/tally/"

MUTANTS = [
    ("Balance floor check removed", "I4", J + "ledger/LedgerWriter.java",
     "if (a.kind().hasFloor && a.kind().normalSide.sign * next < 0)", "if (false)"),
    ("Merchant account rows not locked", "I4", J + "ledger/LedgerWriter.java",
     "select balance from accounts where id = ? for update", "select balance from accounts where id = ?"),
    ("Running balance not updated", "I9", J + "ledger/LedgerWriter.java",
     'jdbc.update("update accounts set balance = ? where id = ?", e.getValue(), e.getKey());', ""),
    ("Request hash not compared", "I2", J + "idem/IdempotencyRunner.java",
     "if (!row.requestHash().equals(hash)) throw ApiException.keyReused();", ""),
    ("Completed phases re-run on retry", "I5", J + "idem/IdemContext.java",
     "if (points.indexOf(point) >= target) return;", ""),
    ("No lock fencing", "I5", J + "idem/IdemContext.java",
     "if (owned == null) throw new FencedOut();", ""),
    ("Key lock ignored (concurrent requests run)", "I1", J + "idem/IdempotencyRunner.java",
     "if (row.liveLock()) {", "if (false) {"),
    ("Outcomes never stored", "I1", J + "core/ApiException.java",
     "return status >= 400 && status < 500 && status != 401 && status != 409 && status != 429;", "return false;"),
    ("New processor key on every call", "I1/I6", J + "payments/PaymentService.java",
     "Outcome o = processor.charge(a.processorKey(), a.amount(), pi.currency(), pi.paymentMethod(),",
     "Outcome o = processor.charge(a.processorKey() + System.nanoTime(), a.amount(), pi.currency(), pi.paymentMethod(),"),
    ("Payment intent row not locked", "I8", J + "payments/Repo.java",
     'jdbc.query("select * from payment_intents where id = ? and merchant_id = ? for update"',
     'jdbc.query("select * from payment_intents where id = ? and merchant_id = ?"'),
    ("Optimistic version check removed", "I8", J + "payments/Repo.java",
     'int n = jdbc.update("update payment_intents set " + sj + " where id = ? and version = ?", args);',
     'int n = jdbc.update("update payment_intents set " + sj + " where id = ? and version >= ?", args);'),
    ("Refund not reserved against the intent", "I4", J + "payments/PaymentService.java",
     'repo.update(pi, "amount_refunded = amount_refunded + ?", amount);', ""),
    ("Reconciler never re-sends lost requests", "I6", J + "payments/PaymentService.java",
     "if (o instanceof NotFound) {", "if (false) {"),
    ("Event not written with the state change", "I7", J + "payments/PaymentService.java",
     'events.emit(pi.merchantId(), "payment_intent.succeeded", Repo.view(updated));', ""),
    ("Dispatcher claims without SKIP LOCKED", "I7", J + "events/Dispatcher.java",
     "for update of d skip locked", ""),
    ("Failed webhook counted as delivered", "I7", J + "events/Dispatcher.java",
     "boolean ok = status != null && status >= 200 && status < 300;", "boolean ok = status != null;"),
    ("Fee booked one unit short (unbalanced entry)", "I3", J + "payments/PaymentService.java",
     "new LedgerWriter.Leg(accounts.platform(AccountKind.PLATFORM_FEE_REVENUE, cur), -fee)));",
     "new LedgerWriter.Leg(accounts.platform(AccountKind.PLATFORM_FEE_REVENUE, cur), -fee + 1)));"),
]


def run_tests():
    env = dict(os.environ)
    env.setdefault("JAVA_HOME", "/opt/homebrew/opt/openjdk@21")
    gradle = os.path.join(ROOT, "gradlew") if os.environ.get("USE_WRAPPER") else "gradle"
    t = time.time()
    p = subprocess.run([gradle, ":app:test", "-Ptries=100", "--rerun-tasks", "-q", "--continue"],
                       cwd=ROOT, env=env, capture_output=True, text=True)
    failed = set()
    rdir = os.path.join(ROOT, "app/build/test-results/test")
    for fn in os.listdir(rdir) if os.path.isdir(rdir) else []:
        if not fn.endswith(".xml"):
            continue
        xml = open(os.path.join(rdir, fn)).read()
        for m in re.finditer(r'<testcase name="([^"]+)" classname="tally\.(\w+)"[^>]*?(?:/>|>(.*?)</testcase>)', xml, re.S):
            if m.group(3) and ("<failure" in m.group(3) or "<error" in m.group(3)):
                failed.add((m.group(2), re.sub(r"\(.*", "", m.group(1))))
    failed = sorted(failed)
    return p.returncode, failed, time.time() - t


def main():
    rows = []
    for name, inv, path, old, new in MUTANTS:
        full = os.path.join(ROOT, path)
        src = open(full).read()
        if src.count(old) != 1:
            print(f"!! mutant '{name}': pattern found {src.count(old)} times in {path}", file=sys.stderr)
            rows.append((name, inv, "pattern missing", []))
            continue
        open(full, "w").write(src.replace(old, new))
        try:
            code, failed, secs = run_tests()
        finally:
            subprocess.run(["git", "checkout", "--", path], cwd=ROOT, check=True)
        verdict = "caught" if code != 0 else "SURVIVED"
        print(f"{verdict:9} {name} ({len(failed)} failing tests, {secs:.0f}s)")
        rows.append((name, inv, verdict, failed))

    with open(os.path.join(ROOT, "docs/MUTATIONS.md"), "w") as f:
        f.write("# Mutation check\n\n")
        f.write("Each row switches off one safety mechanism (a one-line edit) and runs the normal test suite "
                "(`-Ptries=100`). Generated by `scripts/mutation_check.py`.\n\n")
        f.write("| Mechanism disabled | Invariant | Result | Tests that failed |\n|---|---|---|---|\n")
        for name, inv, verdict, failed in rows:
            shown = ", ".join(f"`{c}.{t}`" for c, t in failed[:4]) + (f" +{len(failed) - 4} more" if len(failed) > 4 else "")
            f.write(f"| {name} | {inv} | {verdict} | {shown} |\n")
        caught = sum(1 for r in rows if r[2] == "caught")
        f.write(f"\n**{caught} of {len(rows)} mutants caught.**\n")
        f.write("\nThe optimistic `version` check is expected to survive: every transition already holds a "
                "`FOR UPDATE` lock on the intent row, so the version check is defence in depth, not the "
                "mechanism that enforces I8. Removing the row lock instead *is* caught.\n")
    survived = [r for r in rows if r[2] != "caught"]
    sys.exit(1 if survived else 0)


if __name__ == "__main__":
    main()
