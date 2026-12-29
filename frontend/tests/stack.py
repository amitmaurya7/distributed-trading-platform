"""Start an isolated packaged stack. Never pass internal credentials to the browser."""
import base64
import os
from pathlib import Path
import secrets
import subprocess
import sys

services = Path(__file__).resolve().parents[2] / "services"
sys.path.insert(0, str(services / "api-gateway/src/test"))
from smoke import gateway
from recovery import TOKEN, LOOKUP, SHARES, start, sql, isolated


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
    api = gateway(USER_SERVICE_BASE_URL=user, ACCOUNT_SERVICE_BASE_URL=account, MARKET_DATA_SERVICE_BASE_URL=market,
                  ORDER_SERVICE_BASE_URL=order, PORTFOLIO_SERVICE_BASE_URL=portfolio,
                  GATEWAY_CORS_ORIGINS="http://localhost:5173")
    sql((services / "market-data-service/src/test/resources/simulated-instruments.sql").read_text())
    env = {k: os.environ[k] for k in ("PATH", "HOME", "CI", "CHROMIUM_PATH", "PLAYWRIGHT_BROWSERS_PATH") if k in os.environ}
    env.update(GATEWAY_PROXY=api.removesuffix("/api/v1"), VITE_GATEWAY_ORIGIN="")
    subprocess.run(["node_modules/.bin/playwright", "test"], env=env, check=True)


if __name__ == "__main__":
    isolated(verify)
