export interface OperationId {
  applicationId: string;
  sequence: number;
}

export interface Player {
  playerId: string;
  joinSequence: number;
  name: string;
  controller: boolean;
  spectator: boolean;
}

export interface UnitSummary {
  tick: number;
  sampledAt: string;
  count: number;
  byOwner: { ownerSlot: number | null; count: number }[];
  byType: { typeKey: string; count: number }[];
}

export interface Room {
  context: { sessionId: string; generation: number };
  state: string;
  sampleQuality?: string;
  players: Player[];
  units: UnitSummary | null;
  unitSampleFailure: string | null;
}

export interface DeploymentRoom {
  specId: string;
  instance: string;
  cluster: string;
  server: string;
  role: string;
  state: string;
  phase: string | null;
  admission: string;
  protocol: string;
  content: string;
  mode: string | null;
  pools: string[];
  endpoint: { host: string; port: number; query: string | null } | null;
  occupied: number;
  pending: number;
  capacity: number;
}

export interface RuntimeRoomState {
  specId: string;
  instance: string;
  cluster: string;
  server: string;
  role: string;
  process: string;
  quality: string;
  reason: string | null;
  sampleAgeMillis: number | null;
}

export interface Snapshot {
  roomStates?: RuntimeRoomState[];
  roomSpecs?: string[];
  rooms?: DeploymentRoom[];
  localServer: { cluster: string; server: string } | null;
  host: { applicationId: string; revision: number };
  state: string;
  room: Room | null;
  problem: { kind: string; message: string } | null;
  plugins: { id: string | null; file: string; state: string; code: string; detail: string }[];
}

export interface OperationAction {
  type?: string;
  expectedHost?: { applicationId: string; revision: number };
  expectedRoom?: { sessionId: string; generation: number };
  delaySeconds?: number;
}

export interface Operation {
  id: OperationId;
  action: OperationAction | null;
  state: string;
  createdAt: string;
  updatedAt: string;
  failure: string | null;
  detail: string | null;
}

export type JsonObject = Record<string, unknown>;

function object(value: unknown, label: string): JsonObject {
  if (typeof value !== "object" || value === null || Array.isArray(value)) {
    throw new Error(`${label} 响应格式无效`);
  }
  return value as JsonObject;
}

function text(value: unknown, label: string): string {
  if (typeof value !== "string") throw new Error(`${label} 响应格式无效`);
  return value;
}

function number(value: unknown, label: string): number {
  if (typeof value !== "number" || !Number.isFinite(value)) {
    throw new Error(`${label} 响应格式无效`);
  }
  return value;
}

function optionalNumber(value: unknown): number | undefined {
  return typeof value === "number" && Number.isFinite(value) ? value : undefined;
}

function nullableText(value: unknown, label: string): string | null {
  if (value === null || value === undefined) return null;
  return text(value, label);
}

export function parseOperationId(value: unknown): OperationId {
  const id = object(value, "operationId");
  return {
    applicationId: text(id.applicationId, "applicationId"),
    sequence: number(id.sequence, "sequence"),
  };
}

export function parseSnapshot(value: unknown): Snapshot {
  const root = object(value, "状态");
  const host = object(root.host, "host");
  let localServer: Snapshot["localServer"] = null;
  if (root.localServer !== null && root.localServer !== undefined) {
    const source = object(root.localServer, "localServer");
    localServer = {
      cluster: text(source.cluster, "localServer.cluster"),
      server: text(source.server, "localServer.server"),
    };
  }
  let room: Room | null = null;
  if (root.room !== null && root.room !== undefined) {
    const source = object(root.room, "room");
    const context = object(source.context, "room.context");
    if (!Array.isArray(source.players)) throw new Error("players 响应格式无效");
    const players = source.players.map((value): Player => {
      const player = object(value, "player");
      return {
        playerId: text(player.playerId, "playerId"),
        joinSequence: number(player.joinSequence, "joinSequence"),
        name: text(player.name, "player.name"),
        controller: player.controller === true,
        spectator: player.spectator === true,
      };
    });
    let units: UnitSummary | null = null;
    if (source.units !== null && source.units !== undefined) {
      const value = object(source.units, "room.units");
      if (!Array.isArray(value.byOwner) || !Array.isArray(value.byType)) {
        throw new Error("room.units 汇总响应格式无效");
      }
      units = {
        tick: number(value.tick, "room.units.tick"),
        sampledAt: text(value.sampledAt, "room.units.sampledAt"),
        count: number(value.count, "room.units.count"),
        byOwner: value.byOwner.map(ownerValue => {
          const owner = object(ownerValue, "room.units.byOwner");
          return {
            ownerSlot: owner.ownerSlot === null ? null : number(owner.ownerSlot, "room.units.byOwner.ownerSlot"),
            count: number(owner.count, "room.units.byOwner.count"),
          };
        }),
        byType: value.byType.map(typeValue => {
          const type = object(typeValue, "room.units.byType");
          return {
            typeKey: text(type.typeKey, "room.units.byType.typeKey"),
            count: number(type.count, "room.units.byType.count"),
          };
        }),
      };
    }
    room = {
      context: {
        sessionId: text(context.sessionId, "sessionId"),
        generation: number(context.generation, "generation"),
      },
      state: text(source.state, "room.state"),
      sampleQuality: typeof source.sampleQuality === "string" ? source.sampleQuality : undefined,
      players,
      units,
      unitSampleFailure: nullableText(source.unitSampleFailure, "room.unitSampleFailure"),
    };
  }
  let problem: Snapshot["problem"] = null;
  if (root.problem !== null && root.problem !== undefined) {
    const source = object(root.problem, "problem");
    problem = { kind: text(source.kind, "problem.kind"), message: text(source.message, "problem.message") };
  }
  return {
    host: {
      applicationId: text(host.applicationId, "applicationId"),
      revision: number(host.revision, "revision"),
    },
    state: text(root.state, "state"),
    room,
    localServer,
    roomSpecs: Array.isArray(root.roomSpecs) ? root.roomSpecs.map(v => text(v, "roomSpecs")) : [],
    rooms: Array.isArray(root.rooms) ? root.rooms.map(value => {
      const r = object(value, "rooms");
      const endpoint = r.endpoint === null || r.endpoint === undefined
        ? null
        : (() => {
          const source = object(r.endpoint, "rooms.endpoint");
          return {
            host: text(source.host, "rooms.endpoint.host"),
            port: number(source.port, "rooms.endpoint.port"),
            query: nullableText(source.query, "rooms.endpoint.query"),
          };
        })();
      return { specId: text(r.specId, "specId"), instance: text(r.instance, "instance"), cluster: text(r.cluster, "cluster"),
        server: text(r.server, "server"), role: text(r.role, "role"), state: text(r.state, "state"),
        phase: nullableText(r.phase, "phase"), admission: text(r.admission, "admission"),
        protocol: text(r.protocol, "protocol"), content: text(r.content, "content"),
        mode: nullableText(r.mode, "mode"),
        pools: Array.isArray(r.pools) ? r.pools.map(pool => text(pool, "pools")) : [],
        endpoint,
        occupied: number(r.occupied, "occupied"), pending: number(r.pending, "pending"), capacity: number(r.capacity, "capacity") };
    }) : [],
    roomStates: Array.isArray(root.roomStates) ? root.roomStates.map(value => {
      const r = object(value, "roomStates");
      return { specId: text(r.specId, "specId"), instance: text(r.instance, "instance"),
        cluster: text(r.cluster, "cluster"), server: text(r.server, "server"), role: text(r.role, "role"),
        process: text(r.process, "process"), quality: text(r.quality, "quality"),
        reason: nullableText(r.reason, "reason"),
        sampleAgeMillis: r.sampleAgeMillis == null ? null : number(r.sampleAgeMillis, "sampleAgeMillis") };
    }) : [],
    problem,
    plugins: Array.isArray(root.plugins) ? root.plugins.map(value => {
      const plugin = object(value, "plugin");
      return { id: typeof plugin.id === "string" ? plugin.id : null,
        file: text(plugin.file, "plugin.file"), state: text(plugin.state, "plugin.state"),
        code: text(plugin.code, "plugin.code"), detail: text(plugin.detail, "plugin.detail") };
    }) : [],
  };
}

export function parseOperation(value: unknown): Operation {
  const root = object(value, "操作");
  let action: OperationAction | null = null;
  if (root.action !== null && root.action !== undefined) {
    const source = object(root.action, "action");
    action = {
      type: typeof source.type === "string" ? source.type : undefined,
      delaySeconds: optionalNumber(source.delaySeconds),
    };
    if (source.expectedHost !== null && source.expectedHost !== undefined) {
      const host = object(source.expectedHost, "expectedHost");
      action.expectedHost = {
        applicationId: text(host.applicationId, "expectedHost.applicationId"),
        revision: number(host.revision, "expectedHost.revision"),
      };
    }
    if (source.expectedRoom !== null && source.expectedRoom !== undefined) {
      const room = object(source.expectedRoom, "expectedRoom");
      action.expectedRoom = {
        sessionId: text(room.sessionId, "expectedRoom.sessionId"),
        generation: number(room.generation, "expectedRoom.generation"),
      };
    }
  }
  return {
    id: parseOperationId(root.id),
    action,
    state: text(root.state, "operation.state"),
    createdAt: text(root.createdAt, "createdAt"),
    updatedAt: text(root.updatedAt, "updatedAt"),
    failure: typeof root.failure === "string" ? root.failure : null,
    detail: typeof root.detail === "string" ? root.detail : null,
  };
}
