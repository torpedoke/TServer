import type { AccountView } from "./api";
import { ApiError, SearchWithdrawApi } from "./api";
import type { PanelElements } from "./view";
import { collectElements, notice, renderAccount, setBusy, showCode, showLogin } from "./view";

const DEFAULT_MAX_SPEND = 10;

/** 新 `/sw/index.html` 与旧 `/plugins/<id>/ui/index.html` 都从所在页面目录推导 API。 */
function apiBaseUrl(): string {
  const path = window.location.pathname;
  const marker = path.indexOf("/ui/");
  const root = marker >= 0 ? path.slice(0, marker + 1) : path.replace(/[^/]*$/, "");
  return `${root}api/v1/`;
}

function describe(error: unknown): string {
  if (error instanceof ApiError) return error.message;
  if (error instanceof Error) return error.message;
  return "未知错误。";
}

function isUnauthenticated(error: unknown): boolean {
  return error instanceof ApiError && error.status === 401;
}

function applyAccount(ui: PanelElements, view: AccountView): void {
  renderAccount(ui, view.account, view.maxSpend);
}

async function withBusy<T>(ui: PanelElements, action: () => Promise<T>): Promise<T | undefined> {
  setBusy(ui, true);
  try {
    return await action();
  } catch (error) {
    notice(ui, describe(error));
    return undefined;
  } finally {
    setBusy(ui, false);
  }
}

const ui = collectElements();
const api = new SearchWithdrawApi(apiBaseUrl());
let maxSpend = DEFAULT_MAX_SPEND;

ui.loginForm.addEventListener("submit", (event) => {
  event.preventDefault();
  void withBusy(ui, async () => {
    const username = ui.username.value.trim();
    const password = ui.password.value;
    if (username === "" || password === "") {
      notice(ui, "请输入账号别名和密码。");
      return;
    }
    const view = await api.login(username, password);
    maxSpend = view.maxSpend;
    applyAccount(ui, view);
    notice(ui, "登录成功。网页登录用于账号身份；资金与晋级会按容量自动结算。", "ok");
  });
});

ui.spendForm.addEventListener("submit", (event) => {
  event.preventDefault();
  void withBusy(ui, async () => {
    const raw = ui.spendInput.value.trim();
    const coins = Number(raw);
    if (!Number.isInteger(coins) || coins < 0 || coins > maxSpend) {
      notice(ui, `投入必须是 0 到 ${maxSpend} 的整数。`);
      return;
    }
    try {
      const account = await api.spend(coins);
      renderAccount(ui, account, maxSpend);
      notice(ui, `已保存：下一局投入 ${account.matchSpend} 金币。`, "ok");
    } catch (error) {
      if (isUnauthenticated(error)) {
        showLogin(ui);
        notice(ui, "登录已过期，请重新登录。");
        return;
      }
      throw error;
    }
  });
});

ui.refreshButton.addEventListener("click", () => {
  void withBusy(ui, async () => {
    try {
      const view = await api.state();
      maxSpend = view.maxSpend;
      applyAccount(ui, view);
      notice(ui, "已刷新。", "ok");
    } catch (error) {
      if (isUnauthenticated(error)) {
        showLogin(ui);
        notice(ui, "登录已过期，请重新登录。");
        return;
      }
      throw error;
    }
  });
});

ui.newCodeButton.addEventListener("click", () => {
  void withBusy(ui, async () => {
    const payload = await api.bindingCode();
    showCode(ui, payload.bindingCode, payload.expiresInSeconds);
    notice(ui, "已生成一次性绑定码，回游戏里输入下面这行。", "ok");
  });
});

ui.logoutButton.addEventListener("click", () => {
  void withBusy(ui, async () => {
    await api.logout().catch(() => undefined);
    ui.code.hidden = true;
    ui.codeHint.textContent = "";
    showLogin(ui);
    notice(ui, "已退出登录。", "quiet");
  });
});

showLogin(ui);
ui.code.hidden = true;
