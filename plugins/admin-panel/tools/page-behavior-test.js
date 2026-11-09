'use strict';

// 仅使用 Node 标准库：vm + 最小 DOM/定时器/fetch 替身，验证管理页面的异步行为。
// 不引入 npm 依赖，不启动图形浏览器，也不访问真实 HTTP。

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const SCRIPT_PATH = path.join(__dirname, '..', 'build', 'web', 'panel', 'app.js');

const SCRIPT = fs.readFileSync(SCRIPT_PATH, 'utf8');

function response(status, body) {
  return {
    status,
    ok: status >= 200 && status < 300,
    text: async function () {
      return body === undefined ? '' : JSON.stringify(body);
    }
  };
}

class FakeHeaders {
  constructor(init) {
    this.values = new Map();
    if (init instanceof FakeHeaders) {
      init.values.forEach(function (value, key) { this.values.set(key, value); }, this);
    } else if (init) {
      Object.keys(init).forEach(function (key) { this.set(key, init[key]); }, this);
    }
  }

  set(name, value) {
    this.values.set(String(name).toLowerCase(), String(value));
  }

  get(name) {
    const value = this.values.get(String(name).toLowerCase());
    return value === undefined ? null : value;
  }

  has(name) {
    return this.values.has(String(name).toLowerCase());
  }
}

class FakeElement {
  constructor(tag) {
    this.tag = tag;
    this.id = '';
    this.children = [];
    this.text = '';
    this.className = '';
    this.hidden = false;
    this.disabled = false;
    this.value = '';
    this.listeners = Object.create(null);
    this.dataset = {};
    this.parentNode = null;
  }

  addEventListener(type, listener) {
    if (!this.listeners[type]) this.listeners[type] = [];
    this.listeners[type].push(listener);
  }

  click() {
    const listeners = this.listeners.click || [];
    listeners.forEach(function (listener) { listener({}); });
    const submits = this.listeners.submit || [];
    submits.forEach(function (listener) { listener({ preventDefault() {} }); });
  }

  appendChild(child) {
    this.children.push(child);
    child.parentNode = this;
    return child;
  }

  insertBefore(child, ref) {
    if (child.parentNode && child.parentNode.removeChild) child.parentNode.removeChild(child);
    const index = ref ? this.children.indexOf(ref) : -1;
    if (index >= 0) this.children.splice(index, 0, child);
    else this.children.push(child);
    child.parentNode = this;
    return child;
  }

  removeChild(child) {
    const index = this.children.indexOf(child);
    if (index >= 0) this.children.splice(index, 1);
    return child;
  }

  replaceChildren(...children) {
    this.children = [];
    this.text = '';
    children.forEach((child) => this.appendChild(child));
  }

  prepend(child) {
    this.insertBefore(child, this.firstChild);
  }

  append(...children) {
    children.forEach((child) => this.appendChild(child));
  }

  querySelector() {
    return null;
  }

  showModal() {
    this.open = true;
  }

  close(value) {
    this.open = false;
    this.returnValue = value;
    (this.listeners.close || []).forEach((listener) => listener({}));
  }

  setAttribute(name, value) {
    this[name] = String(value);
  }

  get firstChild() {
    return this.children.length > 0 ? this.children[0] : null;
  }

  get textContent() {
    return this.text + this.children.map(function (child) { return child.textContent; }).join('');
  }

  set textContent(value) {
    this.text = String(value);
    this.children = [];
  }
}

function createHarness(options) {
  const elements = new Map();
  const requests = [];
  const timers = new Map();
  const clock = { now: 0 };
  let nextTimerId = 1;
  let uuidCounter = 0;
  let autoResponder = null;

  class FakeDate extends Date {
    constructor(...args) {
      if (args.length === 0) super(clock.now);
      else super(...args);
    }

    static now() {
      return clock.now;
    }
  }

  function schedule(listener, delay, interval) {
    const id = nextTimerId++;
    timers.set(id, {
      at: clock.now + Math.max(0, Number(delay) || 0),
      listener,
      interval
    });
    return id;
  }

  function clearTimer(id) {
    timers.delete(id);
  }

  function setTimer(listener, delay) {
    return schedule(listener, delay, null);
  }

  function setIntervalTimer(listener, delay) {
    return schedule(listener, delay, Math.max(1, Number(delay) || 1));
  }

  const document = {
    hidden: true,
    documentElement: new FakeElement('html'),
    getElementById(id) {
      if (id === 'login-form') return elements.get('connect');
      if (!elements.has(id)) elements.set(id, new FakeElement('div'));
      return elements.get(id);
    },
    querySelector() {
      return null;
    },
    querySelectorAll() {
      return [];
    },
    createElement(tag) {
      return new FakeElement(tag);
    }
  };

  ['token', 'connect', 'forget', 'refresh', 'banner', 'status', 'players',
    'open', 'close', 'restart', 'delay', 'return', 'operation', 'login', 'console'].forEach(function (id) {
    const element = new FakeElement('div');
    element.id = id;
    elements.set(id, element);
  });

  elements.get('token').value = '';
  elements.get('delay').value = '0';
  document.getElementById('action-dialog').showModal = function () {
    setTimer(() => {
      this.returnValue = 'confirm';
      (this.listeners.close || []).forEach((listener) => listener({}));
    }, 0);
  };
  elements.get('banner').hidden = true;
  elements.get('status').textContent = '尚未连接。';
  elements.get('operation').textContent = '尚未提交操作。';
  elements.get('connect').querySelector = () => new FakeElement('span');
  const initialPlayer = new FakeElement('li');
  initialPlayer.textContent = '尚未连接。';
  elements.get('players').appendChild(initialPlayer);
  const statusSummary = {
    get textContent() {
      return ['application-id', 'revision', 'session-id', 'generation', 'room-state']
        .map((id) => `${id}: ${elements.get(id).textContent}`).join('\n');
    },
    set textContent(_) {},
  };
  elements.set('status', statusSummary);

  const stored = {};
  if (options && options.token) stored['tserver-admin-token'] = options.token;
  const sessionStorage = {
    getItem(key) {
      return Object.prototype.hasOwnProperty.call(stored, key) ? stored[key] : null;
    },
    setItem(key, value) {
      stored[key] = String(value);
    },
    removeItem(key) {
      delete stored[key];
    }
  };

  const windowObject = {
    location: { pathname: '/admin/index.html' },
    crypto: {
      randomUUID() {
        uuidCounter += 1;
        return 'uuid-' + uuidCounter;
      },
      getRandomValues(array) {
        return array;
      }
    },
    sessionStorage,
    matchMedia() { return { matches: false }; },
    setTimeout: setTimer,
    clearTimeout: clearTimer,
    setInterval: setIntervalTimer,
    clearInterval: clearTimer
  };
  if (options && options.insecureOrigin) delete windowObject.crypto.randomUUID;

  function fetchImpl(url, options) {
    return new Promise(function (resolve, reject) {
      const request = {
        url: String(url),
        options: options || {},
        settled: false,
        resolve,
        reject
      };
      requests.push(request);
      if (autoResponder) {
        const automatic = autoResponder(request);
        if (automatic) {
          request.settled = true;
          resolve(automatic);
        }
      }
    });
  }

  const sandbox = {
    console,
    document,
    window: windowObject,
    Headers: FakeHeaders,
    fetch: fetchImpl,
    Date: FakeDate,
    HTMLInputElement: FakeElement,
    HTMLButtonElement: FakeElement,
    setTimeout: setTimer,
    clearTimeout: clearTimer,
    setInterval: setIntervalTimer,
    clearInterval: clearTimer
  };

  vm.createContext(sandbox);
  vm.runInContext(SCRIPT, sandbox, { filename: 'panel-app.js' });

  async function settle() {
    for (let index = 0; index < 5; index += 1) {
      await new Promise(function (resolve) { setImmediate(resolve); });
    }
  }

  async function advance(milliseconds) {
    const target = clock.now + milliseconds;
    while (true) {
      let bestId = null;
      let best = null;
      for (const entry of timers) {
        const id = entry[0];
        const timer = entry[1];
        if (timer.at > target) continue;
        if (best === null || timer.at < best.at || (timer.at === best.at && id < bestId)) {
          bestId = id;
          best = timer;
        }
      }
      if (best === null) break;
      clock.now = best.at;
      if (best.interval !== null) {
        best.at = clock.now + best.interval;
      } else {
        timers.delete(bestId);
      }
      best.listener();
      await settle();
    }
    clock.now = target;
    await settle();
  }

  async function respond(predicate, status, body) {
    const request = requests.find(function (candidate) {
      return !candidate.settled && predicate(candidate);
    });
    if (!request) throw new Error('没有匹配的待处理请求');
    request.settled = true;
    request.resolve(response(status, body));
    await settle();
    return request;
  }

  function pending(predicate) {
    return requests.filter(function (request) {
      return !request.settled && predicate(request);
    });
  }

  return {
    clock,
    document,
    requests,
    el(id) { return elements.get(id); },
    storage: sessionStorage,
    settle,
    advance,
    respond,
    pending,
    setAutoResponder(fn) { autoResponder = fn; }
  };
}

function isStatus(request) {
  return request.options.method === 'GET' && request.url.endsWith('/api/v1/status');
}

function isOperation(request) {
  return request.options.method === 'GET' && request.url.includes('/api/v1/operations/');
}

function isPost(request, suffix) {
  return request.options.method === 'POST' && request.url.endsWith('/api/v1' + suffix);
}

function authorization(request) {
  return request.options.headers.get('authorization');
}

function player(name) {
  return {
    playerId: 'p-' + name,
    joinSequence: 1,
    name,
    controller: true,
    spectator: false
  };
}

function roomBody(players) {
  return {
    context: { sessionId: 's-1', generation: 1 },
    state: 'LOBBY',
    players: players || []
  };
}

function snapshot(applicationId, players, room, revision) {
  return {
    host: { applicationId, revision: revision === undefined ? 4 : revision },
    state: 'READY',
    room: room || null,
    problem: null
  };
}

function returnAction(delaySeconds) {
  return {
    type: 'RETURN_TO_LOBBY',
    expectedHost: { applicationId: 'app-1', revision: 4 },
    expectedRoom: { sessionId: 's-1', generation: 1 },
    delaySeconds
  };
}

function operationBody(applicationId, sequence, state, action) {
  return {
    id: { applicationId, sequence },
    action: action || { type: 'OPEN_ROOM', expectedHost: { applicationId, revision: 4 } },
    state,
    createdAt: '2026-10-25T01:02:03Z',
    updatedAt: '2026-10-25T01:02:04Z',
    failure: null,
    detail: null
  };
}

async function connectWithRoom(harness, token) {
  const players = [player('Alice')];
  harness.el('token').value = token || 'token-A';
  harness.el('connect').click();
  await harness.settle();
  await harness.respond(
    function (request) {
      return isStatus(request) && authorization(request) === 'Bearer ' + (token || 'token-A');
    },
    200,
    snapshot('app-1', players, roomBody(players))
  );
  assert.ok(harness.el('status').textContent.includes('app-1'));
  assert.ok(harness.el('players').textContent.includes('Alice'));
}

async function startReturn(harness, delaySeconds, sequence) {
  harness.el('delay').value = String(delaySeconds);
  harness.el('return').click();
  await harness.settle();
  await harness.advance(0);
  await harness.respond(
    function (request) { return isPost(request, '/room/return'); },
    202,
    { operationId: { applicationId: 'app-1', sequence } }
  );
  await harness.respond(
    function (request) { return isStatus(request); },
    200,
    snapshot('app-1', [], roomBody([]))
  );
  await harness.settle();
}

async function testLateConnectResponseIsIgnored() {
  const harness = createHarness();

  harness.el('token').value = 'token-A';
  harness.el('connect').click();
  await harness.settle();
  assert.strictEqual(harness.pending(function (request) {
    return isStatus(request) && authorization(request) === 'Bearer token-A';
  }).length, 1);

  harness.el('token').value = 'token-B';
  harness.el('connect').click();
  await harness.settle();
  assert.strictEqual(harness.pending(isStatus).length, 2);

  await harness.respond(
    function (request) { return isStatus(request) && authorization(request) === 'Bearer token-B'; },
    200,
    snapshot('app-B', [player('Bob')], roomBody([player('Bob')]))
  );
  assert.ok(harness.el('status').textContent.includes('app-B'));
  assert.ok(harness.el('players').textContent.includes('Bob'));

  // 旧 connect 的响应晚到：不得覆盖新登录的状态或玩家。
  await harness.respond(
    function (request) { return isStatus(request) && authorization(request) === 'Bearer token-A'; },
    200,
    snapshot('app-A', [player('Mallory')], roomBody([player('Mallory')]))
  );
  assert.ok(!harness.el('status').textContent.includes('app-A'));
  assert.ok(!harness.el('players').textContent.includes('Mallory'));
  assert.ok(harness.el('status').textContent.includes('app-B'));
  assert.ok(harness.el('players').textContent.includes('Bob'));
}

async function testForgetFencesInFlightRefresh() {
  const harness = createHarness();
  await connectWithRoom(harness);

  harness.el('refresh').click();
  await harness.settle();
  assert.strictEqual(harness.pending(isStatus).length, 1);

  harness.el('forget').click();
  assert.strictEqual(harness.el('token').value, '');
  assert.ok(harness.el('status').textContent.includes('尚未连接'));
  assert.ok(!harness.el('players').textContent.includes('Alice'));

  // 清除 token 后旧 refresh 才返回：不得重新显示状态或玩家。
  await harness.respond(
    isStatus,
    200,
    snapshot('app-1', [player('Mallory')], roomBody([player('Mallory')]))
  );
  assert.ok(harness.el('status').textContent.includes('尚未连接'));
  assert.ok(!harness.el('players').textContent.includes('Mallory'));
    assert.ok(harness.el('operation').textContent.includes('尚未提交操作'));
}

async function testForgetFencesInFlightPoll() {
  const harness = createHarness();
  await connectWithRoom(harness);
  await startReturn(harness, 10, 7);

  await harness.advance(800);
  assert.strictEqual(harness.pending(isOperation).length, 1);

  harness.el('forget').click();
  assert.ok(harness.el('operation').textContent.includes('尚未提交操作'));

  // 旧 poll 回调晚到：不得把已清除的操作结果写回页面。
  await harness.respond(
    isOperation,
    200,
    operationBody('app-1', 7, 'RUNNING', returnAction(10))
  );
  assert.ok(harness.el('operation').textContent.includes('尚未提交操作'));
  assert.ok(!harness.el('status').textContent.includes('app-1'));
}

async function testNewLoginFencesInFlightPoll() {
  const harness = createHarness();
  await connectWithRoom(harness, 'token-A');
  await startReturn(harness, 10, 13);

  await harness.advance(800);
  assert.strictEqual(harness.pending(isOperation).length, 1);

  // 旧身份的操作查询仍在途中时切换 token；新登录必须先完成并保持自己的状态。
  harness.el('token').value = 'token-B';
  harness.el('connect').click();
  await harness.settle();
  await harness.respond(
    function (request) {
      return isStatus(request) && authorization(request) === 'Bearer token-B';
    },
    200,
    snapshot('app-B', [player('Bob')], roomBody([player('Bob')]))
  );
  assert.ok(harness.el('status').textContent.includes('app-B'));
  assert.ok(harness.el('players').textContent.includes('Bob'));

  await harness.respond(
    isOperation,
    200,
    operationBody('app-1', 13, 'RUNNING', returnAction(10))
  );
  assert.ok(harness.el('status').textContent.includes('app-B'));
  assert.ok(harness.el('players').textContent.includes('Bob'));
  assert.ok(harness.el('operation').textContent.includes('尚未提交操作'));
}

async function testStaleAuthAndErrorResponsesDoNotAffectNewLogin() {
  const harness = createHarness();

  harness.el('token').value = 'token-A';
  harness.el('connect').click();
  await harness.settle();
  harness.el('refresh').click();
  await harness.settle();
  assert.strictEqual(harness.pending(function (request) {
    return isStatus(request) && authorization(request) === 'Bearer token-A';
  }).length, 2);

  harness.el('token').value = 'token-B';
  harness.el('connect').click();
  await harness.settle();
  await harness.respond(
    function (request) {
      return isStatus(request) && authorization(request) === 'Bearer token-B';
    },
    200,
    snapshot('app-B', [player('Bob')], roomBody([player('Bob')]))
  );

  // 旧 token 的 401 不能清掉新 token；旧错误也不能覆盖新登录的提示。
  await harness.respond(
    function (request) {
      return isStatus(request) && authorization(request) === 'Bearer token-A';
    },
    401,
    { error: 'UNAUTHORIZED', message: '旧身份已失效' }
  );
  assert.strictEqual(harness.el('token').value, 'token-B');
  assert.ok(harness.el('status').textContent.includes('app-B'));
  assert.ok(!harness.el('banner').textContent.includes('未认证'));

  await harness.respond(
    function (request) {
      return isStatus(request) && authorization(request) === 'Bearer token-A';
    },
    500,
    { error: 'OLD_ERROR', message: '旧请求错误' }
  );
  assert.ok(harness.el('status').textContent.includes('app-B'));
  assert.ok(!harness.el('banner').textContent.includes('OLD_ERROR'));
  assert.ok(!harness.el('banner').textContent.includes('旧请求错误'));
}

async function testOlderStatusResponseCannotOverwriteNewer() {
  const harness = createHarness();
  await connectWithRoom(harness);

  // 两次手动刷新重叠：后发请求先返回，先发请求后返回。
  harness.el('refresh').click();
  await harness.settle();
  harness.el('refresh').click();
  await harness.settle();
  const pending = harness.pending(isStatus);
  assert.strictEqual(pending.length, 2);

  await harness.respond(
    function (request) { return request === pending[1]; },
    200,
    snapshot('app-1', [], null, 8)
  );
  assert.ok(harness.el('revision').textContent.includes('8'));

  await harness.respond(
    function (request) { return request === pending[0]; },
    200,
    snapshot('app-1', [player('Alice')], roomBody([player('Alice')]), 4)
  );
  // 旧响应不能把 revision、房间和玩家列表回退到刷新前。
  assert.ok(harness.el('revision').textContent.includes('8'));
  assert.ok(!harness.el('status').textContent.includes('sessionId'));
  assert.ok(!harness.el('players').textContent.includes('Alice'));
}

async function testLongDelayKeepsPollingPastOldLimit() {
  const harness = createHarness();
  await connectWithRoom(harness);
  await startReturn(harness, 3600, 9);
  harness.setAutoResponder(function (request) {
    return isOperation(request)
      ? response(200, operationBody('app-1', 9, 'RUNNING', returnAction(3600)))
      : null;
  });

  await harness.advance(800);
  assert.ok(harness.el('operation').textContent.includes('执行中'));
  assert.ok(harness.el('operation').textContent.includes('本次观察期至'));
  assert.ok(harness.el('operation').textContent.includes('不会静默停止'));

  // 远超旧的 20 次上限；仍处于 3600 秒延迟 + 宽限的观察期内。
  await harness.advance(25 * 15000);
  const polls = harness.requests.filter(isOperation).length;
  assert.ok(polls > 20, '应超过旧的 20 次限制，实际 ' + polls);
  assert.ok(harness.el('operation').textContent.includes('执行中'));
  assert.ok(!harness.el('operation').textContent.includes('已超出本次观察期'));

  await harness.advance(15000);
  assert.ok(harness.requests.filter(isOperation).length > polls, '观察期内应继续查询');
}

async function testObservationWindowEndsExplicitlyAndKeepsPolling() {
  const harness = createHarness();
  await connectWithRoom(harness);
  await startReturn(harness, 1, 11);
  harness.setAutoResponder(function (request) {
    return isOperation(request)
      ? response(200, operationBody('app-1', 11, 'RUNNING', returnAction(1)))
      : null;
  });

  await harness.advance(800);
  assert.ok(harness.el('operation').textContent.includes('本次观察期至'));

  // 1 秒延迟 + 120 秒确认宽限；越过观察期后必须明确提示且继续查询。
  await harness.advance(122000);
  assert.ok(harness.el('operation').textContent.includes('已超出本次观察期'));

  const before = harness.requests.filter(isOperation).length;
  await harness.advance(15000);
  assert.ok(harness.requests.filter(isOperation).length > before, '超出观察期后仍应继续查询');
}

async function testUnknownDeploymentRoomRemainsVisible() {
  const harness = createHarness();
  harness.el('token').value = 'token-A';
  harness.el('connect').click();
  await harness.settle();
  const status = snapshot('app-1', [], null);
  status.localServer = { cluster: 'test', server: 'a' };
  status.roomSpecs = ['game-0'];
  status.rooms = [];
  status.roomStates = [{ cluster: 'test', server: 'a', specId: 'game-0', instance: 'i-1',
    role: 'GAME', process: 'ALIVE', quality: 'STALE', reason: 'SNAPSHOT_STALE', sampleAgeMillis: 8000 }];
  await harness.respond(isStatus, 200, status);
  assert.ok(harness.el('deployment-room-list').textContent.includes('SNAPSHOT_STALE'));
  assert.ok(harness.el('deployment-room-list').textContent.includes('game-0'));
  assert.strictEqual(harness.el('deployment-open').disabled, true);
}

async function testConsoleReplacesLoginAfterConnect() {
  const harness = createHarness();
  await harness.settle();
  assert.strictEqual(harness.el('login').hidden, false);
  assert.strictEqual(harness.el('console').hidden, true);
  assert.strictEqual(harness.el('forget').hidden, true);

  harness.el('token').value = 'token-A';
  harness.el('connect').click();
  await harness.settle();
  assert.strictEqual(harness.el('console').hidden, true, '成功前仍停留在登录页');

  await harness.respond(isStatus, 200, snapshot('app-1', [], null));
  assert.strictEqual(harness.el('login').hidden, true);
  assert.strictEqual(harness.el('console').hidden, false);
  assert.strictEqual(harness.el('forget').hidden, false);
  assert.ok(harness.el('status').textContent.includes('app-1'));

  harness.el('forget').click();
  assert.strictEqual(harness.el('login').hidden, false);
  assert.strictEqual(harness.el('console').hidden, true);
  assert.strictEqual(harness.el('token').value, '');
}

async function testSavedTokenReconnectsAfterReload() {
  const harness = createHarness({ token: 'token-A' });
  await harness.settle();
  assert.strictEqual(harness.el('token').value, 'token-A');
  assert.strictEqual(harness.pending(isStatus).length, 1);

  await harness.respond(isStatus, 200, snapshot('app-1', [], null));
  assert.ok(harness.el('status').textContent.includes('app-1'));
  assert.strictEqual(harness.storage.getItem('tserver-admin-token'), 'token-A');
}

async function testRejectedTokenIsForgotten() {
  const harness = createHarness({ token: 'bad-token' });
  await harness.settle();
  await harness.respond(
    isStatus,
    401,
    { error: 'UNAUTHORIZED', message: '未认证' }
  );
  assert.strictEqual(harness.el('token').value, '');
  assert.strictEqual(harness.storage.getItem('tserver-admin-token'), null);
  assert.ok(harness.el('status').textContent.includes('尚未连接'));
}

async function testForgetRemovesSavedToken() {
  const harness = createHarness();
  await connectWithRoom(harness);
  assert.strictEqual(harness.storage.getItem('tserver-admin-token'), 'token-A');

  harness.el('forget').click();
  assert.strictEqual(harness.storage.getItem('tserver-admin-token'), null);
  assert.strictEqual(harness.el('token').value, '');
}

async function testRefreshDoesNotRestoreOldOperation() {
  const harness = createHarness();
  await connectWithRoom(harness);
  harness.storage.setItem('tserver-admin-operation', JSON.stringify(operationBody('app-1', 1, 'COMPLETED')));
  await startReturn(harness, 10, 2);
  assert.ok(harness.el('operation').textContent.includes('#2'));
  await harness.advance(800);
  await harness.respond(isOperation, 200, operationBody('app-1', 2, 'RUNNING', returnAction(10)));
  harness.el('refresh').click();
  await harness.settle();
  await harness.respond(isStatus, 200, snapshot('app-1', [], roomBody([])));
  assert.ok(harness.el('operation').textContent.includes('#2'));
  assert.ok(!harness.el('operation').textContent.includes('刷新页面之前'));
}

async function testRefreshCannotUnlockPendingAction() {
  const harness = createHarness();
  await connectWithRoom(harness);
  harness.el('return').click();
  await harness.advance(0);
  assert.strictEqual(harness.pending((request) => isPost(request, '/room/return')).length, 1);
  harness.el('refresh').click();
  await harness.settle();
  await harness.respond(isStatus, 200, snapshot('app-1', [], roomBody([])));
  assert.strictEqual(harness.el('return').disabled, true);
  // Invoke the handler even when the fake DOM button is disabled: the state guard must also hold.
  harness.el('return').click();
  await harness.advance(0);
  assert.strictEqual(harness.requests.filter((request) => isPost(request, '/room/return')).length, 1);
  await harness.respond((request) => isPost(request, '/room/return'), 202,
    { operationId: { applicationId: 'app-1', sequence: 3 } });
  await harness.respond(isStatus, 200, snapshot('app-1', [], roomBody([])));
  assert.strictEqual(harness.el('return').disabled, false);
}

async function testActionWithoutRandomUUID() {
  const harness = createHarness({ insecureOrigin: true });
  await connectWithRoom(harness);
  await startReturn(harness, 10, 4);
  const request = harness.requests.find((candidate) => isPost(candidate, '/room/return'));
  assert.match(request.options.headers.get('Idempotency-Key'), /^[0-9a-f]{32}$/);
}

async function renderSnapshotForSummary(value) {
  const harness = createHarness();
  await harness.settle();
  harness.el('token').value = 'token-summary';
  harness.el('connect').click();
  await harness.settle();
  await harness.respond(isStatus, 200, value);
  return harness;
}

async function testRoomStateLocalizationAndIcons() {
  const states = [
    ['OPENING', '创建中', 'loader-circle', 'warning'],
    ['LOBBY', '大厅中', 'door-open', 'success'],
    ['IN_MATCH', '对局中', 'swords', 'success'],
    ['CLOSING', '关闭中', 'power', 'warning'],
    ['CLEANUP_FAILED', '清理失败', 'triangle-alert', 'error'],
    ['FUTURE_STATE', '状态未知', 'circle-help', 'neutral'],
  ];
  for (const [code, label, icon, tone] of states) {
    const value = snapshot('app-summary', [], null);
    value.room = roomBody([]);
    value.room.state = code;
    const harness = await renderSnapshotForSummary(value);
    assert.strictEqual(harness.el('room-phase').textContent, label);
    assert.strictEqual(harness.el('room-phase').dataset.icon, icon);
    assert.strictEqual(harness.el('room-phase').title, '状态代码：' + code);
    assert.strictEqual(harness.el('room-summary').dataset.tone, tone);
    assert.strictEqual(harness.el('room-icon').dataset.icon, 'gamepad-2');
    assert.strictEqual(harness.el('application-state').textContent, '运行正常');
    assert.strictEqual(harness.el('application-state').dataset.icon, 'circle-check');
  }
}

async function testSummaryMetricsAndSampleWarnings() {
  const value = snapshot('app-summary', [], null);
  value.room = roomBody([]);
  value.room.state = 'IN_MATCH';
  value.room.sampleQuality = 'STALE';
  value.room.unitSampleFailure = 'engine sample <unconfirmed>';
  value.room.players = [
    { playerId: '1', joinSequence: 1, name: 'Player', controller: true, spectator: false },
    { playerId: '2', joinSequence: 2, name: 'Observer', controller: false, spectator: true },
  ];
  value.room.units = {
    tick: 720, sampledAt: '2026-11-08T06:00:00Z', count: 42, byOwner: [], byType: [],
  };
  const harness = await renderSnapshotForSummary(value);
  assert.strictEqual(harness.el('room-primary-count').textContent, '2');
  assert.strictEqual(harness.el('room-secondary-count').textContent, '1');
  assert.strictEqual(harness.el('room-units-count').textContent, '42');
  assert.strictEqual(harness.el('room-tick').textContent, '720');
  assert.strictEqual(harness.el('room-stats').hidden, false);
  assert.strictEqual(harness.el('room-units-stat').hidden, false);
  assert.strictEqual(harness.el('room-sample-note').hidden, false);
  assert.ok(harness.el('room-sample-text').textContent.includes('成员快照已过期'));
  assert.ok(harness.el('room-sample-text').textContent.includes(value.room.unitSampleFailure));

  harness.el('refresh').click();
  await harness.settle();
  const fresh = snapshot('app-summary', [], null);
  fresh.room = roomBody([]);
  fresh.room.sampleQuality = 'FRESH';
  await harness.respond(isStatus, 200, fresh);
  assert.strictEqual(harness.el('room-phase').textContent, '大厅中');
  assert.strictEqual(harness.el('room-sample-note').hidden, true);
  assert.strictEqual(harness.el('room-units-stat').hidden, true);
  assert.strictEqual(harness.el('room-tick-stat').hidden, true);
  assert.strictEqual(harness.el('room-primary-count').textContent, '0');
  harness.el('forget').click();
  assert.strictEqual(harness.el('application-state').textContent, '未连接');
  assert.strictEqual(harness.el('room-phase').textContent, '未创建');
  assert.strictEqual(harness.el('room-icon').dataset.icon, 'door-closed');
  assert.strictEqual(harness.el('room-stats').hidden, true);
}

async function testEmptyRoomUsesActualApplicationState() {
  const states = [
    ['STARTING', '启动中', '服务器正在启动'],
    ['READY', '运行正常', '可以创建新房间'],
    ['STOPPING', '停止中', '服务器正在停止'],
    ['FAILED', '运行异常', '服务器运行异常'],
    ['FUTURE_STATE', '状态未知', '未识别的状态'],
  ];
  for (const [code, label, description] of states) {
    const value = snapshot('app-summary', [], null);
    value.state = code;
    value.room = null;
    const harness = await renderSnapshotForSummary(value);
    assert.strictEqual(harness.el('application-state').textContent, label);
    assert.strictEqual(harness.el('room-phase').textContent, '未创建');
    assert.strictEqual(harness.el('room-stats').hidden, true);
    assert.ok(harness.el('room-state').textContent.includes(description));
  }
}

async function testDeploymentSummaryDoesNotTreatAllRoomsAsReady() {
  const value = snapshot('app-summary', [], null);
  value.room = null;
  value.roomSpecs = ['games-0', 'games-1', 'games-2'];
  const base = { cluster: 'local', server: 'worker', role: 'GAME', phase: 'LOBBY', admission: 'OPEN',
    protocol: 'official115', content: 'vanilla-115', mode: null, pools: [], endpoint: null,
    occupied: 0, pending: 0, capacity: 10 };
  value.rooms = [
    { ...base, specId: 'games-0', instance: 'ready', state: 'READY' },
    { ...base, specId: 'games-1', instance: 'starting', state: 'STARTING' },
  ];
  value.roomStates = [
    { cluster: 'local', server: 'worker', instance: 'ready', specId: 'games-0', process: 'ALIVE', quality: 'FRESH', role: 'GAME', reason: null },
    { cluster: 'local', server: 'worker', instance: 'unknown', specId: 'games-2', process: 'UNKNOWN', quality: 'STALE', role: 'GAME', reason: null },
  ];
  const harness = await renderSnapshotForSummary(value);
  assert.strictEqual(harness.el('room-phase').textContent, '多房间');
  assert.strictEqual(harness.el('room-primary-label').textContent, '房间实例');
  assert.strictEqual(harness.el('room-primary-count').textContent, '3');
  assert.strictEqual(harness.el('room-secondary-label').textContent, '已就绪');
  assert.strictEqual(harness.el('room-secondary-count').textContent, '1');
  assert.strictEqual(harness.el('room-stats').hidden, false);
  assert.strictEqual(harness.el('room-icon').dataset.icon, 'list-tree');
}

async function main() {
  const tests = [
    ['localized room states have semantic icons', testRoomStateLocalizationAndIcons],
    ['room metrics and stale sample warnings stay separate', testSummaryMetricsAndSampleWarnings],
    ['empty room respects actual application state', testEmptyRoomUsesActualApplicationState],
    ['deployment summary distinguishes ready from unknown', testDeploymentSummaryDoesNotTreatAllRoomsAsReady],
    ['late old connect response is ignored', testLateConnectResponseIsIgnored],
    ['forget fences in-flight refresh', testForgetFencesInFlightRefresh],
    ['forget fences in-flight poll', testForgetFencesInFlightPoll],
    ['new login fences in-flight poll', testNewLoginFencesInFlightPoll],
    ['stale auth and error responses do not affect new login',
      testStaleAuthAndErrorResponsesDoNotAffectNewLogin],
    ['older status response cannot overwrite newer', testOlderStatusResponseCannotOverwriteNewer],
    ['long delay keeps polling past old limit', testLongDelayKeepsPollingPastOldLimit],
    ['observation window ends explicitly and keeps polling',
      testObservationWindowEndsExplicitlyAndKeepsPolling],
    ['unknown deployment room remains visible', testUnknownDeploymentRoomRemainsVisible],
    ['console replaces login after connect', testConsoleReplacesLoginAfterConnect],
    ['saved token reconnects after reload', testSavedTokenReconnectsAfterReload],
    ['rejected token is forgotten', testRejectedTokenIsForgotten],
    ['forget removes saved token', testForgetRemovesSavedToken],
    ['refresh does not restore an old operation', testRefreshDoesNotRestoreOldOperation],
    ['refresh cannot unlock an in-flight action', testRefreshCannotUnlockPendingAction],
    ['HTTP LAN origin can submit without randomUUID', testActionWithoutRandomUUID]
  ];
  let failures = 0;
  for (const entry of tests) {
    const name = entry[0];
    const test = entry[1];
    try {
      await test();
      console.log('PASS ' + name);
    } catch (error) {
      failures += 1;
      console.error('FAIL ' + name);
      console.error(error && error.stack ? error.stack : error);
    }
  }
  if (failures > 0) {
    console.error(failures + ' test(s) failed');
    process.exitCode = 1;
  } else {
    console.log('all ' + tests.length + ' page behavior tests passed');
  }
}

main();
