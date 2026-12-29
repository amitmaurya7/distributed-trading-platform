"""Run both modes against fresh tmpfs databases. No developer data or external URLs."""

import os
from pathlib import Path
import secrets
import sys
import tempfile
import time

import stack
from config import ROOT

sys.path.insert(0, str(ROOT / "services/order-service/src/test"))
from recovery import call

API = "http://127.0.0.1:8080/api/v1"


def customer():
    login = dict(email=secrets.token_hex(10) + "@example.org", password=secrets.token_hex(20))
    call(API + "/users/register", 201, dict(firstName="Demo", **login))
    token = call(API + "/auth/login", 200, login)["accessToken"]
    account = call(API + "/accounts", 201, {"accountType": "CASH"}, token)
    return token, account["id"]


def exercise(local, full, observe=False):
    assert local.disposable and local.status()
    assert (stack.ENGINE in local.inventory()) == full
    buyer, cash = customer()
    wallet = API + "/accounts/" + str(cash)
    call(wallet + "/deposit", 201, {"amount": 1000}, buyer, "fund")
    instrument = call(API + "/instruments?search=TCS", 200)["content"][0]["id"]
    orders = API + "/orders"
    bid = dict(
        accountId=cash, instrumentId=instrument, orderType="LIMIT", orderSide="BUY", quantity=2, price=100
    )
    order = call(orders, 201, bid, buyer, "bid")
    path = orders + "/" + str(order["id"])
    assert call(path, 200, token=buyer)["status"] == "PENDING"
    assert call(wallet, 200, token=buyer)["blockedBalance"] == 200
    if full:
        # As in settlement_recovery, only the disposable seller receives inventory.
        seller, inventory = customer()
        local.sql(
            f"insert into holdings(account_id,instrument_id,quantity,average_price) values({inventory},{instrument},1,42)"
        )
        call(orders, 201, dict(bid, accountId=inventory, orderSide="SELL", quantity=1), seller, "ask")
        for _ in range(45):
            history = call(API + "/trades/me", 200, token=buyer)
            if history and history[0]["settlementStatus"] == "SETTLED":
                break
            time.sleep(1)
        else:
            raise RuntimeError("No settled execution")
        assert call(path, 200, token=buyer)["filledQuantity"] == 1
        assert call(API + "/accounts/" + str(inventory), 200, token=seller)["availableBalance"] == 100
        assert (
            local.sql(
                f"select quantity=1 from holdings where account_id={cash} and instrument_id={instrument}"
            )
            == "t"
        )
    call(path + "/cancel", 200, token=buyer)
    balance = call(wallet, 200, token=buyer)
    assert balance["blockedBalance"] == 0 and balance["availableBalance"] == (900 if full else 1000)
    if observe:
        from telemetry_smoke import verify
        verify(local, full, buyer, wallet, call)
    print("Partial settlement and residual release passed" if full else "Pending BUY and cancellation passed")


def main():
    os.umask(0o077)
    if not __debug__:
        raise RuntimeError("Assertions required")
    observe = "--observability" in sys.argv
    with tempfile.TemporaryDirectory(prefix=".dtp-test-", dir=ROOT) as directory:
        local = stack.Stack(Path(directory), disposable=True)
        for full in (False, True):
            local.start(full, seed=True, observability=observe)
            try:
                exercise(local, full, observe)
                if not full and "--performance" in sys.argv:
                    sys.path.insert(0, str(ROOT / "scripts/performance"))
                    import bench
                    trial = bench.Trial(local)
                    bench.exercise(trial, "smoke", 2)
                    print("Performance smoke", trial.results["targets"])
            finally:
                local.stop()
            assert not local.inventory()


if __name__ == "__main__":
    main()
