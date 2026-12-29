import { parse, stringify, LosslessNumber } from "lossless-json";
import Decimal from "decimal.js";
import { z } from "zod";
import { useQuery } from "@tanstack/react-query";
import { createContext, useContext } from "react";

export type Profile = {
  id: string;
  firstName: string;
  lastName: string | null;
  email: string;
};
export type Account = {
  id: string;
  accountNumber: string;
  status: string;
  accountType: string;
  availableBalance: string;
  blockedBalance: string;
};
export type Transaction = {
  id: string;
  type: string;
  amount: string;
  balanceAfter: string;
  status: string;
  createdAt: string;
};
export type Instrument = {
  id: string;
  symbol: string;
  name: string;
  instrumentType: string;
  status: string;
  currentPrice: string | null;
};
export type Quote = {
  symbol: string;
  price: string | null;
  quoteStatus: string;
  priceSource: string;
  instrumentStatus: string;
};
export type Order = {
  id: string;
  accountId: string;
  instrumentId: string;
  orderSide: string;
  orderType: string;
  quantity: string;
  price: string;
  filledQuantity: string;
  remainingQuantity: string;
  committedUnsettledQuantity: string;
  cancelledQuantity: string;
  status: string;
};
export type Trade = {
  id: string;
  orderId: string;
  side: string;
  instrumentId: string;
  quantity: string;
  price: string;
  totalAmount: string;
  executedAt: string;
  status: string;
  settlementStatus: string;
};
type ValueFields = {
  investedCost: string;
  simulatedMarketValue: string | null;
  unrealizedPnL: string | null;
  unrealizedPnLPercentage: string | null;
};
export type Summary = ValueFields & {
  positionCount: string;
  distinctInstrumentCount: string;
  valuedPositionCount: string;
  valuedInvestedCost: string;
  unvaluedInvestedCost: string;
  valuationStatus: string;
};
export type Position = ValueFields & {
  accountId: string;
  instrumentId: string;
  symbol: string;
  totalQuantity: string;
  availableQuantity: string;
  blockedQuantity: string;
  averagePrice: string;
  currentPrice: string | null;
  quoteStatus: string;
};
export type Page<T> = { content: T[]; totalPages: string };
export type Holdings = { content: Position[]; hasNext: boolean };
export const eligible = (a: Account) =>
  a.accountType === "CASH" && a.status === "ACTIVE";
export const positive = z
  .string()
  .regex(
    /^(?:0|[1-9]\d{0,14})(?:\.\d{1,4})?$/,
    "Use a plain number with up to 15 whole and 4 decimal digits.",
  )
  .refine((v) => /[1-9]/.test(v), "Enter an amount greater than zero.");
const Exact = Decimal.clone({ precision: 48 });
export function gross(q: string, p: string) {
  return new Exact(q).mul(p);
}
export function format(
  value: string | null,
  kind: "₹" | "%" | "" = "₹",
  signed = false,
) {
  if (value == null) return "Unavailable";
  const d = new Exact(value);
  const [whole, fraction = ""] = d.abs().toFixed().split(".");
  const grouped = BigInt(whole).toLocaleString("en-IN");
  const digits = fraction.padEnd(kind === "₹" ? 2 : 0, "0");
  const sign = d.lt(0) ? "−" : signed && d.gt(0) ? "+" : "";
  return (
    sign +
    (kind === "₹" ? kind : "") +
    grouped +
    (digits ? "." + digits : "") +
    (kind === "%" ? kind : "")
  );
}
export const units = (v: string) => format(v, "");
export const amount = (v: string) => new LosslessNumber(positive.parse(v));
export const identifier = (id: string) =>
  new LosslessNumber(
    z
      .string()
      .regex(/^[1-9][0-9]{0,18}$/)
      .parse(id),
  );
export const json = (v: object) => stringify(v)!;
export const symbolPath = z
  .string()
  .regex(/^[A-Za-z0-9][A-Za-z0-9.&_-]{0,29}$/);
export const canCancel = (o: Order) =>
  o.orderType === "LIMIT" &&
  [
    "PENDING",
    "MATCHING",
    "MATCHED_PENDING_SETTLEMENT",
    "PARTIALLY_FILLED",
  ].includes(o.status) &&
  new Exact(o.remainingQuantity).gt(0);

const messages: Record<number, string> = {
  400: "Check the submitted details.",
  401: "Invalid email or password.",
  403: "Access denied.",
  404: "Resource unavailable.",
  409: "Conflict with the current state. Check your details and refresh.",
  422: "This operation is outside the supported limits.",
  429: "Too many requests.",
  502: "Gateway connection failed.",
  503: "Service temporarily unavailable.",
  504: "Gateway timed out.",
};
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly retry = 0,
    id = "",
  ) {
    super(
      [
        status || "Offline",
        messages[status] ?? "Request failed. Check your connection.",
        retry ? "Try again in " + retry + " seconds." : "",
        id ? "Request " + id : "",
      ]
        .filter(Boolean)
        .join(" "),
    );
  }
}
const base = import.meta.env.VITE_GATEWAY_ORIGIN || "";
if (
  base &&
  !/^(https:\/\/[a-z0-9.-]+|http:\/\/(localhost|127\.0\.0\.1))(:\d+)?$/i.test(
    base,
  )
)
  throw Error("Invalid gateway origin");
export function client(token: string, expired: () => void) {
  return async function request<T>(
    path: string,
    opts: { body?: string; key?: string; signal?: AbortSignal } = {},
  ): Promise<T> {
    const headers = new Headers({
      Accept: "application/json, application/problem+json",
    });
    if (token) headers.set("Authorization", "Bearer " + token);
    if (opts.body) headers.set("Content-Type", "application/json");
    if (opts.key) headers.set("Idempotency-Key", opts.key);
    const timeout = AbortSignal.timeout(15000);
    try {
      const response = await fetch(base + "/api/v1/" + path, {
        method: opts.body === undefined ? "GET" : "POST",
        headers,
        body: opts.body,
        signal: opts.signal ? AbortSignal.any([opts.signal, timeout]) : timeout,
        credentials: "omit",
        redirect: "error",
        cache: "no-store",
      });
      if (!response.ok) {
        if (response.status === 401 && token) expired();
        const id = response.headers.get("X-Request-ID") || "";
        const after = response.headers.get("Retry-After");
        // Only display trusted local copy for ProblemDetail, never arbitrary upstream detail.
        throw new ApiError(
          response.status,
          after
            ? Math.max(
                0,
                /^\d+$/.test(after)
                  ? Number(after)
                  : Math.ceil((Date.parse(after) - Date.now()) / 1000),
              ) || 0
            : 0,
          /^[\w.-]{1,64}$/.test(id) ? id : "",
        );
      }
      return parse(await response.text(), undefined, (n) => n) as T;
    } catch (e) {
      if (e instanceof ApiError) throw e;
      throw new ApiError(timeout.aborted ? 504 : 0);
    }
  };
}
export const guest = client("", () => {});
export const Api = createContext(guest);
export function useRead<T>(path: string, enabled = true) {
  const request = useContext(Api);
  return useQuery({
    queryKey: [path],
    queryFn: ({ signal }) => request<T>(path, { signal }),
    enabled,
    staleTime: path.startsWith("instruments")
      ? Number(import.meta.env.VITE_MARKET_STALE_MS || 30000)
      : 10000,
  });
}
