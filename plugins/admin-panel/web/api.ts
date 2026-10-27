import { parseOperation, parseOperationId, parseSnapshot, type Operation, type OperationId, type Snapshot } from "./model";

export interface ApiResult<T> {
  status: number;
  body: T;
}

export interface RequestOptions {
  method?: "GET" | "POST";
  body?: unknown;
  idempotencyKey?: string;
}

export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string, message: string) {
    super(message);
    this.name = "ApiError";
  }
}

function apiBase(): string {
  const path = window.location.pathname;
  let marker = path.indexOf("/ui/");
  if (marker < 0) marker = path.lastIndexOf("/ui");
  const root = marker >= 0 ? path.slice(0, marker + 1) : path.replace(/[^/]*$/, "");
  return `${root}api/v1/`;
}

const API = apiBase();

async function request<T>(
  path: string,
  token: string,
  options: RequestOptions,
  parse: (body: unknown) => T,
): Promise<ApiResult<T>> {
  const headers = new Headers({ Accept: "application/json" });
  if (token) headers.set("Authorization", `Bearer ${token}`);
  if (options.idempotencyKey) headers.set("Idempotency-Key", options.idempotencyKey);
  if (options.body !== undefined) headers.set("Content-Type", "application/json");

  let response: Response;
  try {
    response = await fetch(API + path, {
      method: options.method ?? "GET",
      headers,
      body: options.body === undefined ? undefined : JSON.stringify(options.body),
      credentials: "same-origin",
      cache: "no-store",
      redirect: "error",
    });
  } catch {
    throw new ApiError(0, "NETWORK", "无法连接管理接口");
  }

  let body: unknown = null;
  try {
    const raw = await response.text();
    if (raw) body = JSON.parse(raw);
  } catch {
    if (!response.ok) throw new ApiError(response.status, `HTTP_${response.status}`, "请求失败");
    throw new ApiError(0, "INVALID_RESPONSE", "服务器返回了无效响应");
  }
  if (!response.ok) {
    const error = typeof body === "object" && body !== null ? body as Record<string, unknown> : {};
    throw new ApiError(
      response.status,
      typeof error.error === "string" ? error.error : `HTTP_${response.status}`,
      typeof error.message === "string" ? error.message : "请求失败",
    );
  }
  try {
    return { status: response.status, body: parse(body) };
  } catch (error) {
    throw new ApiError(0, "INVALID_RESPONSE", error instanceof Error ? error.message : "响应格式无效");
  }
}

export function getStatus(token: string): Promise<ApiResult<Snapshot>> {
  return request("status", token, {}, parseSnapshot);
}

export function submitRoomAction(
  kind: "open" | "close" | "restart" | "return",
  token: string,
  body: unknown,
  idempotencyKey: string,
): Promise<ApiResult<OperationId>> {
  return request(`room/${kind}`, token, { method: "POST", body, idempotencyKey }, (value) => {
    if (typeof value !== "object" || value === null) throw new Error("操作响应格式无效");
    return parseOperationId((value as Record<string, unknown>).operationId);
  });
}

export function getOperation(token: string, id: OperationId): Promise<ApiResult<Operation>> {
  const path = `operations/${encodeURIComponent(id.applicationId)}/${encodeURIComponent(String(id.sequence))}`;
  return request(path, token, {}, parseOperation);
}
