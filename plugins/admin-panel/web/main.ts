import {
  Activity, ArrowRight, Boxes, CircleCheck, CircleHelp, CornerUpLeft, DoorClosed, DoorOpen,
  Eye, EyeOff, Gamepad2, Hammer, Inbox, ListTree, LoaderCircle, LogOut, Moon, Plus, Power,
  RefreshCw, SlidersHorizontal, Sun, Swords, Terminal, TriangleAlert, Users, X, createIcons,
} from "lucide";
import { ApiError, getOperation, getStatus, submitRoomAction } from "./api";
import type { Operation, OperationId, Snapshot } from "./model";
import { PanelView } from "./view";

const icons = {
  Activity, ArrowRight, Boxes, CircleCheck, CircleHelp, CornerUpLeft, DoorClosed, DoorOpen,
  Eye, EyeOff, Gamepad2, Hammer, Inbox, ListTree, LoaderCircle, LogOut, Moon, Plus, Power,
  RefreshCw, SlidersHorizontal, Sun, Swords, Terminal, TriangleAlert, Users, X,
};

function paintIcons(): void {
  createIcons({ icons, attrs: { "aria-hidden": "true" } });
}

class StaleRequest extends Error {
  constructor() {
    super("stale request");
    this.name = "StaleRequest";
  }
}

interface PanelState {
  token: string;
  connected: boolean;
  status: Snapshot | null;
  applicationId: string | null;
  statusSeq: number;
  epoch: number;
  pollSeq: number;
  pollTimer: number | null;
  actionPending: boolean;
}

const OBSERVATION_GRACE_MS = 120000;
const TERMINAL_STATES = ["COMPLETED", "FAILED", "CANCELLED", "UNKNOWN"];
const TOKEN_STORE_KEY = "tserver-admin-token";
const OPERATION_STORE_KEY = "tserver-admin-operation";
const view = new PanelView();
const state: PanelState = {
  token: "",
  connected: false,
  status: null,
  applicationId: null,
  statusSeq: 0,
  epoch: 0,
  pollSeq: 0,
  pollTimer: null,
  actionPending: false,
};

function tokenStore(): Storage | null {
  try {
    return window.sessionStorage;
  } catch {
    return null;
  }
}

function readSavedToken(): string {
  try {
    return tokenStore()?.getItem(TOKEN_STORE_KEY) ?? "";
  } catch {
    return "";
  }
}

function rememberToken(token: string): void {
  try {
    if (token) tokenStore()?.setItem(TOKEN_STORE_KEY, token);
    else tokenStore()?.removeItem(TOKEN_STORE_KEY);
  } catch {
    // The current session still works when browser storage is unavailable.
  }
}

function rememberOperation(operation: Operation): void {
  try {
    tokenStore()?.setItem(OPERATION_STORE_KEY, JSON.stringify(operation));
  } catch {
    // Operation recovery is optional when session storage is unavailable.
  }
}

function clearRememberedOperation(): void {
  try {
    tokenStore()?.removeItem(OPERATION_STORE_KEY);
  } catch {
    // The visible operation is cleared independently.
  }
}

function restoreOperation(): void {
  try {
    const raw = tokenStore()?.getItem(OPERATION_STORE_KEY);
    if (!raw) return;
    const saved = JSON.parse(raw) as Operation;
    if (saved.id?.applicationId !== state.applicationId || typeof saved.state !== "string") {
      clearRememberedOperation();
      return;
    }
    view.renderOperation(saved, "这是刷新页面之前最近一次已确认的操作结果。");
  } catch {
    clearRememberedOperation();
  }
}

function newIdempotencyKey(): string {
  if (typeof window.crypto.randomUUID === "function") return window.crypto.randomUUID();
  // randomUUID is unavailable on an HTTP LAN origin; getRandomValues remains available.
  return Array.from(window.crypto.getRandomValues(new Uint8Array(16)),
    (value) => value.toString(16).padStart(2, "0")).join("");
}

function updateButtons(): void {
  view.updateButtons(state.token, state.status, state.connected, state.actionPending);
}

function assertCurrent(epoch: number, seq?: number): void {
  if (epoch !== state.epoch || (seq !== undefined && seq !== state.statusSeq)) throw new StaleRequest();
}

function markDisconnected(text: string, epoch: number): void {
  if (epoch !== state.epoch) return;
  state.connected = false;
  updateButtons();
  view.setConnection("warning");
  if (state.status) view.setUpdated(new Date(), true);
  view.setBanner(text, "warning");
}

function unauthenticate(epoch: number): void {
  if (epoch !== state.epoch) return;
  state.token = "";
  state.connected = false;
  state.status = null;
  state.applicationId = null;
  state.actionPending = false;
  state.epoch += 1;
  stopPolling();
  rememberToken("");
  clearRememberedOperation();
  view.closeConfirmation();
  view.token.value = "";
  view.clearStatus();
  view.clearOperation();
  updateButtons();
  view.showView("login");
  view.setConnection("offline");
  view.setBanner("访问令牌无效或已过期，请重新粘贴 web.token 的值。", "error");
}

function report(error: unknown, epoch: number): void {
  if (epoch !== state.epoch || error instanceof StaleRequest) return;
  if (error instanceof ApiError) {
    if (error.status === 401) {
      unauthenticate(epoch);
      return;
    }
    if (error.code === "NETWORK") {
      markDisconnected("无法连接服务器，请确认服务已启动后再试。", epoch);
      return;
    }
    if (error.status === 503) markDisconnected("服务暂不可用，worker 可能已重启。", epoch);
    view.setBanner(`${error.message}（${error.code}）`, "error");
    return;
  }
  view.setBanner(`请求失败：${error instanceof Error ? error.message : "未知错误"}`, "error");
}

function applyStatus(snapshot: Snapshot, epoch: number, seq: number): void {
  assertCurrent(epoch, seq);
  const firstStatus = state.applicationId === null;
  const restarted = Boolean(state.applicationId && snapshot.host.applicationId !== state.applicationId);
  state.applicationId = snapshot.host.applicationId;
  state.status = snapshot;
  view.renderStatus(snapshot);
  if (firstStatus) restoreOperation();
  if (restarted) {
    stopPolling();
    state.actionPending = false;
    clearRememberedOperation();
    view.clearOperation();
    markDisconnected("worker 已重启（applicationId 变化），请重新连接。", epoch);
    state.epoch += 1;
    return;
  }
  state.connected = true;
  updateButtons();
  view.setConnection("online");
  view.showView("console");
}

async function refreshStatus(epoch = state.epoch, feedback: "silent" | "manual" | "initial" = "silent"): Promise<void> {
  if (epoch !== state.epoch) return;
  if (!state.token) {
    view.setBanner("请先粘贴访问令牌。", "warning");
    return;
  }
  // Only the latest status request may render, even when responses arrive out of order.
  const seq = ++state.statusSeq;
  if (feedback !== "silent") view.setRefreshing(true);
  try {
    const result = await getStatus(state.token);
    assertCurrent(epoch, seq);
    applyStatus(result.body, epoch, seq);
    if (feedback === "manual" && epoch === state.epoch) {
      view.setBanner("");
      view.showToast("状态已更新");
    }
  } catch (error) {
    if (epoch !== state.epoch || seq !== state.statusSeq) return;
    report(error, epoch);
  } finally {
    if (feedback !== "silent") view.setRefreshing(false);
  }
}

async function connect(): Promise<void> {
  const token = view.token.value.trim();
  if (!token) {
    view.setBanner("请先粘贴访问令牌。", "warning");
    return;
  }
  const epoch = ++state.epoch;
  stopPolling();
  state.token = token;
  state.status = null;
  state.applicationId = null;
  state.connected = false;
  state.actionPending = false;
  view.clearStatus();
  view.clearOperation();
  updateButtons();
  view.setConnecting(true);
  view.setBanner("");
  try {
    await refreshStatus(epoch, "initial");
    if (epoch === state.epoch && state.connected) rememberToken(state.token);
  } finally {
    view.setConnecting(false);
  }
}

function forgetToken(): void {
  state.epoch += 1;
  stopPolling();
  state.token = "";
  state.connected = false;
  state.status = null;
  state.applicationId = null;
  state.actionPending = false;
  rememberToken("");
  clearRememberedOperation();
  view.closeConfirmation();
  view.token.value = "";
  view.clearStatus();
  view.clearOperation();
  updateButtons();
  view.showView("login");
  view.setConnection("offline");
  view.setBanner("已退出，访问令牌已从本页清除。", "info");
}

function parseDelay(): number | null {
  const raw = view.delay.value.trim();
  if (!/^[0-9]+$/.test(raw)) {
    view.setBanner("返厅延迟必须是 0 到 3600 的整数秒。", "warning");
    return null;
  }
  const value = Number(raw);
  if (!Number.isSafeInteger(value) || value < 0 || value > 3600) {
    view.setBanner("返厅延迟必须是 0 到 3600 的整数秒。", "warning");
    return null;
  }
  return value;
}

function actionBody(kind: "open" | "drain" | "close" | "restart" | "return"): Record<string, unknown> | null {
  const snapshot = state.status;
  if (!snapshot) {
    view.setBanner("请先读取状态。", "warning");
    return null;
  }
  const body: Record<string, unknown> = { expectedHost: snapshot.host };
  if (kind === "open" && snapshot.roomSpecs?.length) {
    const specId = view.deploymentSpec();
    if (!specId) { view.setBanner("没有可创建的房间配置。", "warning"); return null; }
    body.specId = specId;
  }
  if (kind === "return") {
    if (!snapshot.room) {
      view.setBanner("当前没有房间，无法返厅。", "warning");
      return null;
    }
    const delay = parseDelay();
    if (delay === null) return null;
    body.expectedRoom = snapshot.room.context;
    body.delaySeconds = delay;
  }
  return body;
}

async function runAction(
  kind: "open" | "drain" | "close" | "restart" | "return",
  deployment?: Record<string, unknown>,
  occupied = 0,
): Promise<void> {
  if (state.actionPending || !state.connected) return;
  const epoch = state.epoch;
  state.actionPending = true;
  updateButtons();
  try {
    if (kind !== "open") {
      const snapshot = state.status;
      if (!snapshot || !state.connected) return;
      if (!deployment && !snapshot.room) return;
      const delay = kind === "return" ? parseDelay() : 0;
      if (delay === null) return;
      const revision = snapshot.host.revision;
      const players = deployment ? occupied : snapshot.room?.players.length ?? 0;
      const confirmed = await view.confirmAction(kind, players, delay);
      if (!confirmed || epoch !== state.epoch) return;
      if (state.status?.host.revision !== revision) {
        view.setBanner("房间状态已变化，请确认最新状态后重试。", "warning");
        return;
      }
    }
    const body = actionBody(kind);
    if (!body) return;
    const delaySeconds = kind === "return" && typeof body.delaySeconds === "number" ? body.delaySeconds : 0;
    const result = await submitRoomAction(
      kind === "drain" ? "close" : kind,
      state.token,
      { ...body, ...deployment },
      newIdempotencyKey(),
    );
    if (epoch !== state.epoch) return;
    view.renderAccepted(result.status, result.body);
    await refreshStatus(epoch);
    if (epoch !== state.epoch) return;
    pollOperation(result.body, epoch, delaySeconds);
  } catch (error) {
    report(error, epoch);
  } finally {
    if (epoch === state.epoch) {
      state.actionPending = false;
      updateButtons();
    }
  }
}

function stopPolling(): void {
  state.pollSeq += 1;
  if (state.pollTimer !== null) {
    window.clearTimeout(state.pollTimer);
    state.pollTimer = null;
  }
}

function terminalState(operation: Operation): boolean {
  return TERMINAL_STATES.includes(operation.state);
}

function pollIntervalMs(delaySeconds: number, pastDeadline: boolean): number {
  if (pastDeadline) return 15000;
  if (delaySeconds >= 300) return 15000;
  if (delaySeconds >= 30) return 5000;
  return 1000;
}

function observationNote(operation: Operation, pastDeadline: boolean, deadline: number, delaySeconds: number): string {
  if (terminalState(operation)) return "";
  const graceSeconds = Math.round(OBSERVATION_GRACE_MS / 1000);
  const delayPart = delaySeconds > 0 ? `返厅延迟 ${delaySeconds} 秒 + ` : "";
  if (pastDeadline) {
    return `已超出本次观察期（${delayPart}确认宽限 ${graceSeconds} 秒），仍会低频查询，直到终态或重新登录。`;
  }
  return `本次观察期至 ${new Date(deadline).toLocaleTimeString()}（${delayPart}确认宽限 ${graceSeconds} 秒），到期后仍会低频查询，不会静默停止。`;
}

function pollOperation(id: OperationId, epoch: number, delaySeconds: number): void {
  stopPolling();
  const seq = state.pollSeq;
  const deadline = Date.now() + delaySeconds * 1000 + OBSERVATION_GRACE_MS;
  const tick = async (): Promise<void> => {
    state.pollTimer = null;
    if (seq !== state.pollSeq || epoch !== state.epoch || !state.token) return;
    try {
      const result = await getOperation(state.token, id);
      if (seq !== state.pollSeq || epoch !== state.epoch) return;
      const operation = result.body;
      const pastDeadline = Date.now() >= deadline;
      view.renderOperation(operation, observationNote(operation, pastDeadline, deadline, delaySeconds));
      if (terminalState(operation)) rememberOperation(operation);
      if (terminalState(operation)) {
        await refreshStatus(epoch);
        return;
      }
      if (seq === state.pollSeq) state.pollTimer = window.setTimeout(tick, pollIntervalMs(delaySeconds, pastDeadline));
    } catch (error) {
      if (seq !== state.pollSeq || epoch !== state.epoch || error instanceof StaleRequest) return;
      report(error, epoch);
      if (error instanceof ApiError && ([401, 403, 404, 503].includes(error.status) || error.code === "NETWORK")) return;
      if (seq === state.pollSeq) state.pollTimer = window.setTimeout(tick, 15000);
    }
  };
  state.pollTimer = window.setTimeout(tick, 800);
}

document.getElementById("login-form")?.addEventListener("submit", (event) => {
  event.preventDefault();
  void connect();
});
view.forget.addEventListener("click", forgetToken);
view.refresh.addEventListener("click", () => void refreshStatus(state.epoch, "manual"));
view.open.addEventListener("click", () => void runAction("open"));
view.onDeploymentAction = (kind, target, drain, occupied) => { void runAction(kind, { target, drain }, occupied); };
view.repaintIcons = paintIcons;
view.close.addEventListener("click", () => void runAction("close"));
view.restart.addEventListener("click", () => void runAction("restart"));
view.returnToLobby.addEventListener("click", () => void runAction("return"));
document.getElementById("deployment-open")?.addEventListener("click", () => void runAction("open"));

const tokenVisibility = document.getElementById("token-visibility");
tokenVisibility?.addEventListener("click", () => {
  const reveal = view.token.type === "password";
  view.token.type = reveal ? "text" : "password";
  tokenVisibility.setAttribute("aria-pressed", String(reveal));
  tokenVisibility.setAttribute("aria-label", reveal ? "隐藏访问令牌" : "显示访问令牌");
  tokenVisibility.setAttribute("title", reveal ? "隐藏访问令牌" : "显示访问令牌");
  const icon = tokenVisibility.querySelector("svg");
  if (icon) {
    const replacement = document.createElement("i");
    replacement.dataset.lucide = reveal ? "eye-off" : "eye";
    icon.replaceWith(replacement);
    paintIcons();
  }
});

const themeLight = document.getElementById("theme-light");
const themeDark = document.getElementById("theme-dark");
function paintTheme(mode: "light" | "dark"): void {
  document.documentElement.dataset.theme = mode;
  themeLight?.setAttribute("aria-pressed", String(mode === "light"));
  themeDark?.setAttribute("aria-pressed", String(mode === "dark"));
  document.querySelector('meta[name="theme-color"]')?.setAttribute("content", mode === "dark" ? "#18191b" : "#f7f7f8");
}
paintTheme(window.matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light");
themeLight?.addEventListener("click", () => paintTheme("light"));
themeDark?.addEventListener("click", () => paintTheme("dark"));

paintIcons();
view.showView("login");
view.setConnection("offline");
const savedToken = readSavedToken();
if (savedToken) {
  view.token.value = savedToken;
  view.showView("console");
  void connect();
}
updateButtons();
window.setInterval(() => {
  if (!state.connected || !state.token || document.hidden) return;
  void refreshStatus();
}, 5000);
