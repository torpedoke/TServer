import type { Operation, Player, Snapshot } from "./model";

function element<T extends HTMLElement>(id: string): T {
  const found = document.getElementById(id);
  if (!found) throw new Error(`页面缺少 #${id}`);
  return found as T;
}

const ACTION_NAMES: Record<string, string> = {
  OPEN_ROOM: "创建房间",
  CLOSE_ROOM: "关闭房间",
  RESTART_ROOM: "重建房间",
  RETURN_TO_LOBBY: "返回大厅",
};

const STATE_NAMES: Record<string, string> = {
  PENDING: "等待执行",
  RUNNING: "执行中",
  COMPLETED: "已完成",
  FAILED: "失败",
  CANCELLED: "已取消",
  UNKNOWN: "结果未知",
};

export class PanelView {
  deploymentSpec(): string | undefined { return (document.getElementById("deployment-spec") as HTMLSelectElement | null)?.value || undefined; }
  onDeploymentAction?: (kind: "close" | "restart", target: { cluster: string; server: string; instance: string }, drain: boolean) => void;
  readonly token = element<HTMLInputElement>("token");
  readonly connect = element<HTMLButtonElement>("connect");
  readonly forget = element<HTMLButtonElement>("forget");
  readonly refresh = element<HTMLButtonElement>("refresh");
  readonly open = element<HTMLButtonElement>("open");
  readonly close = element<HTMLButtonElement>("close");
  readonly restart = element<HTMLButtonElement>("restart");
  readonly returnToLobby = element<HTMLButtonElement>("return");
  readonly delay = element<HTMLInputElement>("delay");
  private readonly login = element("login");
  private readonly console = element("console");
  private readonly banner = element("banner");
  private readonly connection = element("connection");
  private readonly connectionLabel = element("connection-label");
  private readonly playersSection = element("players-section");
  private readonly players = element("players");
  private readonly operation = element("operation");
  private readonly operationState = element("operation-state");
  private readonly dialog = element<HTMLDialogElement>("action-dialog");
  private readonly toast = element("toast");
  private readonly toastMessage = element("toast-message");
  private readonly toastCountdown = element("toast-countdown");
  private readonly toastClose = element<HTMLButtonElement>("toast-close");
  private toastTimer: number | null = null;

  constructor() {
    this.toastClose.addEventListener("click", () => this.hideToast());
  }

  showView(name: "login" | "console"): void {
    const consoleOn = name === "console";
    this.login.hidden = consoleOn;
    this.console.hidden = !consoleOn;
    this.forget.hidden = !consoleOn;
    const host = consoleOn ? this.console : this.login;
    if (this.banner.parentNode !== host) host.prepend(this.banner);
  }

  setBanner(text: string, kind: "info" | "warning" | "error" = "info"): void {
    this.banner.hidden = !text;
    this.banner.textContent = text;
    this.banner.className = `banner ${kind}`;
  }

  setConnection(state: "online" | "offline" | "warning"): void {
    this.connection.hidden = false;
    this.connection.dataset.state = state;
    this.connectionLabel.textContent = { online: "已连接", offline: "未连接", warning: "连接异常" }[state];
  }

  setRefreshing(refreshing: boolean): void {
    this.refresh.disabled = refreshing;
    this.refresh.dataset.busy = String(refreshing);
    this.refresh.setAttribute("aria-busy", String(refreshing));
  }

  showToast(message: string, durationMs = 6000): void {
    if (this.toastTimer !== null) window.clearInterval(this.toastTimer);
    const expiresAt = Date.now() + durationMs;
    const paint = (): void => {
      const remaining = Math.max(0, expiresAt - Date.now());
      this.toastMessage.textContent = message;
      this.toastCountdown.textContent = `${Math.ceil(remaining / 1000)} 秒`;
      if (remaining === 0) this.hideToast();
    };
    this.toast.hidden = false;
    paint();
    this.toastTimer = window.setInterval(paint, 100);
  }

  hideToast(): void {
    if (this.toastTimer !== null) {
      window.clearInterval(this.toastTimer);
      this.toastTimer = null;
    }
    this.toast.hidden = true;
    this.toastMessage.textContent = "";
    this.toastCountdown.textContent = "";
  }

  setUpdated(date: Date, stale = false): void {
    const time = date.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
    element("last-updated").textContent = stale ? `数据可能过期 · 更新于 ${time}` : `更新于 ${time}`;
    document.querySelector(".status-panel")?.setAttribute("data-stale", String(stale));
  }

  setConnecting(connecting: boolean): void {
    this.connect.disabled = connecting;
    const label = this.connect.querySelector("span");
    if (label) label.textContent = connecting ? "正在连接" : "连接服务器";
    if (connecting) element("room-state").textContent = "正在读取服务器状态";
  }

  updateButtons(token: string, status: Snapshot | null, connected: boolean, busy = false): void {
    const ready = connected && Boolean(token) && status !== null && !busy;
    this.open.disabled = !ready || status?.room != null;
    this.close.disabled = !ready || status?.room == null;
    this.restart.disabled = !ready || status?.room == null;
    this.returnToLobby.disabled = !ready || status?.room == null;
    element("return-control").hidden = status?.room == null;
  }

  renderStatus(snapshot: Snapshot): void {
    let deployment = document.getElementById("deployment-rooms");
    if (!deployment) { deployment = document.createElement("section"); deployment.id = "deployment-rooms"; this.console.append(deployment); }
    deployment.replaceChildren();
    if (snapshot.roomSpecs?.length) {
      const select = document.createElement("select"); select.id = "deployment-spec"; select.setAttribute("aria-label", "选择要创建的房间");
      for (const spec of snapshot.roomSpecs.filter(spec => !(snapshot.rooms ?? []).some(r => r.specId === spec))) {
        const option = document.createElement("option"); option.value = spec; option.textContent = spec; select.append(option);
      }
      deployment.append(select);
    }
    for (const room of snapshot.rooms ?? []) {
      const row = document.createElement("div"); row.className = "room-actions";
      const label = document.createElement("span");
      label.textContent = `${room.specId} · ${room.role} · ${room.state} · ${room.occupied} 人 + ${room.pending} 预留 / ${room.capacity}`;
      row.append(label);
      for (const [kind, name, drain] of [["close", "排空", true], ["close", "关闭", false], ["restart", "重建", false]] as const) {
        const button = document.createElement("button"); button.className = "button"; button.textContent = name;
        button.addEventListener("click", () => this.onDeploymentAction?.(kind,
          { cluster: room.cluster, server: room.server, instance: room.instance }, drain));
        row.append(button);
      }
      deployment.append(row);
    }
    element("application-state").textContent = snapshot.state;
    element("application-id").textContent = snapshot.host.applicationId;
    element("revision").textContent = String(snapshot.host.revision);
    element("room-name").textContent = snapshot.room ? "游戏房间" : "尚未创建";
    element("room-state").textContent = snapshot.room
      ? `房间状态 ${snapshot.room.state}`
      : "服务器已就绪，可以创建房间";
    if (snapshot.roomSpecs?.length) {
      element("room-name").textContent = "部署房间";
      element("room-state").textContent = `${snapshot.rooms?.length ?? 0} 个房间已就绪；选择房间配置后可创建更多房间`;
    }
    element("session-row").hidden = snapshot.room === null;
    element("generation-row").hidden = snapshot.room === null;
    element("session-id").textContent = snapshot.room?.context.sessionId ?? "-";
    element("generation").textContent = snapshot.room ? String(snapshot.room.context.generation) : "-";
    element("problem").hidden = snapshot.problem === null;
    element("problem-kind").textContent = snapshot.problem?.kind ?? "";
    element("problem-message").textContent = snapshot.problem?.message ?? "";
    element("return-control").hidden = snapshot.room === null;
    this.setUpdated(new Date());
    this.renderPlayers(snapshot.room?.players ?? []);
    const plugins = element("plugins");
    plugins.replaceChildren();
    for (const plugin of snapshot.plugins) {
      const item = document.createElement("li");
      item.className = "player-item";
      item.textContent = `${plugin.id ?? plugin.file} · ${plugin.state} · ${plugin.code} · ${plugin.detail}`;
      plugins.append(item);
    }
  }

  clearStatus(): void {
    for (const id of ["application-id", "revision", "session-id", "generation"]) element(id).textContent = "-";
    element("application-state").textContent = "读取中";
    element("room-name").textContent = "尚未创建";
    element("room-state").textContent = "尚未连接。";
    element("session-row").hidden = true;
    element("generation-row").hidden = true;
    element("problem").hidden = true;
    element("return-control").hidden = true;
    element("last-updated").textContent = "";
    document.querySelector(".status-panel")?.setAttribute("data-stale", "false");
    this.renderPlayers([]);
    element("plugins").replaceChildren();
  }

  private renderPlayers(players: Player[]): void {
    this.players.replaceChildren();
    this.playersSection.hidden = players.length === 0;
    element("player-count").textContent = String(players.length);
    for (const player of players) {
      const item = document.createElement("li");
      item.className = "player-item";
      const name = document.createElement("span");
      name.className = "player-name";
      name.textContent = player.name;
      const meta = document.createElement("span");
      meta.className = "player-meta";
      meta.textContent = `ID ${player.playerId} · #${player.joinSequence}`;
      const flags = document.createElement("span");
      flags.className = "player-flags";
      if (player.controller) flags.append(this.flag("控制者"));
      if (player.spectator) flags.append(this.flag("观察者"));
      item.append(name, meta, flags);
      this.players.append(item);
    }
  }

  private flag(text: string): HTMLSpanElement {
    const flag = document.createElement("span");
    flag.className = "player-flag";
    flag.textContent = text;
    return flag;
  }

  clearOperation(): void {
    this.operationState.textContent = "空闲";
    this.operationState.className = "status-badge neutral";
    this.operation.className = "operation-empty";
    this.operation.replaceChildren();
    const title = document.createElement("p");
    title.textContent = "尚未提交操作";
    const hint = document.createElement("span");
    hint.textContent = "房间操作受理后会在这里显示进度与结果。";
    this.operation.append(title, hint);
  }

  renderOperation(operation: Operation, note = ""): void {
    this.operationState.textContent = STATE_NAMES[operation.state] ?? operation.state;
    const tone = operation.state === "COMPLETED" ? "" : operation.state === "FAILED" || operation.state === "UNKNOWN" ? "error" : "warning";
    this.operationState.className = `status-badge ${tone}`;
    this.operation.className = "operation-detail";
    this.operation.replaceChildren();
    const rows: Array<[string, string, boolean?]> = [
      ["操作类型", ACTION_NAMES[operation.action?.type ?? ""] ?? operation.action?.type ?? "未知"],
      ["状态", STATE_NAMES[operation.state] ?? operation.state],
      ["应用 ID", operation.id.applicationId],
      ["操作序号", `#${operation.id.sequence}`],
      ["创建时间", new Date(operation.createdAt).toLocaleString()],
      ["更新时间", new Date(operation.updatedAt).toLocaleString()],
    ];
    if (operation.action?.delaySeconds !== undefined) rows.push(["返厅延迟", `${operation.action.delaySeconds} 秒`]);
    if (operation.failure) rows.push(["失败类型", operation.failure]);
    if (operation.detail) rows.push(["详细说明", operation.detail, true]);
    if (operation.state === "UNKNOWN") rows.push(["处理建议", "不要自动重试，请先刷新状态确认。", true]);
    for (const [label, value, wide] of rows) {
      const group = document.createElement("div");
      if (wide) group.className = "operation-wide";
      const term = document.createElement("dt");
      term.textContent = label;
      const description = document.createElement("dd");
      description.textContent = value;
      if (label === "应用 ID") description.className = "mono";
      group.append(term, description);
      this.operation.append(group);
    }
    if (note) {
      const noteNode = document.createElement("p");
      noteNode.className = "operation-note operation-wide";
      noteNode.textContent = note;
      this.operation.append(noteNode);
    }
  }

  renderAccepted(status: number, id: { applicationId: string; sequence: number }): void {
    this.operationState.textContent = "已受理";
    this.operationState.className = "status-badge warning";
    this.operation.className = "operation-detail";
    this.operation.replaceChildren();
    const rows: Array<[string, string]> = [["应用 ID", id.applicationId], ["操作序号", `#${id.sequence}`]];
    for (const [label, value] of rows) {
      const group = document.createElement("div");
      const term = document.createElement("dt");
      term.textContent = label;
      const description = document.createElement("dd");
      description.textContent = value;
      group.append(term, description);
      this.operation.append(group);
    }
    const note = document.createElement("p");
    note.className = "operation-note operation-wide";
    note.textContent = `HTTP ${status} 表示操作已进入队列，正在查询实际执行结果。`;
    this.operation.append(note);
  }

  confirmAction(kind: "close" | "restart" | "return", players: number, delay: number): Promise<boolean> {
    const content = ({
      close: ["关闭当前房间？", "关闭房间会断开所有玩家的连接，此操作无法撤销。", "关闭房间"],
      restart: ["重建当前房间？", "重建房间会替换当前房间，进行中的对局将无法继续。", "重建房间"],
      return: ["结束当前对局？", delay > 0 ? `当前对局将在 ${delay} 秒倒计时后结束并返回大厅。` : "当前对局将立即结束并返回大厅。", "返回大厅"],
    } satisfies Record<string, [string, string, string]>)[kind];
    element("dialog-title").textContent = content[0];
    element("dialog-description").textContent = content[1];
    element("dialog-players").textContent = players > 0 ? `当前房间有 ${players} 名玩家。` : "当前房间没有玩家。";
    const confirm = element<HTMLButtonElement>("dialog-confirm");
    confirm.textContent = content[2];
    confirm.className = kind === "return" ? "button button-primary" : "button button-danger-solid";
    this.dialog.returnValue = "cancel";
    this.dialog.showModal();
    return new Promise((resolve) => {
      this.dialog.addEventListener("close", () => resolve(this.dialog.returnValue === "confirm"), { once: true });
    });
  }

  closeConfirmation(): void {
    if (this.dialog.open) this.dialog.close("cancel");
  }
}
