import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { TestRepository, backend, mutate } from "../src/lib/database";
import { emptyState } from "../src/lib/model";
import { checks, readiness, supportBundle } from "../src/lib/readiness";
import { gatewayHealth } from "../src/lib/gateway-health";
import {
  accessPoint,
  homeNetwork,
  inNetwork,
  ipv4,
  nextHomeAddress,
  subnetMask,
} from "../src/lib/home-lan";
import {
  AuthError,
  adminSession,
  adoptClientUsernames,
  authenticate,
  clientNameDrift,
  clientUsername,
  createUser,
  deleteUser,
  hashPassword,
  updateUser,
  verifyAdminSession,
  verifyPassword,
} from "../src/lib/accounts";
import { bearer, secrets, trustedOrigin, validateKey } from "../src/lib/auth";
import { api } from "../src/components/api";
import {
  backupNow,
  maintenanceTick,
  startMaintenance,
} from "../src/lib/maintenance";
import { down as m001Down } from "../src/lib/migrations/001_state";
import { handle } from "../src/lib/http";
import * as service from "../src/lib/service";
import { profileSchema } from "../src/lib/policy";
import {
  configuredFeeds,
  downloadFeed,
  parseFeed,
  publicAddress,
} from "../src/lib/feeds";

const ADMIN = "a".repeat(48);
const GATEWAY = "g".repeat(48);

beforeEach(() => {
  vi.stubEnv("TEMPERANCE_ADMIN_TOKEN", ADMIN);
  vi.stubEnv("TEMPERANCE_ADMIN_PASSWORD", "");
  delete process.env.TEMPERANCE_ADMIN_PASSWORD;
  vi.stubEnv("TEMPERANCE_GATEWAY_TOKEN", GATEWAY);
  vi.stubEnv("TEMPERANCE_DATABASE_URL", "sqlite::memory:");
  vi.stubEnv("TEMPERANCE_TIMEZONE", "UTC");
  vi.stubEnv("TEMPERANCE_VPN_ENDPOINT", "vpn.example.net:51820");
  vi.stubEnv("TEMPERANCE_DATA_DIR", "");
  vi.stubEnv("TEMPERANCE_GATEWAY_LISTEN", "");
  vi.stubEnv("TEMPERANCE_BACKUP_PASSPHRASE", "");
  vi.stubEnv("TEMPERANCE_SMTP_HOST", "");
  vi.stubEnv("TEMPERANCE_FEEDS", "");
});

afterEach(() => {
  vi.unstubAllEnvs();
  vi.restoreAllMocks();
});

describe("readiness and supportBundle edge cases", () => {
  it("checks storage_access, database errors, policy_lease, subnet overlap, and supportBundle details", async () => {
    const dir = mkdtempSync(join(tmpdir(), "temperance-ready-"));
    try {
      const repo = new TestRepository();
      await mutate(repo, (s) => {
        s.gateway_seen = Math.floor(Date.now() / 1000);
        s.profiles.push({
          ...profileSchema.parse({ name: "alex", limit: 60 }),
          id: 1,
        });
        s.devices.push(
          {
            id: "d1",
            name: "Phone",
            profile_id: 1,
            public_key: "k1",
            ip: "10.77.0.2",
            token_hash: "h1",
            revoked: false,
            paused: false,
            managed: true,
            diagnostics: {
              at: 100,
              issues: [
                { code: "e1", severity: "error", message: "err", action: "fix" },
                { code: "w1", severity: "warning", message: "warn", action: "check" },
                { code: "i1", severity: "info", message: "info", action: "note" },
              ],
            },
          },
          {
            id: "d2",
            name: "Old",
            profile_id: 1,
            public_key: "k2",
            ip: "10.77.0.3",
            token_hash: "h2",
            revoked: true,
            paused: false,
            managed: true,
          },
        );
        s.requests.push({
          id: "r1",
          profile_id: 1,
          device_id: "d1",
          minutes: 15,
          message: "more time",
          status: "pending",
          at: 100,
        });
        s.maintenance = {
          mail: { initialized_at: 100, deliveries: [], last_error: "smtp down" },
          backup_at: 1234,
          backup_error: "disk",
          update: { status: "idle" } as never,
          feeds: { adult: { domains: [], error: "timeout" } as never },
        };
      });

      vi.stubEnv("TEMPERANCE_DATA_DIR", dir);
      vi.stubEnv("TEMPERANCE_GATEWAY_LISTEN", "127.0.0.1:51820");
      vi.stubEnv("TEMPERANCE_GATEWAY_LAN_NETWORKS", "10.77.0.0/24");
      gatewayHealth().applied_at = Date.now();
      expect(gatewayHealth().applied_at).toBeTruthy();

      const okReport = await readiness(repo);
      expect(okReport.checks.find((c) => c.id === "policy_lease")?.state).toBe("ok");
      expect(okReport.checks.find((c) => c.id === "subnet")?.state).toBe("error");

      vi.stubEnv("TEMPERANCE_DATA_DIR", join(dir, "missing-subdir"));
      const missingDirReport = await readiness(repo);
      expect(missingDirReport.checks.find((c) => c.id === "storage_access")?.state).toBe("error");

      const brokenRepo = {
        read: async () => {
          throw new Error("db down");
        },
        commit: async () => false,
      };
      const dbErr = await readiness(brokenRepo);
      expect(dbErr.ready).toBe(false);
      expect(dbErr.checks[0].id).toBe("database");

      const { state } = await repo.read();
      const bundle = supportBundle(state);
      expect(bundle.counts.active_devices).toBe(1);
      expect(bundle.counts.revoked_devices).toBe(1);
      expect(bundle.counts.pending_requests).toBe(1);
      expect(bundle.device_issues).toEqual({ error: 1, warning: 1, info: 1 });
      expect(bundle.maintenance.email_failed).toBe(true);
      expect(bundle.maintenance.backup_failed).toBe(true);
      expect(bundle.maintenance.feeds_failed).toBe(1);

      // Missing VPN endpoint branch
      vi.stubEnv("TEMPERANCE_VPN_ENDPOINT", "");
      expect(checks(state).find((c) => c.id === "endpoint")?.state).toBe("error");
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});

describe("home-lan edge cases", () => {
  it("validates access point specs, ipv4, masks, dns, and address exhaustion", () => {
    expect(accessPoint("")).toBeNull();
    expect(() => accessPoint("wlan0;192.168.50.1/24;ssid")).toThrow();
    expect(() => accessPoint("wlan0;192.168.50.1/24;ssid;short")).toThrow();
    expect(() => accessPoint("wlan0;192.168.50.1/31;ssid;longpassphrase")).toThrow();

    expect(ipv4("1.2.3")).toBeNull();
    expect(ipv4("1.2.3.256")).toBeNull();
    expect(ipv4("a.b.c.d")).toBeNull();
    expect(subnetMask(0)).toBe("0.0.0.0");
    expect(inNetwork("bad", "10.0.0.1", 24)).toBe(false);
    expect(inNetwork("10.0.0.2", "10.0.0.1", 33)).toBe(false);

    expect(
      homeNetwork({
        TEMPERANCE_GATEWAY_AP: "wlan0;192.168.50.1/24;Home;passphrase123",
        TEMPERANCE_GATEWAY_HOME_DNS: "off",
      })?.dns,
    ).toBe("");
    expect(
      homeNetwork({
        TEMPERANCE_GATEWAY_AP: "wlan0;192.168.50.1/24;Home;passphrase123",
        TEMPERANCE_GATEWAY_HOME_DNS: "0.0.0.0:53",
      })?.dns,
    ).toBe("192.168.50.1");
    expect(
      homeNetwork({
        TEMPERANCE_GATEWAY_AP: "wlan0;192.168.50.1/24;Home;passphrase123",
        TEMPERANCE_GATEWAY_HOME_DNS: "192.168.50.2:53",
      })?.dns,
    ).toBe("192.168.50.2");
    expect(
      homeNetwork({
        TEMPERANCE_GATEWAY_AP: "wlan0;192.168.50.1/24;Home;passphrase123",
        TEMPERANCE_GATEWAY_HOME_DNS: "not-an-ip:53",
      })?.dns,
    ).toBe("192.168.50.1");

    expect(nextHomeAddress({ gateway: "bad", prefix: 24 }, [])).toBeNull();
    expect(nextHomeAddress({ gateway: "192.168.50.1", prefix: 30 }, ["192.168.50.2"])).toBeNull();
  });
});

describe("accounts and auth edge cases", () => {
  it("validates password hashes, usernames, drift, user mutations, and auth helpers", async () => {
    expect(await verifyPassword("x", "bad$1000$aa$bb")).toBe(false);
    expect(await verifyPassword("x", "pbkdf2-sha256$50$aa$bb")).toBe(false);
    const validHash = await hashPassword("secret-pass", 1000);
    expect(await verifyPassword("secret-pass", validHash)).toBe(true);
    expect(await verifyPassword("wrong-pass", validHash)).toBe(false);

    expect(() => clientUsername("!")).toThrow();
    expect(clientUsername("  Alex_1 ")).toBe("alex_1");

    const state = emptyState();
    const u1 = await createUser(state, { username: "alex", password: "password1" });
    await expect(
      createUser(state, { username: "alex", password: "password1" }),
    ).rejects.toThrow(/taken/);
    await expect(
      createUser(state, { username: "sam", password: "password1", profile_id: 999 }),
    ).rejects.toThrow(/does not exist/);
    await expect(
      createUser(state, { username: "sam", password: "password1", profile_id: u1.profile_id }),
    ).rejects.toThrow(/already has a sign-in/);

    // Drift detection & adoption
    state.profiles[0].name = "Old Name";
    expect(clientNameDrift(state)).toBe(true);
    adoptClientUsernames(state);
    expect(state.profiles[0].name).toBe("alex");
    expect(clientNameDrift(state)).toBe(false);

    const u2 = await createUser(state, { username: "sam", password: "password2" });
    await expect(updateUser(state, { id: "missing", disabled: true })).rejects.toThrow();
    await expect(updateUser(state, { id: u2.id, username: "alex" })).rejects.toThrow(/taken/);
    await expect(updateUser(state, { id: u2.id, profile_id: u1.profile_id })).rejects.toThrow();

    await updateUser(state, { id: u2.id, username: "sammy", disabled: true });
    expect(u2.username).toBe("sammy");
    expect(await authenticate(state, "sammy", "password2")).toBeUndefined();
    expect(await authenticate(state, "unknown", "password2")).toBeUndefined();

    expect(() => deleteUser(state, "missing")).toThrow();
    deleteUser(state, u2.id);
    expect(state.users?.find((u) => u.id === u2.id)).toBeUndefined();

    // AuthError and verifyAdminSession edge cases
    const ae = new AuthError("invalid_token", "expired");
    expect(ae.code).toBe("invalid_token");
    expect(await verifyAdminSession("")).toBe(false);
    expect(await verifyAdminSession("bad.token")).toBe(false);
    expect(await verifyAdminSession("a1.1.deadbeef")).toBe(false);
    const validSess = await adminSession();
    expect(await verifyAdminSession(validSess)).toBe(true);
    expect(await verifyAdminSession(validSess.slice(0, -2) + "00")).toBe(false);

    // auth.ts edge cases
    expect(bearer(new Request("http://localhost/"))).toBe("");
    expect(trustedOrigin(new Request("http://localhost/"))).toBe(false);
    vi.stubEnv("TEMPERANCE_ADMIN_PASSWORD", "password-from-env");
    expect(secrets().admin).toBe("password-from-env");
    delete process.env.TEMPERANCE_ADMIN_PASSWORD;
    // api.ts fallback error & GET/POST
    vi.spyOn(globalThis, "fetch").mockResolvedValueOnce(
      new Response(JSON.stringify({}), { status: 500 }),
    );
    await expect(api("/api/fail")).rejects.toThrow("Request failed");

    // database.ts sqlite file URL & close
    expect(backend("sqlite::memory:")).toBe("sqlite");
    expect(backend("postgres://user:pass@localhost/db")).toBe("postgres");
    expect(backend("file:./test.sqlite3")).toBe("sqlite");
    expect(
      trustedOrigin(
        new Request("http://localhost/", {
          headers: { origin: "not-a-valid-url", host: "localhost" },
        }),
      ),
    ).toBe(false);
    expect(() => validateKey("not-a-key")).toThrow();
    vi.stubEnv("TEMPERANCE_ADMIN_TOKEN", "short");
    expect(() => secrets()).toThrow();
    expect(() => backend("ftp://example.com")).toThrow();
  });
});

describe("maintenance and migration edge cases", () => {
  it("handles gateway offline/online transitions, backup failures, and startMaintenance", async () => {
    const repo = new TestRepository();
    const now = Math.floor(Date.now() / 1000);
    await mutate(repo, (s) => {
      s.gateway_seen = now - 200;
    });
    await maintenanceTick(repo, now);
    expect((await repo.read()).state.maintenance?.gateway_offline).toBe(true);

    await mutate(repo, (s) => {
      s.gateway_seen = now;
    });
    await maintenanceTick(repo, now);
    expect((await repo.read()).state.maintenance?.gateway_offline).toBe(false);

    // backupNow fails without valid passphrase / sqlite file
    await expect(backupNow(repo)).rejects.toThrow(/Recovery backup failed/);
    expect((await repo.read()).state.maintenance?.backup_error).toBeTruthy();

    // startMaintenance catches repository failure without throwing
    const errSpy = vi.spyOn(console, "error").mockImplementation(() => {});
    const stop = startMaintenance(
      {
        read: async () => {
          throw new Error("boom");
        },
        commit: async () => false,
      },
      60_000,
    );
    await new Promise((r) => setTimeout(r, 20));
    stop();
    expect(errSpy).toHaveBeenCalled();

    // Migration 001 down drops table
    const execute = vi.fn(async () => {});
    const dropTable = vi.fn(() => ({ execute }));
    await m001Down({ schema: { dropTable } } as never);
    expect(dropTable).toHaveBeenCalledWith("temperance_state");
  });
});

describe("http route and import validation edge cases", () => {
  const adminHeaders = {
    Authorization: "Bearer " + ADMIN,
    "Content-Type": "application/json",
  };
  const post = (repo: TestRepository, path: string, body: unknown) =>
    handle(
      new Request("http://localhost/" + path, {
        method: "POST",
        headers: adminHeaders,
        body: JSON.stringify(body),
      }),
      path,
      repo,
    );

  it("handles body limits, invalid dates, CSV escaping, https cookies, and 409/503 error branches", async () => {
    const repo = new TestRepository();

    // Oversized content-length and oversized streamed body and empty body
    expect(
      (
        await handle(
          new Request("http://localhost/api/profiles", {
            method: "POST",
            headers: { ...adminHeaders, "content-length": "2000000" },
            body: "{}",
          }),
          "api/profiles",
          repo,
        )
      ).status,
    ).toBe(413);
    expect(
      (
        await handle(
          new Request("http://localhost/api/profiles", {
            method: "POST",
            headers: adminHeaders,
            body: "x".repeat(1_050_000),
          }),
          "api/profiles",
          repo,
        )
      ).status,
    ).toBe(413);
    expect(
      (
        await handle(
          new Request("http://localhost/api/profiles", {
            method: "POST",
            headers: adminHeaders,
          }),
          "api/profiles",
          repo,
        )
      ).status,
    ).toBe(400);

    // Invalid history date & CSV export with formula-like domain
    expect(
      (
        await handle(
          new Request("http://localhost/api/history?start=not-a-date", {
            headers: adminHeaders,
          }),
          "api/history",
          repo,
        )
      ).status,
    ).toBe(400);

    const now = Math.floor(Date.now() / 1000);
    await mutate(repo, (s) => {
      s.history.push({
        id: "hist-1",
        at: now,
        profile_id: 1,
        device_id: "d1",
        domain: "=cmd.example",
        blocked: true,
        reason: "category",
        category: "ads",
      });
    });
    const csvRes = await handle(
      new Request(
        "http://localhost/api/history?profile_id=1&device_id=d1&blocked=true&format=csv",
        { headers: adminHeaders },
      ),
      "api/history",
      repo,
    );
    expect(csvRes.status).toBe(200);
    expect(await csvRes.text()).toContain("'=cmd.example");

    // Notification retry/test/recovery 409 branches
    expect((await post(repo, "api/notifications/retry", {})).status).toBe(409);
    expect((await post(repo, "api/notifications/test", {})).status).toBe(409);
    expect((await post(repo, "api/recovery", {})).status).toBe(409);

    // HTTPS origin sets Secure cookie on login
    vi.stubEnv("TEMPERANCE_PUBLIC_URL", "https://localhost");
    const loginRes = await handle(
      new Request("https://localhost/v1/login", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Origin: "https://localhost",
        },
        body: JSON.stringify({ password: ADMIN }),
      }),
      "v1/login",
      repo,
    );
    expect(loginRes.status).toBe(200);
    expect(loginRes.headers.get("set-cookie")).toContain("Secure");

    // Database error maps to 503
    const errSpy = vi.spyOn(console, "error").mockImplementation(() => {});
    const brokenRepo = {
      read: async () => {
        throw new Error("SQL connection lost");
      },
      commit: async () => false,
    };
    expect(
      (
        await handle(
          new Request("http://localhost/api/state", { headers: adminHeaders }),
          "api/state",
          brokenRepo,
        )
      ).status,
    ).toBe(503);
    expect(errSpy).toHaveBeenCalled();
  });

  it("rejects malformed backup imports on every integrity check", async () => {
    const repo = new TestRepository();
    const baseState = () => ({
      ...emptyState(),
      version: 2,
      nextProfileId: 2,
      profiles: [
        {
          id: 1,
          name: "alex",
          limit: 60,
          categories: [],
          blocked: [],
          allowed: [],
          free: [],
          app_limits: [],
          schedules: [],
          safe_search: false,
          youtube_restricted: false,
          filter_level: "kid",
          strict: false,
        },
      ],
    });
    const imp = (state: unknown) =>
      post(repo, "api/import", { format: "temperance", schema: 2, state });

    // Invalid profile IDs (nextProfileId too low)
    expect((await imp({ ...baseState(), nextProfileId: 1 })).status).toBe(400);

    // Duplicate backup users
    const userA = {
      id: "u1",
      username: "alex",
      password_hash: "h",
      profile_id: 1,
      role: "user",
      session_version: 1,
      created_at: 1,
      failed_logins: 0,
    };
    expect(
      (await imp({ ...baseState(), users: [userA, { ...userA, id: "u2" }] }))
        .status,
    ).toBe(400);

    // Invalid backup user profile
    expect(
      (await imp({ ...baseState(), users: [{ ...userA, profile_id: 99 }] }))
        .status,
    ).toBe(400);

    // Invalid backup device user
    const devA = {
      id: "d1",
      name: "Phone",
      profile_id: 1,
      public_key: "A".repeat(43) + "=",
      ip: "10.77.0.2",
      token_hash: "h",
      revoked: false,
      created_at: 1,
      user_id: "missing-user",
    };
    expect((await imp({ ...baseState(), devices: [devA] })).status).toBe(400);

    // Duplicate backup devices
    const goodDev = { ...devA, user_id: undefined };
    expect(
      (await imp({ ...baseState(), devices: [goodDev, { ...goodDev, id: "d2" }] }))
        .status,
    ).toBe(400);

    // Invalid backup device address (.1) and profile (99)
    expect(
      (await imp({ ...baseState(), devices: [{ ...goodDev, ip: "10.77.0.1" }] }))
        .status,
    ).toBe(400);
    expect(
      (await imp({ ...baseState(), devices: [{ ...goodDev, profile_id: 99 }] }))
        .status,
    ).toBe(400);

    // Invalid backup code, reward, and home_profile_id
    expect(
      (
        await imp({
          ...baseState(),
          codes: [{ hash: "h", profile_id: 99, expires_at: 100 }],
        })
      ).status,
    ).toBe(400);
    expect(
      (
        await imp({
          ...baseState(),
          rewards: [{ id: "r1", profile_id: 99, day: "2026-01-01", minutes: 10, reason: "x", at: 1 }],
        })
      ).status,
    ).toBe(400);
    expect((await imp({ ...baseState(), home_profile_id: 99 })).status).toBe(400);
  });
});

describe("service edge cases", () => {
  const mkProfile = (id = 1, name = "alex") => ({
    ...profileSchema.parse({ name, limit: 60 }),
    id,
  });

  it("covers home device, saveDevice, revokeDevice, clientState, account, reward, and vpnEndpoint branches", () => {
    const state = emptyState();
    state.profiles.push(mkProfile(1, "alex"), mkProfile(2, "sam"));
    state.nextProfileId = 3;

    // addHomeDevice without AP
    expect(() =>
      service.addHomeDevice(state, { name: "TV", profile_id: 1 }),
    ).toThrow(/access point/);

    // addHomeDevice with /30 AP (only 1 usable host: .2)
    vi.stubEnv("TEMPERANCE_GATEWAY_AP", "wlan0;192.168.50.1/30;Home;passphrase123");
    expect(() =>
      service.addHomeDevice(state, { name: "TV", profile_id: 1, ip: "8.8.8.8" }),
    ).toThrow(/private IPv4/);
    expect(() =>
      service.addHomeDevice(state, { name: "TV", profile_id: 1, ip: "192.168.50.1" }),
    ).toThrow(/other than/);
    expect(() =>
      service.addHomeDevice(state, { name: "TV", profile_id: 1, ip: "10.0.0.5" }),
    ).toThrow(/192\.168\.50\.1\/30/);
    service.addHomeDevice(state, { name: "TV", profile_id: 1 });
    expect(() =>
      service.addHomeDevice(state, { name: "TV2", profile_id: 1, ip: "192.168.50.2" }),
    ).toThrow(/already uses/);
    expect(() =>
      service.addHomeDevice(state, { name: "TV2", profile_id: 1 }),
    ).toThrow(/no free addresses/);

    // saveDevice and revokeDevice edge cases
    expect(() =>
      service.saveDevice(state, { ip: "10.77.0.99", name: "X", profile_id: 1 }),
    ).toThrow(/Enroll a VPN device/);
    expect(() => service.revokeDevice(state, "10.77.0.99")).toThrow(/does not exist/);

    state.users = [
      {
        id: "u1",
        username: "alex",
        password_hash: "h",
        profile_id: 1,
        role: "user",
        session_version: 1,
        created_at: 1,
        failed_logins: 0,
      },
    ];
    state.devices.push(
      {
        id: "adm1",
        name: "Admin Laptop",
        profile_id: 0,
        admin: true,
        public_key: "A".repeat(43) + "=",
        ip: "10.77.0.2",
        token_hash: "h",
        revoked: false,
        paused: false,
        managed: true,
      },
      {
        id: "kid1",
        name: "Kid Phone",
        profile_id: 1,
        user_id: "u1",
        public_key: "B".repeat(43) + "=",
        ip: "10.77.0.3",
        token_hash: "h",
        revoked: false,
        paused: true,
        managed: false,
      },
    );
    expect(() =>
      service.saveDevice(state, { ip: "10.77.0.2", name: "Admin", profile_id: 1 }),
    ).toThrow(/stays an admin/);
    expect(() =>
      service.saveDevice(state, { ip: "10.77.0.3", name: "Kid", profile_id: 0 }),
    ).toThrow(/stays with that client/);
    expect(() =>
      service.saveDevice(state, { ip: "10.77.0.3", name: "Kid", profile_id: 2 }),
    ).toThrow(/follows the client/);
    service.saveDevice(state, { ip: "10.77.0.2", name: "Admin Renamed", profile_id: 0 });
    service.saveDevice(state, { ip: "192.168.50.2", name: "Living Room TV", profile_id: 1 });

    // clientState branches: unmanaged, device pause, bedtime disabled
    vi.stubEnv("TEMPERANCE_VPN_PUBLIC_KEY", "B".repeat(43) + "=");
    const kidDev = state.devices.find((d) => d.id === "kid1")!;
    state.profiles[0].bedtime.enabled = false;
    expect(service.clientState(state, kidDev).status.reason).toBe("unmanaged");
    kidDev.managed = true;
    expect(service.clientState(state, kidDev).status.reason).toBe("device pause");

    // account branches: admin device, unmanaged device, out-of-window minute, bad bucket, history filtering
    const nowSec = Math.floor(Date.now() / 1000);
    const nowMin = Math.floor(nowSec / 60);
    service.account(state, {
      activity: [
        { device_id: "missing", minute: nowMin, buckets: ["total"] },
        { device_id: "adm1", minute: nowMin, buckets: ["total"] },
      ],
      history: [
        { id: "h1", device_id: "adm1", at: nowSec, domain: "example.com", blocked: false, reason: "allowed", category: "" },
        { id: "h2", device_id: "kid1", at: nowSec - 999 * 86400, domain: "old.com", blocked: false, reason: "allowed", category: "" },
        { id: "h3", device_id: "kid1", at: nowSec, domain: "", blocked: false, reason: "allowed", category: "" },
      ],
    });
    expect(() =>
      service.account(state, {
        activity: [{ device_id: "kid1", minute: nowMin + 500, buckets: ["total"] }],
        history: [],
      }),
    ).toThrow(/outside recovery window/);
    expect(() =>
      service.account(state, {
        activity: [{ device_id: "kid1", minute: nowMin, buckets: ["BAD BUCKET!"] }],
        history: [],
      }),
    ).toThrow(/Invalid usage bucket/);

    // reward validation branches
    expect(() =>
      service.reward(state, { profile_id: 1, kind: "extra_time" }),
    ).toThrow(/reward minutes/);
    expect(() =>
      service.reward(state, { profile_id: 1, kind: "late_bedtime" }),
    ).toThrow(/new bedtime/);
    expect(() =>
      service.reward(state, { profile_id: 1, kind: "skip_window", window_id: "nope" }),
    ).toThrow(/schedule to skip/);

    // vpnEndpoint validation
    expect(() => service.vpnEndpoint("not-valid")).toThrow();
    expect(() => service.vpnEndpoint("999.0.0.1:51820")).toThrow();
    expect(() => service.vpnEndpoint("vpn.example.net:0")).toThrow();
    expect(service.vpnEndpoint("192.0.2.1:51820")).toBe("192.0.2.1:51820");
  });
});

describe("feeds edge cases", () => {
  it("validates publicAddress ranges, configuredFeeds, downloadFeed URL checks, and parseFeed limits", async () => {
    for (const bad of [
      "not-an-ip",
      "1.2.3.256",
      "0.1.2.3",
      "10.0.0.1",
      "127.0.0.1",
      "224.0.0.1",
      "100.64.0.1",
      "169.254.1.1",
      "172.16.0.1",
      "192.168.1.1",
      "192.0.0.1",
      "192.0.2.1",
      "192.88.99.1",
      "198.18.0.1",
      "198.19.0.1",
      "198.51.100.1",
      "203.0.113.1",
    ]) {
      expect(publicAddress(bad), bad).toBe(false);
    }
    expect(publicAddress("1.1.1.1")).toBe(true);

    vi.stubEnv(
      "TEMPERANCE_FEEDS",
      JSON.stringify([
        { category: "ads", url: "https://example.com/a.txt", attribution: "A", license: "MIT" },
        { category: "ads", url: "https://example.com/b.txt", attribution: "B", license: "MIT" },
      ]),
    );
    expect(() => configuredFeeds()).toThrow(/Only one automatic feed/);

    vi.stubEnv(
      "TEMPERANCE_FEEDS",
      JSON.stringify([
        { category: "ads", url: "https://user:pass@example.com/a.txt", attribution: "A", license: "MIT" },
      ]),
    );
    expect(() => configuredFeeds()).toThrow();

    await expect(downloadFeed("http://example.com/a.txt")).rejects.toThrow(/HTTPS/);
    await expect(downloadFeed("https://example.com:8443/a.txt")).rejects.toThrow(/HTTPS/);
    await expect(downloadFeed("https://u:p@example.com/a.txt")).rejects.toThrow(/HTTPS/);

    expect(() => parseFeed("a".repeat(2 * 1024 * 1024 + 10))).toThrow(/2 MiB/);
    const many = Array.from({ length: 20001 }, (_, i) => `d${i}.example.com`).join("\n");
    expect(() => parseFeed(many)).toThrow(/20,000/);
  });
});
