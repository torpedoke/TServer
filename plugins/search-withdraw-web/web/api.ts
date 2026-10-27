import type {
  AccountSnapshot,
  BindingCodePayload,
  LoginPayload,
  SpendPayload,
  StatePayload,
} from "./model";
import { toAccount } from "./model";

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
  ) {
    super(message);
    this.name = "ApiError";
  }
}

interface RequestOptions {
  method?: "GET" | "POST";
  body?: unknown;
}

export interface AccountView {
  account: AccountSnapshot;
  maxSpend: number;
}

/**
 * 网页会话只放在内存里（`X-Search-Withdraw-Session` 请求头），
 * 不写 Cookie、URL 或 localStorage；刷新页面需要重新登录。
 */
export class SearchWithdrawApi {
  private token = "";

  constructor(private readonly baseUrl: string) {}

  get authenticated(): boolean {
    return this.token !== "";
  }

  forget(): void {
    this.token = "";
  }

  async login(username: string, password: string): Promise<AccountView> {
    const payload = await this.request<LoginPayload>("login", {
      method: "POST",
      body: { username, password },
    });
    this.token = typeof payload.token === "string" ? payload.token : "";
    return { account: toAccount(payload), maxSpend: limit(payload.maxSpend) };
  }

  async state(): Promise<AccountView> {
    const payload = await this.request<StatePayload>("state");
    return { account: toAccount(payload), maxSpend: limit(payload.maxSpend) };
  }

  async spend(coins: number): Promise<AccountSnapshot> {
    const payload = await this.request<SpendPayload>("spend", {
      method: "POST",
      body: { coins },
    });
    return toAccount(payload);
  }

  async bindingCode(): Promise<BindingCodePayload> {
    return this.request<BindingCodePayload>("binding-code", { method: "POST", body: {} });
  }

  async logout(): Promise<void> {
    try {
      await this.request<unknown>("logout", { method: "POST", body: {} });
    } finally {
      this.forget();
    }
  }

  private async request<T>(path: string, options: RequestOptions = {}): Promise<T> {
    const headers = new Headers({ Accept: "application/json" });
    if (this.token !== "") headers.set("X-Search-Withdraw-Session", this.token);
    if (options.body !== undefined) headers.set("Content-Type", "application/json");

    let response: Response;
    try {
      response = await fetch(`${this.baseUrl}${path}`, {
        method: options.method ?? "GET",
        headers,
        body: options.body === undefined ? undefined : JSON.stringify(options.body),
        credentials: "same-origin",
        cache: "no-store",
        redirect: "error",
      });
    } catch {
      throw new ApiError(0, "NETWORK", "无法连接服务端，请确认服务器仍在运行。");
    }

    const payload = await this.parse(response);
    if (!response.ok) {
      if (response.status === 401) this.forget();
      throw new ApiError(response.status, errorCode(payload), errorMessage(payload, response.status));
    }
    return payload as T;
  }

  private async parse(response: Response): Promise<unknown> {
    const text = await response.text();
    if (text === "") return null;
    try {
      return JSON.parse(text) as unknown;
    } catch {
      // 反向代理返回 HTML 错误页时不要把它当 JSON 硬解，直接给出可读提示。
      throw new ApiError(response.status, "INVALID_RESPONSE", `服务端返回了非 JSON 响应（HTTP ${response.status}）。`);
    }
  }
}

/** 服务端没给上限时退回硬上限 10，避免界面显示成 Infinity。 */
function limit(value: unknown): number {
  return typeof value === "number" && Number.isFinite(value) && value > 0 ? value : 10;
}

function errorCode(payload: unknown): string {
  if (typeof payload === "object" && payload !== null) {
    const code = (payload as Record<string, unknown>)["error"];
    if (typeof code === "string") return code;
  }
  return "UNKNOWN";
}

function errorMessage(payload: unknown, status: number): string {
  if (typeof payload === "object" && payload !== null) {
    const message = (payload as Record<string, unknown>)["message"];
    if (typeof message === "string" && message !== "") return message;
  }
  return `请求失败（HTTP ${status}）。`;
}
