import { expect, test, type Page } from "@playwright/test";

const snapshot = {
  host: { applicationId: "e875436a-aa2b-4048-ab5c-94423981b416", revision: 12 },
  state: "READY",
  room: {
    context: { sessionId: "7e9064e4-20de-4c43-9a77-f745946a462d", generation: 3 },
    state: "LOBBY",
    players: [
      { playerId: "1", joinSequence: 1, name: "Player One", controller: true, spectator: false },
      { playerId: "2", joinSequence: 2, name: "观察者", controller: false, spectator: true },
    ],
  },
  problem: null,
};

const deploymentSnapshot = {
  host: { applicationId: "deploy-app", revision: 8 },
  localServer: { cluster: "main", server: "worker-b" },
  state: "READY",
  room: null,
  roomSpecs: ["games-0", "games-1", "lobby-0"],
  rooms: [
    {
      specId: "games-0", instance: "game-instance", cluster: "main", server: "worker-b",
      role: "GAME", state: "READY", phase: "LOBBY", admission: "OPEN",
      protocol: "official115", content: "vanilla-115", mode: null, pools: ["standard"],
      endpoint: { host: "127.0.0.1", port: 5130, query: null },
      occupied: 3, pending: 1, capacity: 10,
    },
    {
      specId: "lobby-0", instance: "lobby-instance", cluster: "main", server: "worker-b",
      role: "ENTRY", state: "READY", phase: null, admission: "OPEN",
      protocol: "official115", content: "vanilla-115", mode: "LOBBY", pools: [],
      endpoint: { host: "127.0.0.1", port: 5140, query: null },
      occupied: 0, pending: 0, capacity: 10,
    },
    {
      specId: "entry-0", instance: "remote-entry", cluster: "main", server: "worker-a",
      role: "ENTRY", state: "READY", phase: null, admission: "OPEN",
      protocol: "official115", content: "vanilla-115", mode: "REDIRECT", pools: [],
      endpoint: { host: "127.0.0.1", port: 5123, query: null },
      occupied: 0, pending: 0, capacity: 32,
    },
  ],
  problem: null,
  plugins: [],
};

async function login(page: Page): Promise<void> {
  await page.route("**/api/v1/status", async (route) => {
    await route.fulfill({ json: snapshot, headers: { "Cache-Control": "no-store" } });
  });
  await page.goto("/admin/index.html");
  await page.getByLabel("管理员访问令牌", { exact: true }).fill("test-token");
  await page.getByRole("button", { name: "连接服务器" }).click();
  await expect(page.getByRole("heading", { name: "服务器概览" })).toBeVisible();
}

function expectNoOverflow(width: number) {
  return async ({ page }: { page: Page }) => {
    await page.setViewportSize({ width, height: 1000 });
    await login(page);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    const headerBounds = await page.locator(".masthead-inner").boundingBox();
    expect(headerBounds).not.toBeNull();
    expect(headerBounds!.x).toBeGreaterThanOrEqual(0);
    expect(headerBounds!.x + headerBounds!.width).toBeLessThanOrEqual(width);
    if (width === 503) {
      const title = await page.locator("h1").boundingBox();
      expect(title!.height).toBeLessThan(24);
      expect(await page.locator(".dashboard-grid").evaluate((el) => getComputedStyle(el).gridTemplateColumns.split(" ").length)).toBe(1);
    }
    await page.screenshot({ path: `test-results/panel-${width}.png`, fullPage: true });
  };
}

test("desktop dashboard", expectNoOverflow(1440));
test("tablet dashboard", expectNoOverflow(768));
test("compact window dashboard", expectNoOverflow(520));
test("screenshot regression window", expectNoOverflow(503));
test("mobile dashboard", expectNoOverflow(390));
test("small mobile dashboard", expectNoOverflow(320));

test("mobile login and dark theme", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto("/admin/index.html");
  await page.getByRole("button", { name: "深色主题" }).click();
  await expect(page.locator("html")).toHaveAttribute("data-theme", "dark");
  await expect(page.locator("body")).toHaveCSS("background-color", "rgb(24, 25, 27)");
  await expect(page.getByRole("heading", { name: "连接到服务器" })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  await page.screenshot({ path: "test-results/login-mobile-dark.png", fullPage: true });
});

test("operation result and long content stay within the viewport", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  await page.route("**/api/v1/operations/**", async (route) => {
    await route.fulfill({ json: {
      id: { applicationId: snapshot.host.applicationId, sequence: 42 },
      action: { type: "RETURN_TO_LOBBY", delaySeconds: 30 },
      state: "COMPLETED",
      createdAt: "2026-10-25T01:02:03Z",
      updatedAt: "2026-10-25T01:02:33Z",
      failure: null,
      detail: "操作已完成",
    } });
  });
  await page.route("**/api/v1/room/return", async (route) => {
    await route.fulfill({ status: 202, json: { operationId: { applicationId: snapshot.host.applicationId, sequence: 42 } } });
  });
  await page.getByRole("button", { name: "返回大厅", exact: true }).click();
  await expect(page.getByRole("dialog")).toBeVisible();
  await page.getByRole("dialog").getByRole("button", { name: "返回大厅", exact: true }).click();
  await expect(page.locator("#operation-state")).toHaveText("已完成");
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  await page.screenshot({ path: "test-results/operation-mobile.png", fullPage: true });
});

test("destructive actions require confirmation and cancel sends nothing", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  await page.getByRole("button", { name: "深色主题" }).click();
  let requests = 0;
  await page.route("**/api/v1/room/close", async (route) => {
    requests += 1;
    await route.fulfill({ status: 202, json: { operationId: { applicationId: snapshot.host.applicationId, sequence: 43 } } });
  });
  await page.getByRole("button", { name: "关闭房间", exact: true }).click();
  await expect(page.getByRole("dialog")).toContainText("当前房间有 2 名玩家");
  await page.screenshot({ path: "test-results/confirm-mobile-dark.png", fullPage: true });
  const bounds = await page.getByRole("dialog").boundingBox();
  expect(bounds!.x).toBeGreaterThanOrEqual(0);
  expect(bounds!.x + bounds!.width).toBeLessThanOrEqual(390);
  await page.getByRole("button", { name: "取消", exact: true }).click();
  expect(requests).toBe(0);
  await expect(page.getByRole("dialog")).not.toBeVisible();
});

test("refresh feedback and stale data after disconnect", async ({ page }) => {
  await login(page);
  await page.unroute("**/api/v1/status");
  let fail = false;
  await page.route("**/api/v1/status", async (route) => {
    if (fail) await route.abort();
    else {
      await new Promise((resolve) => setTimeout(resolve, 150));
      await route.fulfill({ json: snapshot });
    }
  });
  await page.getByRole("button", { name: "刷新状态", exact: true }).click();
  await expect(page.locator("#refresh")).toHaveAttribute("aria-busy", "true");
  await expect(page.locator("#toast")).toBeVisible();
  await expect(page.locator("#toast-message")).toHaveText("状态已更新");
  await expect(page.locator("#toast-countdown")).toHaveText(/\d+ 秒/);
  await page.getByRole("button", { name: "关闭提示", exact: true }).click();
  await expect(page.locator("#toast")).toBeHidden();
  await expect(page.locator("#last-updated")).toContainText("更新于");
  fail = true;
  await page.getByRole("button", { name: "刷新状态", exact: true }).click();
  await expect(page.locator(".status-panel")).toHaveAttribute("data-stale", "true");
  await expect(page.locator("#last-updated")).toContainText("数据可能过期");
  await expect(page.locator("#application-id")).toHaveText(snapshot.host.applicationId);
});

test("empty room hides lobby controls and completed operation survives reload", async ({ page }) => {
  await page.route("**/api/v1/status", async (route) => route.fulfill({ json: { ...snapshot, room: null } }));
  await page.goto("/admin/index.html");
  await page.getByLabel("管理员访问令牌", { exact: true }).fill("test-token");
  await page.getByRole("button", { name: "连接服务器" }).click();
  await expect(page.locator("#application-id")).toHaveText(snapshot.host.applicationId);
  await expect(page.locator("#return-control")).toBeHidden();
  await page.evaluate((applicationId) => sessionStorage.setItem("tserver-admin-operation", JSON.stringify({
    id: { applicationId, sequence: 42 },
    action: { type: "CLOSE_ROOM" }, state: "COMPLETED",
    createdAt: "2026-10-25T01:02:03Z", updatedAt: "2026-10-25T01:02:33Z",
    failure: null, detail: "房间已关闭",
  })), snapshot.host.applicationId);
  await page.reload();
  await expect(page.locator("#application-id")).toHaveText(snapshot.host.applicationId);
  await expect(page.locator("#operation-state")).toHaveText("已完成");
  await expect(page.locator("#operation")).toContainText("刷新页面之前");
});

test("deployment room resources show capacity and require confirmation", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.route("**/api/v1/status", async (route) => route.fulfill({ json: deploymentSnapshot }));
  let submitted: Record<string, unknown> | null = null;
  await page.route("**/api/v1/room/close", async (route) => {
    submitted = JSON.parse(route.request().postData() ?? "{}") as Record<string, unknown>;
    await route.fulfill({
      status: 202,
      json: { operationId: { applicationId: "deploy-app", sequence: 9 } },
    });
  });
  await page.route("**/api/v1/operations/**", async (route) => route.fulfill({ json: {
    id: { applicationId: "deploy-app", sequence: 9 },
    action: { type: "CLOSE_ROOM" },
    state: "COMPLETED",
    createdAt: "2026-10-29T08:00:00Z",
    updatedAt: "2026-10-29T08:00:01Z",
    failure: null,
    detail: null,
  } }));

  await page.goto("/admin/index.html");
  await page.getByLabel("管理员访问令牌", { exact: true }).fill("test-token");
  await page.getByRole("button", { name: "连接服务器" }).click();

  await expect(page.getByRole("heading", { name: "房间资源" })).toBeVisible();
  await expect(page.locator("#room-count")).toHaveText("3");
  const game = page.locator(".deployment-room").filter({ hasText: "games-0" });
  await expect(game).toContainText("4 / 10");
  await expect(game).toContainText("已占 3");
  await expect(game).toContainText("预留 1");
  const remote = page.locator(".deployment-room").filter({ hasText: "entry-0" });
  await expect(remote).toContainText("远端");
  await expect(remote).toContainText("由 worker-a 管理");
  await expect(remote.getByRole("button")).toHaveCount(0);
  await expect(page.getByRole("button", { name: "game-instance 排空" })).toBeEnabled();
  await page.screenshot({ path: "test-results/room-resources-1440.png", fullPage: true });

  await page.getByRole("button", { name: "game-instance 关闭" }).click();
  await expect(page.getByRole("dialog")).toContainText("当前房间有 3 名玩家");
  await page.getByRole("dialog").getByRole("button", { name: "关闭房间" }).click();
  await expect.poll(() => submitted).not.toBeNull();
  expect(submitted).toMatchObject({
    expectedHost: deploymentSnapshot.host,
    target: { cluster: "main", server: "worker-b", instance: "game-instance" },
    drain: false,
  });
  await expect(page.locator("#room-actions")).toBeHidden();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
});

test("deployment room resources remain usable on mobile", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.route("**/api/v1/status", async (route) => route.fulfill({ json: deploymentSnapshot }));
  await page.goto("/admin/index.html");
  await page.getByLabel("管理员访问令牌", { exact: true }).fill("test-token");
  await page.getByRole("button", { name: "连接服务器" }).click();
  await expect(page.getByRole("heading", { name: "房间资源" })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  const actions = page.locator(".deployment-room").first().locator(".deployment-room-actions");
  const bounds = await actions.boundingBox();
  expect(bounds).not.toBeNull();
  expect(bounds!.x).toBeGreaterThanOrEqual(0);
  expect(bounds!.x + bounds!.width).toBeLessThanOrEqual(390);
  await page.screenshot({ path: "test-results/room-resources-390.png", fullPage: true });
});

// Presentation checks only: no real server operations are submitted.
test("room summary uses localized badges and distinct action icons", async ({ page }) => {
  await page.setViewportSize({ width: 538, height: 1000 });
  await login(page);
  await expect(page.locator("#application-state")).toHaveText("运行正常");
  await expect(page.locator("#room-phase")).toHaveText("大厅中");
  await expect(page.locator("#room-phase svg")).toHaveAttribute("data-lucide", "door-open");
  await expect(page.locator("#room-primary-count")).toHaveText("2");
  await expect(page.locator("#room-secondary-count")).toHaveText("1");
  await expect(page.locator("#close svg")).toHaveAttribute("data-lucide", "power");
  await expect(page.locator("#restart svg")).toHaveAttribute("data-lucide", "hammer");
  await expect(page.locator("#refresh svg")).toHaveAttribute("data-lucide", "refresh-cw");
  await expect(page.locator("#restart")).toHaveAttribute("title", "关闭并重新创建房间；当前玩家需要重新连接");
  await expect(page.locator("#room-sample-note")).toBeHidden();
  await page.getByRole("button", { name: "深色主题" }).click();
  await page.screenshot({ path: "test-results/room-summary-538-dark.png", fullPage: true });
});

test("match summary keeps unit data and stale warning visible on mobile", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 1000 });
  await page.route("**/api/v1/status", async route => {
    await route.fulfill({ json: {
      ...snapshot,
      room: { ...snapshot.room, state: "IN_MATCH", sampleQuality: "STALE", unitSampleFailure: "单位快照暂不可确认",
        units: { tick: 720, sampledAt: "2026-11-08T06:00:00Z", count: 42, byOwner: [], byType: [] } },
    } });
  });
  await page.goto("/admin/index.html");
  await page.getByLabel("管理员访问令牌", { exact: true }).fill("test-token");
  await page.getByRole("button", { name: "连接服务器" }).click();
  await expect(page.locator("#room-phase")).toHaveText("对局中");
  await expect(page.locator("#room-phase svg")).toHaveAttribute("data-lucide", "swords");
  await expect(page.locator("#room-units-count")).toHaveText("42");
  await expect(page.locator("#room-tick")).toHaveText("720");
  await expect(page.locator("#room-sample-note")).toBeVisible();
  await expect(page.locator("#room-sample-note")).toContainText("成员快照已过期");
  await expect(page.locator("#room-sample-note")).toContainText("单位快照暂不可确认");
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
});
