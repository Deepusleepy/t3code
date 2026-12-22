// oxlint-disable effecttsgo/global-date, effecttsgo/global-timers -- passive loopback TCP/WS observer for the Android benchmark harness.
/**
 * Loopback TCP proxy that forwards every byte and reads only the client's subscribe frames. It can
 * also be a slow, dead or absent network. The local kernel completes every connect at once, so the
 * round trips of a real handshake are added to what the client sends before its first answer.
 */
import * as NodeNet from "node:net";
import * as NodeZlib from "node:zlib";

export interface WsObservedEvent {
  readonly seq: number;
  readonly epochUs: number;
  readonly monoMs: number;
  readonly tag: string;
  readonly threadId: string | null;
  readonly afterSequence: number | null;
  readonly resume: boolean;
}

export interface WsTapProxy {
  readonly port: number;
  readonly events: (sinceSeq?: number) => ReadonlyArray<WsObservedEvent>;
  readonly seq: () => number;
  readonly reset: () => number;
  readonly shape: (roundTripMs: number, handshakeRoundTrips: number) => void;
  /** Open connections stay open and never carry another byte. */
  readonly silenceOpenConnections: () => void;
  readonly refuse: (refusing: boolean) => void;
  /** Open connections the server has answered. */
  readonly answered: () => number;
  readonly close: () => Promise<void>;
}

const OBSERVED_TAGS = new Set(["orchestration.subscribeThread", "orchestration.subscribeShell"]);
const DEFLATE_TRAILER = Buffer.from([0x00, 0x00, 0xff, 0xff]);
const HEADER_END = Buffer.from("\r\n\r\n");

function extractRpcEvents(
  text: string,
  emit: (event: Omit<WsObservedEvent, "seq" | "epochUs" | "monoMs">) => void,
) {
  if (!text.includes("orchestration.subscribe")) return;
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    return;
  }
  const items = Array.isArray(parsed) ? parsed : [parsed];
  for (const item of items) {
    if (!item || typeof item !== "object" || Array.isArray(item)) continue;
    const record = item as Record<string, unknown>;
    if (record._tag !== "Request" || typeof record.tag !== "string") continue;
    if (!OBSERVED_TAGS.has(record.tag)) continue;
    const payload =
      record.payload && typeof record.payload === "object" && !Array.isArray(record.payload)
        ? (record.payload as Record<string, unknown>)
        : {};
    const threadId = typeof payload.threadId === "string" ? payload.threadId : null;
    const afterSequence =
      typeof payload.afterSequence === "number" && Number.isFinite(payload.afterSequence)
        ? payload.afterSequence
        : null;
    emit({
      tag: record.tag,
      threadId,
      afterSequence,
      resume: afterSequence !== null,
    });
  }
}

export interface WsClientTap {
  readonly onServerData: (chunk: Buffer) => void;
  readonly onClientData: (chunk: Buffer) => void;
  readonly close: () => void;
}

/** Side-channel RFC 6455 parser for one TCP connection's client-to-server frames. */
export function createWsClientTap(
  emit: (event: Omit<WsObservedEvent, "seq" | "epochUs" | "monoMs">) => void,
): WsClientTap {
  let state: "http" | "ws" | "ignore" = "http";
  let serverHead = Buffer.alloc(0);
  let clientHead = Buffer.alloc(0);
  let clientHeadDone = false;
  let wsBuf = Buffer.alloc(0);
  let clientNoContextTakeover = false;
  let persistentInflate: NodeZlib.InflateRaw | null = null;
  let inflateChain = Promise.resolve();
  let fragChunks: Buffer[] = [];
  let fragCompressed = false;
  let fragActive = false;

  const inflateMessage = (payload: Buffer): Promise<Buffer> => {
    const run = async () => {
      const input = Buffer.concat([payload, DEFLATE_TRAILER]);
      if (clientNoContextTakeover) {
        return NodeZlib.inflateRawSync(input);
      }
      if (!persistentInflate) persistentInflate = NodeZlib.createInflateRaw();
      const inflater = persistentInflate;
      return new Promise<Buffer>((resolve, reject) => {
        const out: Buffer[] = [];
        const onData = (chunk: Buffer) => out.push(chunk);
        const onError = (error: Error) => {
          cleanup();
          reject(error);
        };
        const cleanup = () => {
          inflater.off("data", onData);
          inflater.off("error", onError);
        };
        inflater.on("data", onData);
        inflater.once("error", onError);
        inflater.write(input);
        inflater.flush(NodeZlib.constants.Z_SYNC_FLUSH, () => {
          cleanup();
          resolve(Buffer.concat(out));
        });
      });
    };
    const next = inflateChain.then(run);
    inflateChain = next.then(
      () => {},
      () => {
        persistentInflate = null;
      },
    );
    return next;
  };

  const handleMessage = (payload: Buffer, compressed: boolean) => {
    if (!compressed) {
      extractRpcEvents(payload.toString("utf8"), emit);
      return;
    }
    void inflateMessage(payload)
      .then((inflated) => extractRpcEvents(inflated.toString("utf8"), emit))
      .catch(() => {});
  };

  const drainWs = () => {
    for (;;) {
      if (wsBuf.length < 2) return;
      const b0 = wsBuf[0]!;
      const b1 = wsBuf[1]!;
      const fin = (b0 & 0x80) !== 0;
      const rsv1 = (b0 & 0x40) !== 0;
      const opcode = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let len = b1 & 0x7f;
      let offset = 2;
      if (len === 126) {
        if (wsBuf.length < offset + 2) return;
        len = wsBuf.readUInt16BE(offset);
        offset += 2;
      } else if (len === 127) {
        if (wsBuf.length < offset + 8) return;
        const big = wsBuf.readBigUInt64BE(offset);
        if (big > BigInt(64 * 1024 * 1024)) {
          state = "ignore";
          wsBuf = Buffer.alloc(0);
          return;
        }
        len = Number(big);
        offset += 8;
      }
      const maskSize = masked ? 4 : 0;
      if (wsBuf.length < offset + maskSize + len) return;
      const payload = Buffer.from(wsBuf.subarray(offset + maskSize, offset + maskSize + len));
      if (masked) {
        const m0 = wsBuf[offset]!;
        const m1 = wsBuf[offset + 1]!;
        const m2 = wsBuf[offset + 2]!;
        const m3 = wsBuf[offset + 3]!;
        for (let i = 0; i < payload.length; i++) {
          const m = i % 4 === 0 ? m0 : i % 4 === 1 ? m1 : i % 4 === 2 ? m2 : m3;
          payload[i] = payload[i]! ^ m;
        }
      }
      wsBuf = wsBuf.subarray(offset + maskSize + len);

      if (opcode >= 8) continue;
      if (opcode === 1 || opcode === 2) {
        if (fin) {
          handleMessage(payload, rsv1);
        } else {
          fragActive = true;
          fragCompressed = rsv1;
          fragChunks = [payload];
        }
      } else if (opcode === 0 && fragActive) {
        fragChunks.push(payload);
        if (fin) {
          const full = Buffer.concat(fragChunks);
          const wasCompressed = fragCompressed;
          fragActive = false;
          fragCompressed = false;
          fragChunks = [];
          handleMessage(full, wasCompressed);
        }
      }
    }
  };

  return {
    onServerData(chunk: Buffer) {
      if (state !== "http") return;
      serverHead = Buffer.concat([serverHead, chunk]);
      const idx = serverHead.indexOf(HEADER_END);
      if (idx < 0) {
        if (serverHead.length > 16_384) {
          state = "ignore";
          serverHead = Buffer.alloc(0);
        }
        return;
      }
      const text = serverHead.subarray(0, idx).toString("latin1");
      serverHead = Buffer.alloc(0);
      if (!/^HTTP\/1\.[01] 101\b/i.test(text)) {
        state = "ignore";
        clientHead = Buffer.alloc(0);
        return;
      }
      const extLine = /^sec-websocket-extensions:\s*(.+)$/im.exec(text)?.[1] ?? "";
      clientNoContextTakeover = /client_no_context_takeover/i.test(extLine);
      state = "ws";
      if (clientHeadDone && wsBuf.length > 0) drainWs();
    },

    onClientData(chunk: Buffer) {
      if (state === "ignore") return;
      if (!clientHeadDone) {
        clientHead = Buffer.concat([clientHead, chunk]);
        const idx = clientHead.indexOf(HEADER_END);
        if (idx < 0) {
          if (clientHead.length > 32_768) {
            state = "ignore";
            clientHead = Buffer.alloc(0);
          }
          return;
        }
        const tail = clientHead.subarray(idx + 4);
        clientHead = Buffer.alloc(0);
        clientHeadDone = true;
        if (tail.length > 0) wsBuf = Buffer.concat([wsBuf, tail]);
        if (state === "ws" && wsBuf.length > 0) drainWs();
        return;
      }
      wsBuf = Buffer.concat([wsBuf, chunk]);
      if (state === "ws") drainWs();
    },

    close() {
      persistentInflate?.close();
      persistentInflate = null;
      wsBuf = Buffer.alloc(0);
      serverHead = Buffer.alloc(0);
      clientHead = Buffer.alloc(0);
      fragChunks = [];
    },
  };
}

export async function findFreePort(): Promise<number> {
  return new Promise((resolve, reject) => {
    const probe = NodeNet.createServer();
    probe.once("error", reject);
    probe.listen(0, "127.0.0.1", () => {
      const address = probe.address();
      const port = typeof address === "object" && address ? address.port : 0;
      probe.close((error) => (error ? reject(error) : resolve(port)));
    });
  });
}

export async function startWsTapProxy(
  listenPort: number,
  upstreamPort: number,
): Promise<WsTapProxy> {
  let seq = 0;
  let log: WsObservedEvent[] = [];
  const sockets = new Set<NodeNet.Socket>();

  const record = (event: Omit<WsObservedEvent, "seq" | "epochUs" | "monoMs">) => {
    seq += 1;
    log.push({
      seq,
      epochUs: Date.now() * 1000,
      monoMs: Math.round(performance.now()),
      ...event,
    });
    if (log.length > 5_000) log = log.slice(-2_500);
  };

  let roundTripMs = 0;
  let handshakeRoundTrips = 1;
  let refusing = false;
  const connections = new Set<{ silent: boolean; answered: boolean }>();

  const server = NodeNet.createServer((client) => {
    if (refusing) return void client.destroy();
    client.setNoDelay(true);
    const upstream = NodeNet.connect(upstreamPort, "127.0.0.1");
    upstream.setNoDelay(true);
    sockets.add(client);
    sockets.add(upstream);
    const connection = { silent: false, answered: false };
    connections.add(connection);

    const tap = createWsClientTap(record);
    const cleanup = () => {
      tap.close();
      connections.delete(connection);
      sockets.delete(client);
      sockets.delete(upstream);
    };
    /** One direction of the wire: nothing overtakes what was sent before it. */
    const wire = (delayMs: () => number) => {
      let lastDue = 0;
      return (deliver: () => void) => {
        const unlessSilent = () => {
          if (!connection.silent) deliver();
        };
        const now = performance.now();
        const due = Math.max(lastDue, now + delayMs());
        lastDue = due;
        if (due <= now) unlessSilent();
        else setTimeout(unlessSilent, due - now);
      };
    };
    const outbound = wire(
      () => roundTripMs / 2 + (connection.answered ? 0 : roundTripMs * handshakeRoundTrips),
    );
    const inbound = wire(() => roundTripMs / 2);

    client.on("data", (chunk: Buffer) => {
      outbound(() => {
        if (!upstream.destroyed && !upstream.write(chunk)) client.pause();
        try {
          tap.onClientData(chunk);
        } catch {}
      });
    });
    upstream.on("drain", () => {
      if (!client.destroyed) client.resume();
    });

    upstream.on("data", (chunk: Buffer) => {
      inbound(() => {
        connection.answered = true;
        if (!client.destroyed && !client.write(chunk)) upstream.pause();
        try {
          tap.onServerData(chunk);
        } catch {}
      });
    });
    client.on("drain", () => {
      if (!upstream.destroyed) upstream.resume();
    });

    client.on("end", () => outbound(() => upstream.end()));
    upstream.on("end", () => inbound(() => client.end()));
    client.on("error", () => upstream.destroy());
    upstream.on("error", () => inbound(() => client.destroy()));
    client.on("close", () => upstream.destroy());
    client.on("close", cleanup);
  });

  await new Promise<void>((resolve, reject) => {
    server.once("error", reject);
    server.listen(listenPort, "127.0.0.1", () => resolve());
  });

  return {
    port: listenPort,
    events: (sinceSeq = 0) => log.filter((event) => event.seq > sinceSeq),
    seq: () => seq,
    reset: () => {
      log = [];
      return seq;
    },
    shape: (roundTrip, handshakes) => {
      roundTripMs = roundTrip;
      handshakeRoundTrips = handshakes;
    },
    silenceOpenConnections: () => {
      for (const connection of connections) connection.silent = true;
    },
    refuse: (next) => {
      refusing = next;
    },
    answered: () => [...connections].filter((each) => each.answered && !each.silent).length,
    close: () =>
      new Promise<void>((resolve) => {
        for (const socket of sockets) socket.destroy();
        server.close(() => resolve());
      }),
  };
}
