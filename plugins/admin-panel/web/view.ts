import type { DeploymentRoom, Operation, Player, Snapshot } from "./model";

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

const LIFECYCLE_NAMES: Record<string, string> = {
  STARTING: "启动中",
  READY: "就绪",
  DRAINING: "排空中",
  CLOSING: "关闭中",
  CLOSED: "已关闭",
  FAILED: "失败",
  CLEANUP_FAILED: "清理失败",
};

const PHASE_NAMES: Record<string, string> = {
  LOBBY: "大厅",
  IN_MATCH: "对局中",
  FINISHED: "已结束",
};

interface StatusPresentation {
  label: string;
  icon: string;
  tone: "success" | "neutral" | "warning" | "error";
  description: string;
}

const APPLICATION_STATES: Record<string, StatusPresentation> = {
  STARTING: { label: "启动中", icon: "loader-circle", tone: "warning", description: "服务器正在启动，房间尚未就绪。" },
  READY: { label: "运行正常", icon: "circle-check", tone: "success", description: "当前没有房间，可以创建新房间。" },
  STOPPING: { label: "停止中", icon: "power", tone: "warning", description: "服务器正在停止，请等待清理完成。" },
  FAILED: { label: "运行异常", icon: "triangle-alert", tone: "error", description: "服务器运行异常，请查看下方错误信息。" },
};

const ROOM_STATES: Record<string, StatusPresentation> = {
  OPENING: { label: "创建中", icon: "loader-circle", tone: "warning", description: "正在准备房间，请等待创建完成。" },
  LOBBY: { label: "大厅中", icon: "door-open", tone: "success", description: "当前处于大厅阶段，尚未开始对局。" },
  IN_MATCH: { label: "对局中", icon: "swords", tone: "success", description: "对局正在进行；下方展示已发布的成员与单位快照。" },
  CLOSING: { label: "关闭中", icon: "power", tone: "warning", description: "正在断开房间连接并清理资源。" },
  CLEANUP_FAILED: { label: "清理失败", icon: "triangle-alert", tone: "error", description: "房间资源未完全释放，请查看错误信息。" },
};

const NO_ROOM: StatusPresentation = {
  label: "未创建", icon: "door-closed", tone: "neutral", description: "当前没有房间。",
};
const UNKNOWN_STATE: StatusPresentation = {
  label: "状态未知", icon: "circle-help", tone: "neutral", description: "服务器报告了未识别的状态，请查看状态码。",
};

export class PanelView {
  deploymentSpec(): string | undefined { return (document.getElementById("deployment-spec") as HTMLSelectElement | null)?.value || undefined; }
  onDeploymentAction?: (
    kind: "drain" | "close" | "restart",
    target: { cluster: string; server: string; instance: string },
    drain: boolean,
    occupied: number,
  ) => void;
  repaintIcons?: () => void;
  private iconsChanged = false;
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
  private readonly deploymentPanel = element("deployment-panel");
  private readonly deploymentList = element("deployment-room-list");
  private readonly deploymentEmpty = element("deployment-empty");
  private readonly deploymentCreate = element<HTMLSelectElement>("deployment-spec");
  private readonly deploymentOpen = element<HTMLButtonElement>("deployment-open");
  private readonly roomActions = element("room-actions");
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
    const deployed = (status?.roomSpecs?.length ?? 0) > 0 || (status?.rooms?.length ?? 0) > 0;
    const availableSpecs = this.availableSpecs(status);
    this.roomActions.hidden = deployed;
    this.open.disabled = !ready || status?.room != null;
    this.close.disabled = !ready || status?.room == null;
    this.restart.disabled = !ready || status?.room == null;
    this.returnToLobby.disabled = !ready || status?.room == null;
    this.deploymentOpen.disabled = !ready || availableSpecs.length === 0;
    element("return-control").hidden = status?.room == null;
  }

  renderStatus(snapshot: Snapshot): void {
    this.renderDeployment(snapshot);
    const application = APPLICATION_STATES[snapshot.state] ?? UNKNOWN_STATE;
    this.renderStateBadge("application-state", application, snapshot.state);
    element("application-id").textContent = snapshot.host.applicationId;
    element("revision").textContent = String(snapshot.host.revision);
    this.renderRoomSummary(snapshot, application);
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
    this.repaintChangedIcons();
  }

  clearStatus(): void {
    for (const id of ["application-id", "revision", "session-id", "generation"]) element(id).textContent = "-";
    this.renderStateBadge("application-state", { ...UNKNOWN_STATE, label: "未连接" });
    this.renderStateBadge("room-phase", NO_ROOM);
    element("room-summary").dataset.tone = "neutral";
    this.renderIcon("room-icon", "door-closed");
    element("room-name").textContent = "尚未创建";
    element("room-state").textContent = "尚未连接。";
    element("room-stats").hidden = true;
    element("room-units-stat").hidden = true;
    element("room-tick-stat").hidden = true;
    element("room-sample-note").hidden = true;
    element("room-sample-text").textContent = "";
    for (const id of ["room-primary-count", "room-secondary-count", "room-units-count", "room-tick"]) element(id).textContent = "—";
    element("session-row").hidden = true;
    element("generation-row").hidden = true;
    element("problem").hidden = true;
    element("return-control").hidden = true;
    element("last-updated").textContent = "";
    document.querySelector(".status-panel")?.setAttribute("data-stale", "false");
    this.deploymentPanel.hidden = true;
    this.deploymentList.replaceChildren();
    this.deploymentCreate.replaceChildren();
    this.deploymentOpen.disabled = true;
    this.roomActions.hidden = false;
    this.renderPlayers([]);
    element("plugins").replaceChildren();
    this.repaintChangedIcons();
  }

  private repaintChangedIcons(): void {
    if (!this.iconsChanged) return;
    this.repaintIcons?.();
    this.iconsChanged = false;
  }

  private renderStateBadge(id: string, state: StatusPresentation, code = ""): void {
    const badge = element(id);
    badge.className = `status-badge ${state.tone}`;
    badge.title = code ? `状态代码：${code}` : "";
    badge.dataset.state = code;
    if (badge.dataset.icon === state.icon && badge.textContent === state.label) return;
    const icon = document.createElement("i");
    icon.dataset.lucide = state.icon;
    const label = document.createElement("span");
    label.textContent = state.label;
    badge.replaceChildren(icon, label);
    badge.dataset.icon = state.icon;
    this.iconsChanged = true;
  }

  private renderIcon(id: string, name: string): void {
    const container = element(id);
    if (container.dataset.icon === name) return;
    const icon = document.createElement("i");
    icon.dataset.lucide = name;
    container.replaceChildren(icon);
    container.dataset.icon = name;
    this.iconsChanged = true;
  }

  private renderRoomMetric(primary: boolean, label: string, count: number, iconName: string): void {
    const prefix = primary ? "room-primary" : "room-secondary";
    element(`${prefix}-label`).textContent = label;
    element(`${prefix}-count`).textContent = String(count);
    this.renderIcon(`${prefix}-icon`, iconName);
  }

  private renderRoomSummary(snapshot: Snapshot, application: StatusPresentation): void {
    const room = snapshot.room;
    const deployed = (snapshot.roomSpecs?.length ?? 0) > 0 || (snapshot.rooms?.length ?? 0) > 0;
    const phase = room ? ROOM_STATES[room.state] ?? UNKNOWN_STATE : NO_ROOM;
    element("room-summary").dataset.tone = deployed ? "neutral" : phase.tone;
    element("room-name").textContent = deployed ? "部署房间" : room ? "游戏房间" : "尚未创建";
    this.renderIcon("room-icon", deployed ? "list-tree" : room ? "gamepad-2" : "door-closed");
    this.renderStateBadge("room-phase", deployed
      ? { ...NO_ROOM, label: "多房间", icon: "list-tree" } : phase, deployed ? "" : room?.state);
    element("room-stats").hidden = !deployed && room === null;
    element("room-units-stat").hidden = deployed || room?.units == null;
    element("room-tick-stat").hidden = deployed || room?.units == null;
    element("room-sample-note").hidden = true;
    element("room-sample-text").textContent = "";

    if (deployed) {
      const rooms = snapshot.rooms ?? [];
      const missing = (snapshot.roomStates ?? []).filter(state => !rooms.some(room =>
        room.cluster === state.cluster && room.server === state.server && room.instance === state.instance));
      element("room-state").textContent = "在房间资源中查看各实例状态；未确认的实例不计入已就绪数量。";
      this.renderRoomMetric(true, "房间实例", rooms.length + missing.length, "list-tree");
      this.renderRoomMetric(false, "已就绪", rooms.filter(room => room.state === "READY").length, "circle-check");
      return;
    }
    element("room-state").textContent = room ? phase.description : application.description;
    if (!room) return;
    this.renderRoomMetric(true, "房间成员", room.players.length, "users");
    this.renderRoomMetric(false, "其中观战", room.players.filter(player => player.spectator).length, "eye");
    if (room.units) {
      element("room-units-count").textContent = String(room.units.count);
      element("room-tick").textContent = String(room.units.tick);
    }
    const notes: string[] = [];
    if (room.sampleQuality && room.sampleQuality !== "FRESH") {
      const qualityNames: Record<string, string> = {
        NEVER_SAMPLED: "成员尚未完成采样，显示的人数暂不可确认。",
        STALE: "成员快照已过期，显示的人数可能不准确。",
        FAILED: "成员采样失败，显示的名册可能不是最新状态。",
      };
      notes.push(qualityNames[room.sampleQuality] ?? `快照状态未识别（${room.sampleQuality}），成员数据新鲜度未确认。`);
    }
    if (room.unitSampleFailure) notes.push(`单位采样未确认：${room.unitSampleFailure}`);
    element("room-sample-note").hidden = notes.length === 0;
    element("room-sample-text").textContent = notes.join(" ");
  }

  private availableSpecs(status: Snapshot | null): string[] {
    if (!status) return [];
    const occupied = new Set([
      ...(status.rooms ?? []).filter(room => this.isLocalRoom(room, status.localServer)).map(room => room.specId),
      ...(status.roomStates ?? []).filter(room => this.isLocalRoom(room, status.localServer)).map(room => room.specId),
    ]);
    return (status.roomSpecs ?? []).filter(spec => !occupied.has(spec));
  }

  private renderDeployment(snapshot: Snapshot): void {
    const rooms = snapshot.rooms ?? [];
    const specs = this.availableSpecs(snapshot);
    const deployed = (snapshot.roomSpecs?.length ?? 0) > 0 || rooms.length > 0;
    this.deploymentPanel.hidden = !deployed;
    this.roomActions.hidden = deployed;
    if (!deployed) return;

    const previous = this.deploymentSpec();
    this.deploymentCreate.replaceChildren();
    for (const spec of specs) {
      const option = document.createElement("option");
      option.value = spec;
      option.textContent = spec;
      this.deploymentCreate.append(option);
    }
    if (previous && specs.includes(previous)) this.deploymentCreate.value = previous;
    this.deploymentCreate.hidden = specs.length === 0;
    this.deploymentOpen.hidden = specs.length === 0;
    this.deploymentOpen.disabled = specs.length === 0;
    const missing = (snapshot.roomStates ?? []).filter(state => !rooms.some(room =>
      room.cluster === state.cluster && room.server === state.server && room.instance === state.instance));
    element("room-count").textContent = String(rooms.length + missing.length);
    this.deploymentEmpty.hidden = rooms.length + missing.length > 0;
    this.deploymentList.hidden = rooms.length + missing.length === 0;
    this.deploymentList.replaceChildren();

    for (const room of rooms) this.deploymentList.append(this.roomRow(room, snapshot.localServer));
    if (rooms.length > 0) this.iconsChanged = true;
    for (const room of missing) {
      const row = document.createElement("article");
      row.className = "deployment-room";
      const title = document.createElement("strong");
      title.textContent = `${room.specId} · ${room.process} · ${room.quality}`;
      const detail = document.createElement("p");
      detail.textContent = `${room.cluster}/${room.server} · ${room.instance} · ${room.reason ?? "暂无有效快照"}`;
      row.append(title, detail);
      this.deploymentList.append(row);
    }
  }

  private roomRow(room: DeploymentRoom, localServer: Snapshot["localServer"]): HTMLElement {
    const local = this.isLocalRoom(room, localServer);
    const row = document.createElement("article");
    row.className = `deployment-room${local ? "" : " remote"}`;
    row.dataset.state = room.state;

    const heading = document.createElement("div");
    heading.className = "deployment-room-heading";
    const identity = document.createElement("div");
    identity.className = "deployment-room-identity";
    const titleLine = document.createElement("div");
    titleLine.className = "deployment-room-title";
    const title = document.createElement("strong");
    title.textContent = room.specId;
    const state = document.createElement("span");
    state.className = `resource-state ${this.resourceTone(room.state)}`;
    state.textContent = LIFECYCLE_NAMES[room.state] ?? room.state;
    titleLine.append(title, state);
    const reference = document.createElement("span");
    reference.className = "deployment-room-reference";
    reference.textContent = `${local ? "本机" : "远端"} · ${room.cluster}/${room.server} · ${room.instance}`;
    identity.append(titleLine, reference);
    heading.append(identity);

    if (local) {
      const actions = document.createElement("div");
      actions.className = "deployment-room-actions";
      const target = { cluster: room.cluster, server: room.server, instance: room.instance };
      actions.append(
        this.resourceAction("drain", "排空", "arrow-right", target, true, room.occupied, room.state !== "READY"),
        this.resourceAction("close", "关闭", "power", target, false, room.occupied, room.state === "CLOSING"),
        this.resourceAction("restart", "重建", "hammer", target, false, room.occupied, room.state === "CLOSING"),
      );
      heading.append(actions);
    } else {
      const readOnly = document.createElement("span");
      readOnly.className = "resource-readonly";
      readOnly.textContent = `由 ${room.server} 管理`;
      heading.append(readOnly);
    }

    const facts = document.createElement("div");
    facts.className = "deployment-room-facts";
    facts.append(
      this.resourceFact("角色", room.role === "GAME" ? "游戏房" : "入口"),
      this.resourceFact("阶段", room.phase ? (PHASE_NAMES[room.phase] ?? room.phase) : "常驻"),
      this.resourceFact("准入", this.admissionName(room.admission)),
      this.resourceFact("入口", room.endpoint ? `${room.endpoint.host}:${room.endpoint.port}` : "未发布"),
    );

    const capacity = document.createElement("div");
    capacity.className = "deployment-capacity";
    const capacityHeading = document.createElement("div");
    capacityHeading.className = "capacity-heading";
    const capacityLabel = document.createElement("span");
    capacityLabel.textContent = "容量";
    const capacityValue = document.createElement("strong");
    const active = room.occupied + room.pending;
    capacityValue.textContent = `${active} / ${room.capacity}`;
    capacityHeading.append(capacityLabel, capacityValue);
    const meter = document.createElement("div");
    meter.className = "capacity-meter";
    meter.setAttribute("role", "img");
    meter.setAttribute("aria-label",
      `已占 ${room.occupied}，预留 ${room.pending}，剩余 ${Math.max(0, room.capacity - active)}`);
    const visibleSlots = Math.min(room.capacity, 24);
    for (let index = 0; index < visibleSlots; index += 1) {
      const slot = document.createElement("span");
      slot.className = "capacity-slot";
      if (index < room.occupied) slot.dataset.fill = "occupied";
      else if (index < active) slot.dataset.fill = "pending";
      else slot.dataset.fill = "free";
      meter.append(slot);
    }
    const overflow = room.capacity - visibleSlots;
    if (overflow > 0) {
      const more = document.createElement("span");
      more.className = "capacity-overflow";
      more.textContent = `+${overflow}`;
      meter.append(more);
    }
    const legend = document.createElement("div");
    legend.className = "capacity-legend";
    legend.append(
      this.capacityLegend("occupied", `已占 ${room.occupied}`),
      this.capacityLegend("pending", `预留 ${room.pending}`),
      this.capacityLegend("free", `可用 ${Math.max(0, room.capacity - active)}`),
    );
    capacity.append(capacityHeading, meter, legend);

    const tags = document.createElement("div");
    tags.className = "deployment-room-tags";
    for (const text of [
      room.content,
      local ? "本机" : "远端目录",
      room.mode ? `入口 ${room.mode}` : null,
      ...room.pools.map(pool => `池 ${pool}`),
    ]) {
      if (!text) continue;
      const tag = document.createElement("span");
      tag.className = "resource-tag";
      tag.textContent = text;
      tags.append(tag);
    }

    row.append(heading, facts, capacity, tags);
    return row;
  }

  private resourceAction(
    kind: "drain" | "close" | "restart",
    label: string,
    icon: string,
    target: { cluster: string; server: string; instance: string },
    drain: boolean,
    occupied: number,
    disabled: boolean,
  ): HTMLButtonElement {
    const button = document.createElement("button");
    button.className = `button ${kind === "close" ? "button-danger" : "button-secondary"}`;
    button.type = "button";
    button.disabled = disabled;
    button.setAttribute("aria-label", `${target.instance} ${label}`);
    if (kind === "restart") button.title = "关闭并重新创建房间；当前玩家需要重新连接";
    const graphic = document.createElement("i");
    graphic.dataset.lucide = icon;
    const text = document.createElement("span");
    text.textContent = label;
    button.append(graphic, text);
    button.addEventListener("click", () => this.onDeploymentAction?.(kind, target, drain, occupied));
    return button;
  }

  private resourceFact(label: string, value: string): HTMLElement {
    const fact = document.createElement("div");
    const term = document.createElement("span");
    term.textContent = label;
    const description = document.createElement("strong");
    description.textContent = value;
    fact.append(term, description);
    return fact;
  }

  private capacityLegend(kind: "occupied" | "pending" | "free", label: string): HTMLElement {
    const item = document.createElement("span");
    const swatch = document.createElement("i");
    swatch.dataset.fill = kind;
    const caption = document.createElement("span");
    caption.textContent = label;
    item.append(swatch, caption);
    return item;
  }

  private resourceTone(state: string): string {
    if (state === "READY") return "ready";
    if (state === "DRAINING" || state === "STARTING" || state === "CLOSING") return "busy";
    if (state === "FAILED" || state === "CLEANUP_FAILED") return "error";
    return "neutral";
  }

  private isLocalRoom(room: { cluster: string; server: string }, localServer: Snapshot["localServer"]): boolean {
    return localServer !== null && room.cluster === localServer.cluster && room.server === localServer.server;
  }

  private admissionName(admission: string): string {
    return { OPEN: "开放", HANDOFF_ONLY: "仅跳转", CLOSED: "关闭" }[admission] ?? admission;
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

  confirmAction(kind: "drain" | "close" | "restart" | "return", players: number, delay: number): Promise<boolean> {
    const content = ({
      drain: ["排空房间？", "停止接收新玩家，并在现有玩家离开后关闭此房间。", "开始排空"],
      close: ["关闭当前房间？", "关闭房间会断开所有玩家的连接，此操作无法撤销。", "关闭房间"],
      restart: ["重建当前房间？", "重建房间会替换当前房间，进行中的对局将无法继续。", "重建房间"],
      return: ["结束当前对局？", delay > 0 ? `当前对局将在 ${delay} 秒倒计时后结束并返回大厅。` : "当前对局将立即结束并返回大厅。", "返回大厅"],
    } satisfies Record<string, [string, string, string]>)[kind];
    element("dialog-title").textContent = content[0];
    element("dialog-description").textContent = content[1];
    element("dialog-players").textContent = players > 0 ? `当前房间有 ${players} 名玩家。` : "当前房间没有玩家。";
    const confirm = element<HTMLButtonElement>("dialog-confirm");
    confirm.textContent = content[2];
    confirm.className = kind === "return" || kind === "drain" ? "button button-primary" : "button button-danger-solid";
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
