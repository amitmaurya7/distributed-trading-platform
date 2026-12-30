import { test, expect } from "@playwright/test";
import { randomUUID } from "node:crypto";
test("gateway session, funding, limit order, cancellation and recovery", async ({
  page,
}) => {
  const email = randomUUID() + "@example.org",
    password = randomUUID();
  const button = (name: string) =>
    page.getByRole("button", { name, exact: true });
  const link = (name: string) => page.getByRole("link", { name, exact: true });
  const field = (name: string) => page.getByLabel(name, { exact: true });
  async function login() {
    await field("Email").fill(email);
    await field("Password").fill(password);
    await button("Sign in").click();
    await expect(page.getByText("Hello, Priya")).toBeVisible();
  }
  let leaked = false;
  page.on("console", (message) => {
    const text = message.text();
    leaked ||=
      text.includes(email) ||
      text.includes(password) ||
      /Bearer |eyJ[\w-]+\./.test(text);
  });
  page.on("request", (request) => {
    const url = new URL(request.url());
    if (url.protocol.startsWith("http")) {
      leaked ||=
        url.origin !== new URL(page.url()).origin &&
        !request.isNavigationRequest();
      leaked ||=
        url.href.includes(password) ||
        url.href.includes(encodeURIComponent(email));
    }
  });
  const document = await page.goto("/orders");
  if (new URL(page.url()).port === "18080") {
    const headers = document!.headers();
    expect(headers["x-frame-options"]).toBe("DENY");
    expect(headers["x-content-type-options"]).toBe("nosniff");
    expect(headers["referrer-policy"]).toBe("no-referrer");
    expect(headers["cache-control"]).toContain("no-store");
    for (const rule of [
      "default-src 'self'",
      "frame-ancestors 'none'",
      "connect-src 'self'",
      "form-action 'self'",
    ]) {
      expect(headers["content-security-policy"]).toContain(rule);
    }
    expect(headers["strict-transport-security"]).toBeUndefined();
  }
  await expect(page).toHaveURL(/login$/);
  await button("Create profile").click();
  await field("First name").fill("Priya");
  await field("Email").fill(email);
  await field("Password").fill(password);
  await button("Register").click();
  await expect(page.getByText(/Registered/)).toBeVisible();
  const loginResponse = page.waitForResponse(
    (r) =>
      r.url().endsWith("/api/v1/auth/login") && r.request().method() === "POST",
  );
  await login();
  expect((await loginResponse).headers()["cache-control"]).toContain(
    "no-store",
  );
  expect(
    await page.evaluate(() => localStorage.length + sessionStorage.length),
  ).toBe(0);
  expect((await page.context().cookies()).length).toBe(0);
  await page.reload();
  await expect(page).toHaveURL(/login$/);
  await login();
  await link("Set up account").click();
  await expect(page.getByText(email)).toBeVisible();
  await button("Create CASH account").click();
  await button("Confirm Create CASH account").click();
  await expect(page.getByText("Selected", { exact: true })).toBeVisible();
  await link("Wallet").click();
  await field("Amount (INR)").fill("10000");
  await button("Review deposit").click();
  await button("Confirm Deposit").click();
  await expect(page.locator(".funds")).toContainText("₹10,000.00");
  await page.setViewportSize({ width: 390, height: 844 });
  await button("Withdraw").click();
  await field("Amount (INR)").fill("100");
  await button("Review withdraw").click();
  await button("Confirm Withdraw").click();
  await expect(page.locator(".funds")).toContainText("₹9,900.00");
  await button("Navigation").click();
  await expect(link("Market watch")).toBeVisible();
  await page.setViewportSize({ width: 1280, height: 800 });
  await link("Market watch").click();
  await field("Symbol or company").fill("TCS");
  await button("Search").click();
  await page.getByRole("link", { name: /TCS/ }).click();
  await expect(page.getByText(/SIMULATED · AVAILABLE/)).toBeVisible();
  const prepare = async () => {
    await field("Quantity").fill("2");
    await field("Limit price (INR)").fill("100.0001");
    await button("Review BUY LIMIT").click();
    await expect(page.getByRole("dialog")).toContainText("₹200.0002");
    await button("Confirm BUY LIMIT").click();
  };
  await prepare();
  await expect(page.getByRole("heading", { name: /Order #/ })).toBeVisible();
  await link("Orders").click();
  await page
    .getByRole("link", { name: /^#\d+$/ })
    .first()
    .click();
  await button("Cancel order").click();
  await button("Confirm Cancel order").click();
  await expect(page.locator("section .badge")).toHaveText("CANCELLED");
  await link("Portfolio").click();
  await expect(page.getByText("COMPLETE")).toBeVisible();
  await expect(page.getByText("No records to show.")).toBeVisible();
  await link("Market watch").click();
  await page.getByRole("link", { name: /TCS/ }).click();
  let posts = 0;
  await page.route("**/api/v1/orders", (route) => {
    posts++;
    return route.abort();
  });
  await prepare();
  await expect(page.getByText("Outcome uncertain")).toBeVisible();
  await link("Orders").click();
  await expect(page.getByText("CANCELLED", { exact: true })).toBeVisible();
  expect(posts).toBe(1);
  await button("Sign out").click();
  await page.goto("/wallet");
  await expect(page).toHaveURL(/login$/);
  await login();
  await page.route("**/api/v1/trades/**", (route) =>
    route.fulfill({ status: 401, json: { status: 401 } }),
  );
  await link("Trades").click();
  await expect(page.getByText(/Session expired/)).toBeVisible();
  expect(leaked).toBe(false);
  await expect(page).toHaveURL(/login$/);
});
