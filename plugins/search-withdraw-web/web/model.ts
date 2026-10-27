/** 与 `ExtractionWebPlugin` 的 JSON 契约一一对应；字段缺失一律视为服务端不兼容，不猜。 */

export interface BoundPlayer {
  name: string;
  slot: number;
}

export interface AccountSnapshot {
  username: string;
  displayName: string;
  rank: string;
  capacity: number;
  coins: number;
  pending: number;
  winsInRank: number;
  winsNeeded: number;
  nextRank: string;
  matchSpend: number;
  webAuthUntil: number;
  bound: BoundPlayer | null;
}

export interface LoginPayload {
  ok: boolean;
  token: string;
  bindingCode: string;
  maxSpend: number;
  account: AccountSnapshot;
}

export interface StatePayload {
  ok: boolean;
  maxSpend: number;
  mineRewardCoins: number;
  account: AccountSnapshot;
}

export interface SpendPayload {
  ok: boolean;
  account: AccountSnapshot;
}

export interface BindingCodePayload {
  ok: boolean;
  bindingCode: string;
  expiresInSeconds: number;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null;
}

function requireNumber(source: Record<string, unknown>, key: string): number {
  const value = source[key];
  if (typeof value !== 'number' || !Number.isFinite(value)) {
    throw new Error(`服务端返回缺少字段 ${key}，请刷新页面或更新服务端插件。`);
  }
  return value;
}

function requireString(source: Record<string, unknown>, key: string): string {
  const value = source[key];
  if (typeof value !== 'string') {
    throw new Error(`服务端返回缺少字段 ${key}，请刷新页面或更新服务端插件。`);
  }
  return value;
}

/**
 * 接受 `{account: {...}}` 或裸账号对象。
 *
 * 各接口的外层包装并不一致（`/state`、`/spend` 都带 `ok` 信封），
 * 统一在这里拆掉，视图层拿到的永远是账号本身——之前面板把信封直接当账号渲染，
 * 才会出现「保存投入后满屏 undefined」。
 */
export function toAccount(payload: unknown): AccountSnapshot {
  if (!isRecord(payload)) throw new Error('服务端返回为空。');
  const candidate = isRecord(payload["account"]) ? payload["account"] : payload;
  const bound = candidate["bound"];
  return {
    username: requireString(candidate, "username"),
    displayName: requireString(candidate, "displayName"),
    rank: requireString(candidate, "rank"),
    capacity: requireNumber(candidate, "capacity"),
    coins: requireNumber(candidate, "coins"),
    pending: requireNumber(candidate, "pending"),
    winsInRank: requireNumber(candidate, "winsInRank"),
    winsNeeded: requireNumber(candidate, "winsNeeded"),
    nextRank: requireString(candidate, "nextRank"),
    matchSpend: requireNumber(candidate, "matchSpend"),
    webAuthUntil: requireNumber(candidate, "webAuthUntil"),
    bound: isRecord(bound) && typeof bound["name"] === "string" && typeof bound["slot"] === "number"
      ? { name: bound["name"], slot: bound["slot"] }
      : null,
  };
}

export function formatWins(account: AccountSnapshot): string {
  if (account.winsNeeded <= 0) return "已满级";
  const suffix = account.winsInRank >= account.winsNeeded ? "（可升级）" : "";
  return `${account.winsInRank}/${account.winsNeeded} → ${account.nextRank}${suffix}`;
}

export function formatBound(account: AccountSnapshot): string {
  return account.bound === null ? "未绑定" : `${account.bound.name}（槽位 ${account.bound.slot}）`;
}
