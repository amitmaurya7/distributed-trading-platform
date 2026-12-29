import { test, expect, vi } from "vitest";
import {
  render,
  screen as s,
  fireEvent,
  waitFor,
} from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import App from "../src/App";
import {
  positive,
  gross,
  json,
  amount,
  client,
  guest,
  format,
} from "../src/api";

const account = {
  id: 1,
  accountNumber: "A1",
  accountType: "CASH",
  status: "ACTIVE",
  availableBalance: 250,
  blockedBalance: 5,
};
const other = { ...account, id: 2, accountNumber: "A2", status: "CLOSED" };
const stock = {
  id: 3,
  symbol: "TCS",
  name: "Tata",
  currentPrice: 12.31,
  status: "ACTIVE",
  instrumentType: "STOCK",
};
const order = {
  id: 4,
  accountId: 1,
  instrumentId: 3,
  orderSide: "BUY",
  orderType: "LIMIT",
  price: 13,
  quantity: 5,
  filledQuantity: 2,
  committedUnsettledQuantity: 1,
  remainingQuantity: 2,
  cancelledQuantity: 0,
  status: "PARTIALLY_FILLED",
};
const trade = {
  id: 5,
  orderId: 4,
  instrumentId: 3,
  side: "BUY",
  quantity: 1,
  price: 13,
  totalAmount: 13,
  executedAt: "2026-01-01T12:00",
  settlementStatus: "PENDING",
  status: "EXECUTED",
};
const position = {
  instrumentId: 3,
  accountId: 1,
  symbol: "TCS",
  totalQuantity: 2,
  availableQuantity: 1,
  blockedQuantity: 1,
  averagePrice: 12,
  investedCost: 24,
  currentPrice: null,
  simulatedMarketValue: null,
  unrealizedPnL: null,
  unrealizedPnLPercentage: null,
  quoteStatus: "UNAVAILABLE",
};
const summary = {
  positionCount: 2,
  valuedPositionCount: 1,
  distinctInstrumentCount: 2,
  valuationStatus: "PARTIAL",
  investedCost: 124,
  valuedInvestedCost: 100,
  unvaluedInvestedCost: 24,
  simulatedMarketValue: 110,
  unrealizedPnL: 10,
  unrealizedPnLPercentage: 10,
};
const button = (name: string) => s.getByRole("button", { name });
const click = (name: string) => fireEvent.click(button(name));
const go = (name: string) => fireEvent.click(s.getByRole("link", { name }));
const fill = (name: string | RegExp, value: string) =>
  fireEvent.change(s.getByLabelText(name), { target: { value } });
const ready = async (name: string) =>
  waitFor(() => expect(button(name)).toBeEnabled());
const sign = () => {
  fill("Email", "test@example.org");
  fill("Password", crypto.randomUUID());
  click("Sign in");
};
function setup() {
  const routes: Record<string, unknown> = {
    "auth/login": { accessToken: crypto.randomUUID(), expiresIn: 600 },
    "users/register": {},
    "users/me": { firstName: "Asha", email: "test@example.org" },
    "accounts/me": [account, other],
    accounts: account,
    "accounts/1": account,
    "accounts/2": other,
    "accounts/1/transactions": [
      {
        type: "DEPOSIT",
        createdAt: "2026-01-01T10:00",
        amount: 10,
        balanceAfter: 250,
        status: "SUCCESS",
      },
    ],
    "accounts/2/transactions": [],
    "accounts/1/deposit": 504,
    "accounts/1/withdraw": 409,
    instruments: {
      content: [stock, { ...stock, id: 6, symbol: "ABC", currentPrice: null }],
      totalPages: 2,
    },
    "instruments/3": stock,
    "market/quotes/TCS": {
      priceSource: "SIMULATED",
      quoteStatus: "AVAILABLE",
      price: 12.31,
    },
    "orders/me": { content: [order], totalPages: 1 },
    orders: order,
    "orders/4": order,
    "orders/4/cancel": { ...order, status: "CANCELLED" },
    "trades/me": [trade],
    "trades/5": trade,
    "portfolio/accounts/1/summary": summary,
    "portfolio/me/summary": summary,
    "portfolio/accounts/1": { content: [position] },
    "portfolio/me": { content: [position] },
    "portfolio/accounts/1/holdings/3": position,
  };
  const network = vi.fn(async (url: string, opts: RequestInit) => {
    const path = url.split("?")[0].slice("/api/v1/".length);
    const value = routes[path];
    if (opts.method === "POST" && path === "accounts")
      routes["accounts/me"] = [account];
    return new Response(JSON.stringify(value), {
      status: typeof value === "number" ? value : value ? 200 : 404,
    });
  });
  vi.stubGlobal("fetch", network);
  render(
    <MemoryRouter initialEntries={["/orders"]}>
      <App />
    </MemoryRouter>,
  );
  return {
    routes,
    network,
    posts: (suffix: string) =>
      network.mock.calls
        .filter(([url, o]) => url.endsWith(suffix) && o.method === "POST")
        .map(([, o]) => [
          o.body,
          (o.headers as Headers).get("Idempotency-Key"),
        ]),
  };
}
async function login() {
  const ctx = setup();
  sign();
  await s.findByText("Hello, Asha");
  return ctx;
}
test("protected redirect, registration validation and login failure", async () => {
  const { network, routes } = setup();
  expect(network).not.toHaveBeenCalled();
  click("Create profile");
  fill("Email", "test@example.org");
  fill("Password", "x");
  click("Register");
  await s.findByText("Enter your first name");
  expect(s.getByText(/at least 8/)).toBeVisible();
  expect(network).not.toHaveBeenCalled();
  fill(/^First name/, "Asha");
  fill(/^Password/, crypto.randomUUID());
  click("Register");
  await s.findByText(/Registered/);
  routes["auth/login"] = 401;
  sign();
  await s.findByText(/Invalid email/);
});
test("profile authentication, mobile menu, selection and logout", async () => {
  const { network } = await login();
  expect(
    (network.mock.calls[1][1].headers as Headers).get("Authorization"),
  ).toMatch(/^Bearer /);
  click("Navigation");
  expect(button("Navigation")).toHaveAttribute("aria-expanded", "true");
  go("Account");
  await s.findByText("test@example.org");
  click("Select");
  expect(s.getByLabelText("Trading account")).toHaveValue("2");
  go("Wallet");
  await s.findByText(/Select an active/);
  fill("Trading account", "1");
  await s.findByText("DEPOSIT");
  click("Sign out");
  await s.findByText("Welcome back");
});
test("onboard empty user and confirm account", async () => {
  const { routes, posts } = setup();
  routes["accounts/me"] = [];
  sign();
  await s.findByText("Start your simulation");
  go("Wallet");
  go("Portfolio");
  go("Set up account");
  click("Create CASH account");
  click("Confirm Create CASH account");
  await s.findByText("Selected");
  expect(posts("/accounts")).toEqual([['{"accountType":"CASH"}', null]]);
});
test("wallet validation, duplicate protection and exact authorized retry", async () => {
  const { routes, posts } = await login();
  go("Wallet");
  fill("Amount (INR)", "0");
  expect(button("Review deposit")).toBeDisabled();
  fill("Amount (INR)", "12.001");
  click("Review deposit");
  click("Close");
  expect(posts("/deposit")).toHaveLength(0);
  click("Review deposit");
  const submit = button("Confirm Deposit");
  fireEvent.click(submit);
  fireEvent.click(submit);
  await s.findByText("Outcome uncertain");
  expect(posts("/deposit")).toHaveLength(1);
  routes["accounts/1/deposit"] = { status: "SUCCESS" };
  await ready("Review exact retry");
  click("Review exact retry");
  click("Retry same request");
  await s.findByText(/Deposit · SUCCESS/);
  const calls = posts("/deposit");
  expect(calls).toHaveLength(2);
  expect(calls[0]).toEqual([
    '{"amount":12.001}',
    expect.stringMatching(/^[a-f0-9-]{36}$/),
  ]);
  expect(calls[1]).toEqual(calls[0]);
  click("Dismiss");
  click("Withdraw");
  fill("Amount (INR)", "-1");
  expect(button("Review withdraw")).toBeDisabled();
  fill("Amount (INR)", "999");
  await ready("Review withdraw");
  click("Review withdraw");
  click("Confirm Withdraw");
  await s.findByText(/409 Conflict/);
  expect(posts("/withdraw")[0][1]).not.toBe(calls[0][1]);
});
test("market pagination, explicit quote, BUY precision and SELL submission", async () => {
  const { network, posts } = await login();
  go("Market watch");
  fill("Symbol or company", "TCS");
  click("Search");
  await s.findByText("Unavailable");
  click("Next");
  await ready("Previous");
  click("Previous");
  expect(
    network.mock.calls.some(([u]) => u.includes("search=TCS&page=1")),
  ).toBe(true);
  await s.findByText("TCS");
  fireEvent.click(s.getAllByRole("link", { name: "View" })[0]);
  await s.findByText(/SIMULATED · AVAILABLE/);
  click("Refresh quote");
  fill("Quantity", "1.0001");
  fill("Limit price (INR)", "2.0001");
  expect(button("Review BUY LIMIT")).toBeDisabled();
  fill("Quantity", "2");
  click("Review BUY LIMIT");
  expect(s.getByRole("dialog")).toHaveTextContent("₹4.0002");
  click("Close");
  click("SELL");
  click("Review SELL LIMIT");
  expect(s.getByRole("dialog")).toHaveAccessibleName("SELL LIMIT");
  click("Confirm SELL LIMIT");
  await s.findByText("Order #4");
  expect(posts("/orders")[0][0]).toContain('"orderSide":"SELL"');
});
test("partial fill, cancel remainder only and refresh", async () => {
  const { routes, posts } = await login();
  go("Orders");
  await s.findByText("PARTIALLY FILLED");
  go("#4");
  await ready("Cancel order");
  click("Cancel order");
  expect(s.getByRole("dialog")).toHaveTextContent("up to 2 open units");
  routes["orders/4"] = routes["orders/4/cancel"];
  click("Confirm Cancel order");
  await s.findByText("CANCELLED");
  expect(posts("/cancel")).toHaveLength(1);
  expect(s.queryByText("Cancel order")).toBeNull();
});
test("execution and partial valuation retain unknown positions", async () => {
  await login();
  await s.findByText("+₹10.00");
  go("Trades");
  await s.findByText("PENDING");
  go("#5");
  await s.findByText("EXECUTED");
  go("Portfolio");
  await s.findByText("UNAVAILABLE");
  click("All accounts");
  await s.findByText("PARTIAL");
  await s.findByText(/Some prices/);
  go("TCS");
  await s.findByText("TCS · Account #1");
  expect(s.getAllByText("Unavailable")).toHaveLength(4);
});
test("503 then expired session on refresh", async () => {
  const { routes } = await login();
  routes["trades/me"] = 503;
  go("Trades");
  await s.findByText(/503 Service/);
  routes["trades/me"] = 401;
  await ready("Refresh data");
  click("Refresh data");
  await s.findByText(/Session expired/);
});
test.each([400, 401, 403, 404, 409, 422, 429, 502, 503, 504])(
  "safe problem response %i",
  async (status) => {
    vi.stubGlobal(
      "fetch",
      async () =>
        new Response('{"detail":"private"}', {
          status,
          headers: {
            "Content-Type": "application/problem+json",
            "Retry-After": "15",
            "X-Request-ID": "abc",
          },
        }),
    );
    await expect(guest("instruments")).rejects.toMatchObject({
      status,
      retry: 15,
      message: expect.stringMatching(/^\d+ (?!.*private).*Request abc$/),
    });
  },
);
test("network failure is uncertain", async () => {
  vi.stubGlobal("fetch", async () => {
    throw Error();
  });
  await expect(client("", vi.fn())("orders")).rejects.toMatchObject({
    status: 0,
  });
});
test("lossless decimals in both directions", async () => {
  const n = "999999999999999.9999";
  vi.stubGlobal("fetch", async () => new Response(json({ amount: amount(n) })));
  expect(await guest("accounts/1")).toEqual({ amount: n });
  expect(gross(n, "2").toFixed()).toEqual("1999999999999999.9998");
  expect(format("-1.2345", "%", true)).toEqual("−1.2345%");
  for (const invalid of ["0", "1e2", "1.23456", "-1", "0.0000"])
    expect(positive.safeParse(invalid).success).toBe(false);
});
