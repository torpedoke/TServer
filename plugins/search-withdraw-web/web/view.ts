import type { AccountSnapshot } from "./model";
import { formatBound, formatWins } from "./model";

export interface PanelElements {
  notice: HTMLElement;
  loginView: HTMLElement;
  accountView: HTMLElement;
  loginForm: HTMLFormElement;
  username: HTMLInputElement;
  password: HTMLInputElement;
  logoutButton: HTMLButtonElement;
  accountName: HTMLElement;
  statRank: HTMLElement;
  statCoins: HTMLElement;
  statPending: HTMLElement;
  statWins: HTMLElement;
  statSpend: HTMLElement;
  statBound: HTMLElement;
  spendForm: HTMLFormElement;
  spendInput: HTMLInputElement;
  spendHint: HTMLElement;
  refreshButton: HTMLButtonElement;
  newCodeButton: HTMLButtonElement;
  code: HTMLElement;
  codeHint: HTMLElement;
}

function byId<T extends HTMLElement>(id: string): T {
  const element = document.getElementById(id);
  if (element === null) throw new Error(`面板缺少元素 #${id}`);
  return element as T;
}

export function collectElements(): PanelElements {
  return {
    notice: byId("notice"),
    loginView: byId("login-view"),
    accountView: byId("account-view"),
    loginForm: byId<HTMLFormElement>("login-form"),
    username: byId<HTMLInputElement>("username"),
    password: byId<HTMLInputElement>("password"),
    logoutButton: byId<HTMLButtonElement>("logout"),
    accountName: byId("account-name"),
    statRank: byId("stat-rank"),
    statCoins: byId("stat-coins"),
    statPending: byId("stat-pending"),
    statWins: byId("stat-wins"),
    statSpend: byId("stat-spend"),
    statBound: byId("stat-bound"),
    spendForm: byId<HTMLFormElement>("spend-form"),
    spendInput: byId<HTMLInputElement>("spend"),
    spendHint: byId("spend-hint"),
    refreshButton: byId<HTMLButtonElement>("refresh"),
    newCodeButton: byId<HTMLButtonElement>("new-code"),
    code: byId("code"),
    codeHint: byId("code-hint"),
  };
}

export function notice(ui: PanelElements, text: string, tone: "ok" | "error" | "quiet" = "error"): void {
  ui.notice.textContent = text;
  ui.notice.dataset["tone"] = tone;
  ui.notice.hidden = text === "";
}

export function showLogin(ui: PanelElements): void {
  ui.loginView.hidden = false;
  ui.accountView.hidden = true;
  ui.password.value = "";
  ui.username.focus();
}

export function renderAccount(ui: PanelElements, account: AccountSnapshot, maxSpend: number): void {
  ui.loginView.hidden = true;
  ui.accountView.hidden = false;
  ui.accountName.textContent = account.displayName === "" ? account.username : `${account.displayName}（${account.username}）`;
  ui.statRank.textContent = account.rank;
  ui.statCoins.textContent = `${account.coins} / ${account.capacity}`;
  ui.statPending.textContent = String(account.pending);
  ui.statWins.textContent = formatWins(account);
  ui.statSpend.textContent = `${account.matchSpend} 金币`;
  ui.statBound.textContent = formatBound(account);
  ui.spendInput.max = String(maxSpend);
  ui.spendInput.value = String(account.matchSpend);
  ui.spendHint.textContent =
    `1 金币 = 1 辆小坦克，开局时从资金扣除；上限 ${maxSpend}，当前资金 ${account.coins}。`;
}

export function showCode(ui: PanelElements, code: string, expiresInSeconds: number): void {
  ui.code.hidden = false;
  ui.code.textContent = `.bind ${code}`;
  ui.codeHint.textContent = `绑定码 ${Math.round(expiresInSeconds / 60)} 分钟内有效，只能用一次。`;
}

export function setBusy(ui: PanelElements, busy: boolean): void {
  for (const button of [ui.logoutButton, ui.refreshButton, ui.newCodeButton]) {
    button.disabled = busy;
  }
  for (const button of ui.spendForm.querySelectorAll("button")) {
    button.disabled = busy;
  }
  for (const button of ui.loginForm.querySelectorAll("button")) {
    button.disabled = busy;
  }
}
