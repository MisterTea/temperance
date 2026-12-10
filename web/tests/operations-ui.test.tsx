// @vitest-environment jsdom
// @vitest-environment-options {"url":"http://127.0.0.1:3000/"}
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { Operations } from "../src/components/operations";
import { Onboarding } from "../src/components/onboarding";
import { UsageCharts } from "../src/components/usage-charts";
import { GET, POST } from "../src/app/[...path]/route";

describe("Next.js catch-all route", () => {
  it("forwards GET and POST requests to the HTTP handler", async () => {
    const getRes = await GET(new Request("http://127.0.0.1:3000/api/health"), {
      params: Promise.resolve({ path: ["api", "health"] }),
    });
    expect(getRes.status).toBe(401);
    const postRes = await POST(
      new Request("http://127.0.0.1:3000/api/does-not-exist", {
        method: "POST",
      }),
      {
        params: Promise.resolve({ path: ["api", "does-not-exist"] }),
      },
    );
    expect(postRes.status).toBe(401);
  });
});

describe("Operations component", () => {
  beforeEach(() => {
    cleanup();
  });
  afterEach(() => {
    vi.restoreAllMocks();
  });

  function mockFetch(
    maintenance: Record<string, unknown>,
    readinessBody: Record<string, unknown>,
    extra?: (url: string, init?: RequestInit) => Response | Promise<Response> | undefined,
  ) {
    return vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
      const url = String(input);
      if (extra) {
        const res = await extra(url, init);
        if (res) return res;
      }
      if (url.includes("/api/maintenance")) {
        return new Response(JSON.stringify(maintenance), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      }
      if (url.includes("/api/readiness")) {
        return new Response(JSON.stringify(readinessBody), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      }
      return new Response(JSON.stringify({ ok: true }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    });
  }

  it("renders checks, email, recovery, and feeds in configured state and handles actions", async () => {
    const user = userEvent.setup();
    const createObjectURL = vi.fn(() => "blob:recovery");
    const revokeObjectURL = vi.fn();
    Object.defineProperty(URL, "createObjectURL", {
      value: createObjectURL,
      configurable: true,
    });
    Object.defineProperty(URL, "revokeObjectURL", {
      value: revokeObjectURL,
      configurable: true,
    });
    const clickSpy = vi
      .spyOn(HTMLAnchorElement.prototype, "click")
      .mockImplementation(() => {});

    mockFetch(
      {
        email: {
          configured: true,
          worker_enabled: false,
          pending: 2,
          failed: 1,
          last_sent_at: 1_700_000_000,
          error: "Temporary SMTP error",
        },
        recovery: {
          configured: true,
          last_backup_at: 1_700_000_100,
          error: "Disk nearly full",
        },
        feeds: {
          error: "One feed stale",
          feeds: [
            {
              category: "adult",
              count: 120,
              stale: false,
              attribution: "TestList",
              license: "MIT",
              error: "",
            },
            {
              category: "malware",
              count: 0,
              stale: true,
              attribution: "SecList",
              license: "CC0",
              error: "Timeout",
            },
          ],
        },
      },
      {
        checks: [
          { id: "database", state: "ok", message: "Database is readable." },
          { id: "reachability", state: "warning", message: "Check UDP." },
          { id: "gateway", state: "error", message: "Gateway stale." },
        ],
      },
      (url) => {
        if (url.includes("/api/notifications/test")) {
          return new Response(JSON.stringify({ ok: true }), {
            status: 200,
            headers: { "Content-Type": "application/json" },
          });
        }
        if (url.includes("/api/notifications/retry")) {
          return new Response(JSON.stringify({ retried: 1 }), {
            status: 200,
            headers: { "Content-Type": "application/json" },
          });
        }
        if (url.includes("/api/recovery")) {
          return new Response(JSON.stringify({ format: "temperance-recovery" }), {
            status: 200,
            headers: { "Content-Type": "application/json" },
          });
        }
        return undefined;
      },
    );

    render(<Operations />);
    expect(await screen.findByText(/Database is readable/)).toBeTruthy();
    expect(screen.getByText(/Ready:/)).toBeTruthy();
    expect(screen.getByText(/Check:/)).toBeTruthy();
    expect(screen.getByText(/Needs attention:/)).toBeTruthy();
    expect(screen.getByText(/Background email delivery is off/)).toBeTruthy();
    expect(screen.getByText(/Temporary SMTP error/)).toBeTruthy();
    expect(screen.getByText(/Disk nearly full/)).toBeTruthy();
    expect(screen.getByText(/One feed stale/)).toBeTruthy();
    expect(screen.getByText(/adult: 120 domains/)).toBeTruthy();
    expect(screen.getByText(/Stale or not yet downloaded/)).toBeTruthy();

    await user.click(screen.getByRole("button", { name: "Refresh server status" }));
    await user.click(screen.getByRole("button", { name: "Send test email" }));
    expect(
      await screen.findByText(/Test email accepted by your SMTP server/),
    ).toBeTruthy();

    await user.click(screen.getByRole("button", { name: "Retry failed email" }));
    expect(
      await screen.findByText(/1 failed email notices queued/),
    ).toBeTruthy();

    await user.click(
      screen.getByRole("button", { name: "Download encrypted recovery" }),
    );
    expect(
      await screen.findByText(/Encrypted recovery archive downloaded/),
    ).toBeTruthy();
    expect(createObjectURL).toHaveBeenCalled();
    expect(clickSpy).toHaveBeenCalled();
  });

  it("renders unconfigured state and handles readiness/recovery failures", async () => {
    const user = userEvent.setup();
    mockFetch(
      {
        email: {
          configured: false,
          worker_enabled: true,
          pending: 0,
          failed: 0,
          last_sent_at: null,
          error: null,
        },
        recovery: {
          configured: true,
          last_backup_at: null,
          error: null,
        },
        feeds: {
          error: null,
          feeds: [],
        },
      },
      { checks: [{ id: "db", state: "ok", message: "OK" }] },
      (url) => {
        if (url.includes("/api/recovery")) {
          return new Response(JSON.stringify({ error: "No passphrase" }), {
            status: 400,
            headers: { "Content-Type": "application/json" },
          });
        }
        return undefined;
      },
    );

    render(<Operations />);
    expect(await screen.findByText(/No automatic feeds configured/)).toBeTruthy();
    expect(screen.getAllByText(/none yet/).length).toBeGreaterThanOrEqual(2);

    await user.click(
      screen.getByRole("button", { name: "Download encrypted recovery" }),
    );
    expect((await screen.findByRole("alert")).textContent).toContain("No passphrase");
  });

  it("shows an error when readiness report is missing checks", async () => {
    mockFetch(
      {
        email: { configured: false, worker_enabled: false, pending: 0, failed: 0, last_sent_at: null, error: null },
        recovery: { configured: false, last_backup_at: null, error: null },
        feeds: { error: null, feeds: [] },
      },
      { error: "Readiness failed" },
    );

    render(<Operations />);
    expect((await screen.findByRole("alert")).textContent).toContain("Readiness failed");
  });

  it("handles non-Error rejections when loading operations status", async () => {
    vi.spyOn(globalThis, "fetch").mockRejectedValue("offline-string");
    render(<Operations />);
    expect((await screen.findByRole("alert")).textContent).toContain(
      "Could not load server status",
    );
  });
});

describe("Onboarding component", () => {
  beforeEach(() => {
    cleanup();
  });
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("walks through welcome, admin login, rules configuration, and finish", async () => {
    const user = userEvent.setup();
    const onAccountCreated = vi.fn(async () => {});
    const onDone = vi.fn();
    let loginAttempt = 0;

    vi.spyOn(globalThis, "fetch").mockImplementation(async (input) => {
      const url = String(input);
      if (url.includes("/v1/login")) {
        loginAttempt++;
        if (loginAttempt === 1) {
          return new Response(JSON.stringify({ error: "Wrong password" }), {
            status: 401,
            headers: { "Content-Type": "application/json" },
          });
        }
      }
      return new Response(JSON.stringify({ ok: true }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    });

    render(
      <Onboarding
        mode="account"
        onAccountCreated={onAccountCreated}
        onDone={onDone}
      />,
    );

    // Step 0 -> Step 1 -> Back -> Step 1
    await user.click(screen.getByRole("button", { name: "Get started" }));
    await user.click(screen.getByRole("button", { name: "Back" }));
    await user.click(screen.getByRole("button", { name: "Get started" }));

    // Failed login shows error
    await user.type(screen.getByLabelText(/Admin password/), "bad-pass");
    await user.click(screen.getByRole("button", { name: "Sign in" }));
    expect((await screen.findByRole("alert")).textContent).toContain("Wrong password");

    // Successful login advances to step 2
    await user.click(screen.getByRole("button", { name: "Sign in" }));
    await waitFor(() => expect(onAccountCreated).toHaveBeenCalled());
    expect(
      await screen.findByRole("heading", { name: /Starting rules/ }),
    ).toBeTruthy();

    // Switch age presets: Teen -> Adult -> Young child
    await user.click(screen.getByLabelText(/Teen/));
    await user.click(screen.getByLabelText(/Adult/));
    await user.click(screen.getByLabelText(/Young child/));

    // Toggle bedtime off and back on, edit times and limit
    const bedtimeCheckbox = screen.getByLabelText(/Enable bedtime rules/);
    await user.click(bedtimeCheckbox);
    expect(screen.getByText(/Bedtime rules are off/)).toBeTruthy();
    await user.click(bedtimeCheckbox);
    fireEvent.change(screen.getByLabelText("From"), { target: { value: "20:30" } });
    fireEvent.change(screen.getByLabelText("Until"), { target: { value: "06:30" } });
    fireEvent.change(screen.getByLabelText(/Daily network-minute limit/), {
      target: { value: "" },
    });
    fireEvent.change(screen.getByLabelText(/Daily network-minute limit/), {
      target: { value: "120" },
    });

    // Toggle optional category, SafeSearch, and games group
    const socialBox = screen.getByLabelText("Social media");
    await user.click(socialBox);
    await user.click(socialBox);
    await user.click(socialBox);

    const safeBox = screen.getByLabelText(/Enforce SafeSearch/);
    await user.click(safeBox);

    const gamesBox = screen.getByLabelText(/Share one time limit across games/);
    await user.click(gamesBox);
    await user.click(gamesBox);
    fireEvent.change(screen.getByLabelText(/Minutes per day for all games/), {
      target: { value: "30" },
    });

    // Fill username and client password and submit
    await user.type(screen.getByLabelText("Username"), "Avery");
    await user.type(screen.getByLabelText("Client password"), "good-password-123");
    await user.click(screen.getByRole("button", { name: "Save rules" }));

    // Step 3: finish via Go to dashboard and Add a device
    expect(await screen.findByRole("heading", { name: /avery’s rules are ready/i })).toBeTruthy();
    await user.click(screen.getByRole("button", { name: "Go to dashboard" }));
    await waitFor(() => expect(onDone).toHaveBeenCalledWith("overview"));
    await user.click(screen.getByRole("button", { name: "Add a device" }));
    await waitFor(() => expect(onDone).toHaveBeenCalledWith("devices"));
  });

  it("supports starting in rules mode and skipping setup", async () => {
    const user = userEvent.setup();
    const onDone = vi.fn();
    vi.spyOn(globalThis, "fetch").mockResolvedValue(
      new Response(JSON.stringify({ ok: true }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      }),
    );

    render(
      <Onboarding
        mode="rules"
        onAccountCreated={async () => {}}
        onDone={onDone}
      />,
    );
    await user.click(screen.getByRole("button", { name: "Skip for now" }));
    await waitFor(() => expect(onDone).toHaveBeenCalledWith("overview"));
  });
});

describe("UsageCharts component", () => {
  beforeEach(() => cleanup());
  it("renders multi-domain pie, grouped other slice, hourly line chart, and empty states", () => {
    const hours = Array.from({ length: 24 }, (_, h) => (h === 10 ? 30 : h === 12 ? 15 : 0));
    const { rerender } = render(
      <UsageCharts
        days={[
          {
            day: "2026-06-15",
            hours,
            profiles: {
              "1": {
                total: 45,
                "site:youtube.com": 30,
                "site:roblox.com": 10,
                "site:a.com": 1,
                "site:b.com": 1,
                "site:c.com": 1,
                "site:d.com": 2,
              },
            },
          },
        ]}
        start="2026-06-15"
        end="2026-06-15"
        now={{ day: "2026-06-15", hour: 15 }}
      />,
    );
    expect(screen.getByRole("img", { name: /youtube\.com 30 minutes/ })).toBeTruthy();
    expect(screen.getByText(/grouped as Other/)).toBeTruthy();

    // Multi-day range with no domains
    rerender(
      <UsageCharts
        days={[
          { day: "2026-06-13", hours, profiles: { "1": { total: 45 } } },
          { day: "2026-06-15", hours, profiles: { "1": { total: 45 } } },
        ]}
        start="2026-06-10"
        end="2026-06-15"
        now={{ day: "2026-06-15", hour: 15 }}
      />,
    );
    expect(screen.getByText(/No domain activity/i)).toBeTruthy();

    // Single domain slice + 1-day range without now
    rerender(
      <UsageCharts
        days={[
          {
            day: "2026-06-15",
            hours: Array.from({ length: 24 }, (_, h) => (h === 0 ? 12 : h === 23 ? 8 : 0)),
            profiles: { "1": { total: 20, "site:khanacademy.org": 20 } },
          },
        ]}
        start="2026-06-15"
        end="2026-06-15"
      />,
    );
    expect(screen.getByRole("img", { name: /khanacademy\.org 20 minutes/ })).toBeTruthy();

    // Empty returns null
    const { container } = render(
      <UsageCharts days={[]} start="2026-06-15" end="2026-06-15" />,
    );
    expect(container.firstChild).toBeNull();
  });
});
