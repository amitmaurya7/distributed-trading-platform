"""Run with seven packaged jars and Docker. Only disposable simulation data."""
import base64
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import time

SERVICES = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(SERVICES / "order-service/src/test"))
from recovery import PROCESSES, TOKEN, SHARES, LOOKUP, call, isolated, sql, start


def gateway(**origins):
    jar, = (SERVICES / "api-gateway/target").glob("*.jar")
    env = {key: os.environ[key] for key in ("PATH", "HOME", "JAVA_HOME")}
    env.update(origins)
    with tempfile.TemporaryFile() as log:
        proc = subprocess.Popen(["java", "-Xmx256m", "-jar", str(jar), "--server.port=0"],
                                env=env, stdout=log, stderr=subprocess.STDOUT)
        PROCESSES.append(proc)
        for _ in range(120):
            port = re.search(rb"Netty started on port (\d+)", os.pread(log.fileno(), 1000000, 0))
            if port:
                return "http://127.0.0.1:" + port[1].decode() + "/api/v1"
            if proc.poll() is not None:
                raise RuntimeError("Gateway startup failed")
            time.sleep(0.5)
    raise TimeoutError("Gateway")


def verify():
    user = start("user", JWT_SECRET_BASE64=base64.b64encode(secrets.token_bytes(32)).decode())
    market = start("market-data")
    account = start("account", USER_SERVICE_BASE_URL=user, ORDER_RESERVATION_TOKEN=TOKEN,
                    PORTFOLIO_ACCOUNT_TOKEN=LOOKUP)
    portfolio = start("portfolio", ACCOUNT_SERVICE_BASE_URL=account, PORTFOLIO_ACCOUNT_TOKEN=LOOKUP,
                      USER_SERVICE_BASE_URL=user, MARKET_DATA_SERVICE_BASE_URL=market, ORDER_SHARE_TOKEN=SHARES)
    order = start("order", USER_SERVICE_BASE_URL=user, ACCOUNT_SERVICE_BASE_URL=account,
                  PORTFOLIO_SERVICE_BASE_URL=portfolio, MARKET_DATA_SERVICE_BASE_URL=market,
                  ORDER_RESERVATION_TOKEN=TOKEN, ORDER_SHARE_TOKEN=SHARES)
    origins = dict(USER_SERVICE_BASE_URL=user, ACCOUNT_SERVICE_BASE_URL=account, MARKET_DATA_SERVICE_BASE_URL=market,
                   ORDER_SERVICE_BASE_URL=order, PORTFOLIO_SERVICE_BASE_URL=portfolio)
    api = gateway(**origins)

    def register(name):
        credentials = dict(email=name+"@example.org", password=secrets.token_hex(16))
        call(api+"/users/register", 201, dict(firstName=name, **credentials))
        return call(api+"/auth/login", 200, credentials)["accessToken"]

    jwt = register("Buyer")
    other = register("Other")
    assert call(api+"/users/me", 200, token=jwt)["firstName"] == "Buyer"
    owned = call(api+"/accounts", 201, {"accountType": "CASH"}, jwt)["id"]
    wallet = api + "/accounts/" + str(owned)
    call(wallet+"/deposit", 201, {"amount": 1000}, jwt, "fund")
    call(wallet+"/deposit", 200, {"amount": 1000}, jwt, "fund")
    call(wallet, 404, token=other)
    sql("insert into instruments(symbol,name,instrument_type,status,current_price) values ('TEST','Test','STOCK','ACTIVE',100)")
    assert call(api+"/instruments?search=TEST", 200)["totalElements"] == 1
    assert call(api+"/market/quotes/TEST", 200)["priceSource"] == "SIMULATED"
    body = dict(accountId=owned, instrumentId=1, orderSide="BUY", orderType="LIMIT", quantity=2, price=100)
    trade = call(api+"/orders", 201, body, jwt, "buy")
    assert trade["status"] == "PENDING"
    assert call(api+"/orders", 200, body, jwt, "buy") == trade
    assert call(wallet, 200, token=jwt)["blockedBalance"] == 200
    print("Registration, login, account, deposit replay, market and order replay passed", flush=True)
    proc = PROCESSES[-1]
    proc.terminate()
    proc.wait(timeout=30)
    api = gateway(**origins)
    path = api + "/orders/" + str(trade["id"])
    assert call(path, 200, token=jwt)["status"] == "PENDING"
    call(path, 404, token=other)
    call(api+"/portfolio/accounts/"+str(owned), 404, token=other)
    assert call(api+"/portfolio/me", 200, token=jwt)["content"] == []
    assert call(api+"/portfolio/me/summary", 200, token=jwt)["positionCount"] == 0
    call(path+"/cancel", 200, token=jwt)
    assert call(api+"/accounts/"+str(owned), 200, token=jwt)["availableBalance"] == 1000
    print("Gateway restart, ownership, empty portfolio and cancellation passed", flush=True)


if __name__ == "__main__":
    isolated(verify)
