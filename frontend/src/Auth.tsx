import { useState } from "react";
import { useForm } from "react-hook-form";
import { zodResolver } from "@hookform/resolvers/zod";
import { z } from "zod";
import { ArrowRight, ShieldCheck } from "lucide-react";
import { Logo } from "./ui";
import { client, guest, json, type Profile } from "./api";

export type Session = {
  profile: Profile;
  request: typeof guest;
  expires: number;
};
const name = z
  .string()
  .trim()
  .max(100)
  .refine((s) => !s.includes("\0"), "Invalid name");
const schema = z.object({
  email: z.string().trim().email().max(150),
  password: z
    .string()
    .max(255)
    .refine((s) => !!s.trim(), "Enter your password"),
  firstName: name,
  lastName: name,
  phoneNumber: z
    .string()
    .max(20)
    .regex(
      /^(?:\+?[0-9]{7,20})?$/,
      "Enter 7–20 digits, optionally starting with +",
    ),
});
type Fields = z.infer<typeof schema>;
export function Auth({
  start,
  expire,
  expired,
}: {
  start: (s: Session) => void;
  expire: () => void;
  expired: boolean;
}) {
  const [signup, toggle] = useState(false);
  const [message, notify] = useState("");
  const {
    register,
    handleSubmit,
    reset,
    formState: { errors, isSubmitting },
  } = useForm<Fields>({
    defaultValues: { firstName: "", lastName: "", phoneNumber: "" },
    resolver: zodResolver(
      schema.superRefine((v, c) => {
        if (signup && !v.firstName)
          c.addIssue({
            code: "custom",
            path: ["firstName"],
            message: "Enter your first name",
          });
        if (signup && v.password.length < 8)
          c.addIssue({
            code: "custom",
            path: ["password"],
            message: "Use at least 8 characters",
          });
      }),
    ),
  });
  const submit = handleSubmit(async (v) => {
    notify("");
    try {
      if (signup) {
        await guest("users/register", {
          body: json({ ...v, phoneNumber: v.phoneNumber || undefined }),
        });
        reset({
          firstName: "",
          lastName: "",
          phoneNumber: "",
          email: v.email,
          password: "",
        });
        toggle(false);
        notify("Registered. Sign in to continue.");
        return;
      }
      const login = await guest<{
        accessToken: string;
        expiresIn: string;
        tokenType: string;
      }>("auth/login", {
        body: json({ email: v.email, password: v.password }),
      });
      const request = client(login.accessToken, expire);
      const expires = Date.now() + Number(login.expiresIn) * 1000;
      const profile = await request<Profile>("users/me");
      start({ request, profile, expires });
    } catch (e) {
      notify((e as Error).message);
    }
  });
  function field(
    key: keyof Fields,
    label: string,
    type = "text",
    auto?: string,
  ) {
    return (
      <label>
        {label}
        <input
          autoComplete={auto}
          type={type}
          {...register(key)}
          aria-invalid={!!errors[key]}
        />
        {errors[key] && <small role="alert">{errors[key].message}</small>}
      </label>
    );
  }
  return (
    <main className="auth">
      <div className="art">
        <Logo />
        <div>
          <span className="eyebrow">TRADING SIMULATOR</span>
          <h1>
            Practice trading.
            <br />
            Find your rhythm.
          </h1>
          <p>
            Explore instruments, place limit orders and track your portfolio
            with simulated funds.
          </p>
        </div>
        <svg viewBox="0 0 720 450" aria-hidden="true">
          {Array.from({ length: 54 }, (_, i) => (
            <path
              key={i}
              d={`M-20 ${140 + i * 4} C200 ${-90 + i * 9} 320 ${520 - i * 6} 750 ${32 + i * 5}`}
              fill="none"
              stroke={i % 8 === 0 ? "#d7fc8d" : "#b2abff"}
              opacity={0.35 + i / 110}
            />
          ))}
        </svg>
        <span className="disclaimer">
          <ShieldCheck /> Simulation only · No real money
        </span>
      </div>
      <div className="authBody">
        <form onSubmit={submit} noValidate>
          <Logo />
          <h1>{signup ? "Create your profile" : "Welcome back"}</h1>
          <p>
            {signup
              ? "Start with a free simulation profile."
              : "Sign in to your Orbit workspace."}
          </p>
          {expired && (
            <div role="alert">Session expired. Please sign in again.</div>
          )}
          {message && <p role="status">{message}</p>}
          {signup && (
            <>
              <div className="pair">
                {field("firstName", "First name", "text", "given-name")}
                {field(
                  "lastName",
                  "Last name (optional)",
                  "text",
                  "family-name",
                )}
              </div>
              {field("phoneNumber", "Phone (optional)", "tel", "tel")}
            </>
          )}
          {field("email", "Email", "email", "email")}
          {field(
            "password",
            "Password",
            "password",
            signup ? "new-password" : "current-password",
          )}
          <button disabled={isSubmitting}>
            {isSubmitting ? "Please wait…" : signup ? "Register" : "Sign in"}
            <ArrowRight />
          </button>
          <div className="center">
            {signup ? "Already registered?" : "New to Orbit?"}{" "}
            <button
              type="button"
              className="text"
              disabled={isSubmitting}
              onClick={() => {
                toggle(!signup);
                reset();
                notify("");
              }}
            >
              {signup ? "Sign in" : "Create profile"}
            </button>
          </div>
          <small>Simulated trading only. Reloading signs you out.</small>
        </form>
      </div>
    </main>
  );
}
