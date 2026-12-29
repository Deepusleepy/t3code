// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-console -- a build tool generate.sh runs inside the contracts package, outside any Effect program.
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";
import * as NodeURL from "node:url";

type Module = Record<string, any>;
const fromContractsPackage = (specifier: string): Promise<Module> => import(specifier);
const Schema = await fromContractsPackage("effect/Schema");
const { isStreamSchema } = await fromContractsPackage("effect/rpc/RpcSchema");
const { ModelCapabilityProfiles } = await fromContractsPackage("./src/model.ts");
const { WsRpcGroup } = await fromContractsPackage("./src/rpc.ts");
type Codec = any;

const here = process.env.HERE!;
const fixtures = process.env.PLAIN_FIXTURES!;
const mainOut = process.env.PLAIN_MAIN!;
const testOut = process.env.PLAIN_TEST!;
const { types, rpcs, ids, enums } = await import(
  NodeURL.pathToFileURL(NodePath.join(here, "picks.ts")).href
);
const seeds = await import(NodeURL.pathToFileURL(NodePath.join(here, "plain-seeds.ts")).href);

type Shape =
  | { k: "string" }
  | { k: "long" }
  | { k: "boolean" }
  | { k: "raw" }
  | { k: "enum"; values: string[] }
  | { k: "object"; nodes: any[] }
  | { k: "array"; item: Shape; nullableItems: boolean }
  | { k: "map"; value: Shape };

type Field = {
  key: string;
  name: string;
  shape: Shape;
  required: boolean;
  nullable: boolean;
  type: string;
  item?: string | undefined;
  present: boolean;
};

type Directions = { reads: boolean; writes: boolean };

type Def = Directions & {
  name: string;
  fields: Field[];
  constants: [string, string][];
  signature: string;
};

const defs = new Map<string, Def>();
const enumDefs = new Map<string, { values: Set<string>; reads: boolean }>();

function fail(message: string): never {
  throw Error(message);
}

function schemaOf(rpc: string, side: "payload" | "success"): Codec {
  const found: any = WsRpcGroup.requests.get(rpc) ?? fail("unknown rpc " + rpc);
  if (side === "payload") return found.payloadSchema;
  return isStreamSchema(found.successSchema) ? found.successSchema.success : found.successSchema;
}

function variants(doc: any, node: any): any[] {
  if (node === undefined || node === null) return [];
  if (node.$ref) return variants(doc, doc.definitions[node.$ref.split("/").pop()]);
  const nested = node.anyOf ?? node.oneOf;
  return nested ? nested.flatMap((inner: any) => variants(doc, inner)) : [node];
}

const isNull = (node: any) => node.type === "null";
const isUnknown = (node: any) =>
  Object.keys(node).filter((key) => key !== "description").length === 0 ||
  (node.not && Object.keys(node).length === 1);
const isObject = (node: any) => node.properties !== undefined;
const isMap = (node: any) =>
  node.type === "object" &&
  node.properties === undefined &&
  typeof node.additionalProperties === "object";

function classify(
  doc: any,
  node: any,
  path: string,
  override?: string,
): { shape: Shape; nullable: boolean } {
  const all = variants(doc, node);
  const nullable = all.some(isNull);
  if (override === "string") return { shape: { k: "string" }, nullable };
  if (override === "raw") return { shape: { k: "raw" }, nullable };
  const known = all.filter((node) => !isNull(node) && !isUnknown(node));
  if (known.length === 0) fail(path + ": the schema leaves it untyped; give it an `as`");
  if (known.every(isObject)) return { shape: { k: "object", nodes: known }, nullable };
  if (known.every(isMap)) {
    const values = known.flatMap((node) => variants(doc, node.additionalProperties));
    const usable = values.filter((value) => !isNull(value) && !isUnknown(value));
    return {
      shape: { k: "map", value: classify(doc, { anyOf: usable }, path + "{}").shape },
      nullable,
    };
  }
  if (known.every((node) => node.type === "array")) {
    const items = known.flatMap((node) => variants(doc, node.items));
    const usable = items.filter((item) => !isUnknown(item));
    const inner = classify(doc, { anyOf: usable }, path + "[]");
    return { shape: { k: "array", item: inner.shape, nullableItems: inner.nullable }, nullable };
  }
  if (known.every((node) => node.type === "string")) {
    if (known.every((node) => Array.isArray(node.enum)))
      return {
        shape: { k: "enum", values: [...new Set<string>(known.flatMap((node) => node.enum))] },
        nullable,
      };
    return { shape: { k: "string" }, nullable };
  }
  if (known.every((node) => node.type === "integer")) return { shape: { k: "long" }, nullable };
  if (known.every((node) => node.type === "boolean")) return { shape: { k: "boolean" }, nullable };
  return fail(path + ": mixed or unsupported schema " + JSON.stringify(known).slice(0, 200));
}

const directionsOf = (pick: any): Directions => ({
  reads: pick.stored === true || pick.schema[1] === "success",
  writes: pick.stored === true || pick.schema[1] === "payload",
});

type Tree = Map<string, Tree | true>;

function treeOf(paths: string[]): Tree {
  const root: Tree = new Map();
  for (const path of paths) {
    let at = root;
    const steps = path.split(".");
    steps.forEach((step, index) => {
      const key = step.replace(/(\[\]|\{\})$/, "");
      if (index === steps.length - 1) {
        if (at.has(key)) fail("picked twice: " + path);
        at.set(key, true);
      } else {
        const next = at.get(key);
        if (next === true) fail(path + ": " + key + " is picked whole and in parts");
        at.set(key, next ?? new Map());
        at = at.get(key) as Tree;
      }
    });
  }
  return root;
}

const pascal = (text: string) =>
  text
    .split(/[^A-Za-z0-9]+/)
    .filter(Boolean)
    .map((part) => part[0]!.toUpperCase() + part.slice(1))
    .join("") || "Empty";

function enumName(key: string, path: string, pick: any): string {
  return (
    pick.names?.[path] ??
    enums[key] ??
    fail(path + ": name its enum in picks.ts `enums` or `names`")
  );
}

function build(
  name: string,
  doc: any,
  nodes: any[],
  tree: Tree | "all",
  path: string,
  pick: any,
  constants: [string, string][] = [],
): string {
  const constantKeys = new Set(constants.map(([key]) => key));
  const keys =
    tree === "all"
      ? [...new Set(nodes.flatMap((node) => Object.keys(node.properties)))].filter(
          (key) => !constantKeys.has(key),
        )
      : [...tree.keys()];
  const fields: Field[] = [];
  for (const key of keys) {
    const at = path === "" ? key : path + "." + key;
    const holders = nodes.filter((node) => key in node.properties);
    if (holders.length === 0) fail(at + ": no such field upstream");
    const required =
      !pick.optional?.includes(at) &&
      holders.length === nodes.length &&
      holders.every((node) => (node.required ?? []).includes(key));
    const { shape, nullable } = classify(
      doc,
      { anyOf: holders.map((node) => node.properties[key]) },
      at,
      pick.as?.[at],
    );
    const sub = tree === "all" ? true : tree.get(key)!;
    let type: string;
    let item: string | undefined;
    if (shape.k === "object") {
      if (sub === true) fail(at + ": pick the fields of this object");
      const child = pick.names?.[at] ?? fail(at + ": name this object in `names`");
      build(child, doc, shape.nodes, sub, at, pick);
      type = child;
    } else if (shape.k === "array") {
      if (shape.item.k === "object") {
        if (sub === true) fail(at + "[]: pick the fields of these objects");
        const child = pick.names?.[at + "[]"] ?? fail(at + "[]: name this object in `names`");
        build(child, doc, shape.item.nodes, sub, at + "[]", pick);
        item = child;
      } else {
        if (sub !== true) fail(at + ": not an object array");
        item = scalarType(shape.item, key, at + "[]", pick, ids[key]);
      }
      type = "List<" + item + ">";
    } else if (shape.k === "map") {
      if (shape.value.k === "object") {
        if (sub === true) fail(at + "{}: pick the fields of these objects");
        const child = pick.names?.[at + "{}"] ?? fail(at + "{}: name this object in `names`");
        build(child, doc, shape.value.nodes, sub, at + "{}", pick);
        item = child;
      } else {
        if (sub !== true) fail(at + ": not an object map");
        item = scalarType(shape.value, key, at + "{}", pick, ids[key]);
      }
      type = "Map<String, " + item + ">";
    } else {
      if (sub !== true) fail(at + ": not an object");
      type = scalarType(shape, key, at, pick, ids[key]);
    }
    const present = (pick.present ?? []).includes(at);
    if (present && (required || !nullable || shape.k === "array" || shape.k === "map"))
      fail(at + ": only an optional nullable scalar or object can keep its null");
    fields.push({ key, name: kotlinName(key), shape, required, nullable, type, item, present });
  }
  fields.sort((a, b) => Number(b.required && !b.nullable) - Number(a.required && !a.nullable));
  const signature = JSON.stringify([
    constants,
    fields.map((field) => [field.key, field.type, field.required, field.nullable, field.present]),
  ]);
  const existing = defs.get(name);
  if (existing && existing.signature !== signature)
    fail(name + " is named twice with different fields");
  const { reads, writes } = directionsOf(pick);
  defs.set(name, {
    name,
    fields,
    constants,
    signature,
    reads: reads || existing?.reads === true,
    writes: writes || existing?.writes === true,
  });
  return name;
}

function scalarType(
  shape: Shape,
  key: string,
  path: string,
  pick: any,
  id: string | undefined,
): string {
  switch (shape.k) {
    case "string":
      return id ?? "String";
    case "long":
      return "Long";
    case "boolean":
      return "Boolean";
    case "raw":
      return "String";
    case "enum": {
      const name = enumName(key, path, pick);
      const existing = enumDefs.get(name);
      enumDefs.set(name, {
        values: new Set([...(existing?.values ?? []), ...shape.values]),
        reads: directionsOf(pick).reads || existing?.reads === true,
      });
      return name;
    }
    default:
      return fail(path + ": unsupported scalar " + shape.k);
  }
}

const RESERVED = new Set([
  "type",
  "object",
  "class",
  "val",
  "var",
  "fun",
  "when",
  "is",
  "in",
  "as",
  "interface",
  "package",
]);
const kotlinName = (key: string) => {
  const name = key.replace(/^_+/, "").replace(/_([a-z])/g, (_, c) => c.toUpperCase());
  return RESERVED.has(name) ? "`" + name + "`" : name;
};

const optionalList = (field: Field) =>
  (field.shape.k === "array" || field.shape.k === "map") && (!field.required || field.nullable);
const emptyOf = (field: Field) => (field.shape.k === "map" ? "emptyMap()" : "emptyList()");
const heldType = (field: Field) => (field.present ? "Present<" + field.type + ">" : field.type);
const kotlinType = (field: Field) =>
  optionalList(field)
    ? field.type
    : heldType(field) + (field.required && !field.nullable ? "" : "?");
const defaultOf = (field: Field) =>
  optionalList(field) ? " = " + emptyOf(field) : field.required && !field.nullable ? "" : " = null";

function readExpr(shape: Shape, type: string, item?: string): string {
  switch (shape.k) {
    case "string":
      return type === "String" ? "r.readString()" : type + "(r.readString())";
    case "long":
      return "r.readLong()";
    case "boolean":
      return "r.readBoolean()";
    case "raw":
      return "r.readRaw()";
    case "enum":
      return type + ".read(r)";
    case "object":
      return type + ".read(r)";
    case "array": {
      const inner = shape.item;
      if (inner.k === "object")
        return "r.readList { if (r.isObject()) add(" + item + ".read(r)) else r.skipValue() }";
      if (inner.k === "enum")
        return (
          "r.readList { if (r.readNull()) Unit else " +
          item +
          ".read(r).let { if (it != " +
          item +
          ".Unknown) add(it) } }"
        );
      return "r.readList { if (r.readNull()) Unit else add(" + readExpr(inner, item!) + ") }";
    }
    case "map": {
      const inner = shape.value;
      if (inner.k === "object")
        return (
          "r.readMap { name -> if (r.isObject()) put(name, " +
          item +
          ".read(r)) else r.skipValue() }"
        );
      if (inner.k === "enum")
        return (
          "r.readMap { name -> if (r.readNull()) Unit else " +
          item +
          ".read(r).let { if (it != " +
          item +
          ".Unknown) put(name, it) } }"
        );
      return (
        "r.readMap { name -> if (r.readNull()) Unit else put(name, " +
        readExpr(inner, item!) +
        ") }"
      );
    }
  }
}

function writeExpr(shape: Shape, value: string, type: string, item?: string): string {
  switch (shape.k) {
    case "string":
      return "JsonWriter.quote(out, " + (type === "String" ? value : value + ".value") + ")";
    case "long":
    case "boolean":
      return "out.append(" + value + ")";
    case "raw":
      return "out.append(" + value + ")";
    case "enum":
      return "JsonWriter.quote(out, " + value + ".wire)";
    case "object":
      return value + ".write(out)";
    case "array":
      return "out.writeList(" + value + ") { " + writeExpr(shape.item, "it", item!) + " }";
    case "map":
      return "out.writeMap(" + value + ") { " + writeExpr(shape.value, "it", item!) + " }";
  }
}

function emitDef(def: Def): string {
  const ctor = def.fields
    .map((field) => "  val " + field.name + ": " + kotlinType(field) + defaultOf(field) + ",")
    .join("\n");
  const members = [def.writes ? emitWriter(def) : "", def.reads ? emitReader(def) : ""];
  return [
    "internal data class " + def.name + "(" + (def.fields.length ? "\n" + ctor + "\n" : "") + ") {",
    members.filter(Boolean).join("\n\n"),
    "}",
  ].join("\n");
}

function emitWriter(def: Def): string {
  const lines: string[] = [];
  lines.push("  fun write(out: StringBuilder) {");
  lines.push("    out.append('{')");
  for (const [key, value] of def.constants)
    lines.push('    out.key("' + key + '"); JsonWriter.quote(out, "' + value + '")');
  for (const field of def.fields) {
    const write = writeExpr(field.shape, field.name, field.type, field.item);
    if (optionalList(field))
      lines.push(
        "    if (" + field.name + '.isNotEmpty()) { out.key("' + field.key + '"); ' + write + " }",
      );
    else if (field.present)
      lines.push(
        "    if (" +
          field.name +
          ' != null) { out.key("' +
          field.key +
          '"); val held = ' +
          field.name +
          '.value; if (held == null) out.append("null") else ' +
          writeExpr(field.shape, "held", field.type, field.item) +
          " }",
      );
    else if (field.required && !field.nullable)
      lines.push('    out.key("' + field.key + '"); ' + write);
    else if (field.required)
      lines.push(
        '    out.key("' +
          field.key +
          '"); if (' +
          field.name +
          ' == null) out.append("null") else ' +
          writeExpr(field.shape, field.name, field.type, field.item),
      );
    else
      lines.push(
        "    if (" + field.name + ' != null) { out.key("' + field.key + '"); ' + write + " }",
      );
  }
  lines.push("    out.append('}')");
  lines.push("  }");
  return lines.join("\n");
}

function emitReader(def: Def): string {
  const lines: string[] = [];
  lines.push("  companion object {");
  lines.push("    fun read(r: JsonReader): " + def.name + " {");
  for (const field of def.fields)
    lines.push(
      "      var " +
        field.name +
        ": " +
        (optionalList(field) ? field.type : heldType(field) + "?") +
        " = " +
        (optionalList(field) ? emptyOf(field) : "null"),
    );
  lines.push("      r.readMembers(Keys) { key ->");
  lines.push("        when (key) {");
  def.fields.forEach((field, index) => {
    const read = readExpr(field.shape, field.type, field.item);
    const guarded = optionalList(field)
      ? "if (r.readNull()) " + emptyOf(field) + " else " + read
      : field.present
        ? "Present(if (r.readNull()) null else " + read + ")"
        : field.required && !field.nullable
          ? read
          : "if (r.readNull()) null else " + read;
    lines.push("          " + index + " -> " + field.name + " = " + guarded);
  });
  lines.push("          else -> r.skipValue()");
  lines.push("        }");
  lines.push("      }");
  const args = def.fields.map(
    (field) =>
      "        " +
      field.name +
      " = " +
      field.name +
      (field.required && !field.nullable && !optionalList(field)
        ? ' ?: r.fail("missing ' + def.name + "." + field.key + '")'
        : "") +
      ",",
  );
  lines.push(
    "      return " +
      def.name +
      "(" +
      (args.length ? "\n" + args.join("\n") + "\n      " : "") +
      ")",
  );
  lines.push("    }");
  lines.push("  }");
  lines.push("");
  lines.push('  private object Keys : KeyTable("' + def.name + '") {');
  if (def.fields.length) {
    lines.push("    init {");
    for (const field of def.fields) lines.push('      key("' + field.key + '")');
    lines.push("    }");
  }
  lines.push("  }");
  return lines.join("\n");
}

function emitEnum(name: string, values: Set<string>, reads: boolean): string {
  const members = [...values].map((value) => "  " + pascal(value) + '("' + value + '")');
  if (reads) members.push('  Unknown("")');
  return [
    "internal enum class " + name + "(val wire: String) {",
    members.join(",\n") + ";",
    ...(reads ? emitEnumReader(name, values) : []),
    "}",
  ].join("\n");
}

function emitEnumReader(name: string, values: Set<string>): string[] {
  return [
    "",
    "  companion object {",
    "    fun read(r: JsonReader): " + name + " {",
    "      val index = r.readToken(Tokens)",
    "      return if (index < 0) Unknown else entries[index]",
    "    }",
    "  }",
    "",
    '  private object Tokens : KeyTable("' + name + '") {',
    "    init {",
    ...[...values].map((value) => '      key("' + value + '")'),
    "    }",
    "  }",
  ];
}

function project(value: any, def: Def): any {
  const out: any = {};
  for (const [key, constant] of def.constants) out[key] = constant;
  for (const field of def.fields) {
    const present = value[field.key];
    if (present === undefined || (present === null && !field.required && !field.present)) continue;
    if (optionalList(field) && Array.isArray(present) && present.length === 0) continue;
    out[field.key] = projectValue(present, field.shape, field.type, field.item);
  }
  return out;
}

function projectValue(value: any, shape: Shape, type: string, item?: string): any {
  if (value === null) return null;
  if (shape.k === "object") return project(value, defs.get(type)!);
  if (shape.k === "array")
    return value
      .map((entry: any) => projectValue(entry, shape.item, item!))
      .filter((entry: any) => entry !== null);
  if (shape.k === "map")
    return Object.fromEntries(
      Object.entries(value)
        .map(([name, entry]) => [name, projectValue(entry, shape.value, item!)])
        .filter(([, entry]) => entry !== null),
    );
  return value;
}

const kstr = (text: string) => JSON.stringify(text).replace(/\$/g, "\\$");

function kotlinValue(value: any, shape: Shape, type: string, item?: string): string {
  if (value === null || value === undefined) return "null";
  switch (shape.k) {
    case "string":
      return type === "String" ? kstr(value) : type + "(" + kstr(value) + ")";
    case "long":
      return value + "L";
    case "boolean":
      return String(value);
    case "raw":
      return kstr(JSON.stringify(value));
    case "enum":
      return type + "." + pascal(value);
    case "object": {
      const def = defs.get(type)!;
      const args = def.fields
        .filter((field) => value[field.key] !== undefined)
        .map((field) => {
          const held = kotlinValue(value[field.key], field.shape, field.type, field.item);
          return field.name + " = " + (field.present ? "Present(" + held + ")" : held);
        });
      return type + "(" + args.join(", ") + ")";
    }
    case "array":
      return (
        "listOf(" +
        value.map((entry: any) => kotlinValue(entry, shape.item, item!)).join(", ") +
        ")"
      );
    case "map":
      return (
        "mapOf(" +
        Object.entries(value)
          .map(([name, entry]) => kstr(name) + " to " + kotlinValue(entry, shape.value, item!))
          .join(", ") +
        ")"
      );
  }
}

function encode(schema: Codec, seed: unknown): any {
  const codec = Schema.toCodecJson(schema);
  const decode = Schema.decodeUnknownSync(codec as any);
  const wire = Schema.encodeSync(codec as any)(decode(seed));
  decode(JSON.parse(JSON.stringify(wire)));
  return wire;
}

const roots = new Map<string, { def: Def; schema: Codec; side: string; full: any }>();
for (const [name, pick] of Object.entries<any>(types)) {
  const rpcSchema = schemaOf(pick.schema[0], pick.schema[1]);
  const schema =
    name === "UsageConfig"
      ? rpcSchema.mapFields((fields: object) => ({
          ...fields,
          modelCapabilityProfiles: Schema.optionalKey(ModelCapabilityProfiles),
        }))
      : rpcSchema;
  const doc: any = Schema.toJsonSchemaDocument(Schema.toCodecJson(schema));
  let nodes = variants(doc, doc.schema).filter(isObject);
  const constants: [string, string][] = [];
  if (pick.variant) {
    nodes = nodes.filter((node) => node.properties.type?.enum?.includes(pick.variant));
    if (nodes.length !== 1) fail(name + ": variant " + pick.variant + " matched " + nodes.length);
    constants.push(["type", pick.variant]);
  }
  if (nodes.length === 0) fail(name + ": not an object schema");
  build(name, doc, nodes, pick.fields === "all" ? "all" : treeOf(pick.fields), "", pick, constants);
  const def = defs.get(name)!;
  if (pick.schema[1] === "payload") {
    for (const node of nodes)
      for (const key of node.required ?? [])
        if (key !== "type" || !pick.variant)
          if (!def.fields.some((field) => field.key === key))
            fail(name + ": a payload must send required " + key);
  }
  const seed =
    typeof pick.seed === "string"
      ? (seeds[pick.seed] ?? fail(name + ": no seed " + pick.seed))
      : pick.seed;
  for (const example of pick.examples ?? []) encode(schema, project(encode(schema, example), def));
  roots.set(name, { def, schema, side: pick.schema[1], full: encode(schema, seed) });
}

NodeFS.rmSync(fixtures, { recursive: true, force: true });
NodeFS.mkdirSync(fixtures, { recursive: true });
const cases: string[] = [];
for (const [name, { def, schema, side, full }] of roots) {
  const pruned = project(full, def);
  if (side === "payload") encode(schema, pruned);
  if (def.reads)
    NodeFS.writeFileSync(NodePath.join(fixtures, name + ".json"), JSON.stringify(full) + "\n");
  NodeFS.writeFileSync(
    NodePath.join(fixtures, name + ".pruned.json"),
    JSON.stringify(pruned) + "\n",
  );
  cases.push(
    '  PlainCase("' +
      name +
      '", ' +
      (def.reads ? name + "::read" : "null") +
      ", " +
      (def.writes ? name + "::write" : "null") +
      ", " +
      kotlinValue(pruned, { k: "object", nodes: [] }, name) +
      "),",
  );
}

const rpcLines = Object.entries<any>(rpcs).flatMap(([name, rpc]) => {
  if (!WsRpcGroup.requests.get(rpc.tag)) fail("unknown rpc " + rpc.tag);
  const payload = rpc.payload
    ? (defs.get(rpc.payload) ?? fail(name + ": no type " + rpc.payload))
    : null;
  if (!payload) encode(schemaOf(rpc.tag, "payload"), {});
  const read =
    rpc.success === "raw"
      ? "JsonReader::readRaw"
      : (defs.get(rpc.success) ?? fail(name + ": no type " + rpc.success)).name + "::read";
  if (payload && roots.get(payload.name)?.side !== "payload")
    fail(name + ": " + payload.name + " is not a payload");
  const isCommand = payload?.fields.some((field) => field.key === "commandId") ?? false;
  const write = payload ? payload.name + "::write" : "NO_PAYLOAD";
  const holder = name[0]!.toUpperCase() + name.slice(1) + "Rpc";
  return [
    "  val " + name + " get() = " + holder + ".rpc",
    "  private object " +
      holder +
      " { val rpc = " +
      (isCommand ? "CommandRpc" : "Rpc") +
      '("' +
      rpc.tag +
      '", ' +
      write +
      ", " +
      read +
      ") }",
  ];
});

const idImports = (text: string) =>
  [...new Set<string>(Object.values(ids))]
    .sort()
    .filter((id) => new RegExp("\\b" + id + "\\b").test(text))
    .map((id) => "import dev.deepu.fast.core." + id);
const defsText = [...defs.values()].map(emitDef).join("\n");
const usesMaps = [...defs.values()].some((def) =>
  def.fields.some((field) => field.shape.k === "map"),
);
const usesPresent = [...defs.values()].some((def) => def.fields.some((field) => field.present));
const header =
  "// Generated by scripts/golden/plain.ts from upstream packages/contracts. Edit scripts/golden/picks.ts, then run scripts/golden/generate.sh.\n";
const main = [
  header + "package dev.deepu.fast.core.lane.wire",
  "",
  ...idImports(defsText),
  "import dev.deepu.fast.core.lane.CommandRpc",
  "import dev.deepu.fast.core.lane.NO_PAYLOAD",
  "import dev.deepu.fast.core.lane.Rpc",
  "import dev.deepu.fast.core.wire.JsonReader",
  "import dev.deepu.fast.core.wire.JsonWriter",
  "import dev.deepu.fast.core.wire.KeyTable",
  "import dev.deepu.fast.core.wire.readMembers",
  "",
  ...(usesPresent
    ? [
        "/** A field whose explicit null is a value: a null [Present] means the host left the field out. */",
        "internal data class Present<T>(val value: T?)",
        "",
      ]
    : []),
  "internal object PlainRpcs {",
  ...rpcLines,
  "}",
  "",
  defsText,
  "",
  ...[...enumDefs.entries()].flatMap(([name, { values, reads }]) => [
    emitEnum(name, values, reads),
    "",
  ]),
  "private fun StringBuilder.key(name: String) {",
  "  if (this[length - 1] != '{') append(',')",
  '  append(\'"\').append(name).append("\\":")',
  "}",
  "",
  "private inline fun <T> StringBuilder.writeList(list: List<T>, write: StringBuilder.(T) -> Unit) {",
  "  append('[')",
  "  for ((index, value) in list.withIndex()) {",
  "    if (index > 0) append(',')",
  "    write(value)",
  "  }",
  "  append(']')",
  "}",
  "",
  "private inline fun <T> JsonReader.readList(read: MutableList<T>.() -> Unit): List<T> {",
  "  val list = ArrayList<T>()",
  "  beginArray()",
  "  while (nextElement()) list.read()",
  "  return list",
  "}",
  "",
  ...(usesMaps
    ? [
        "private inline fun <V> StringBuilder.writeMap(map: Map<String, V>, write: StringBuilder.(V) -> Unit) {",
        "  append('{')",
        "  for ((name, value) in map) {",
        "    if (this[length - 1] != '{') append(',')",
        "    JsonWriter.quote(this, name)",
        "    append(':')",
        "    write(value)",
        "  }",
        "  append('}')",
        "}",
        "",
        "private inline fun <V> JsonReader.readMap(read: MutableMap<String, V>.(String) -> Unit): Map<String, V> {",
        "  val map = LinkedHashMap<String, V>()",
        "  beginObject()",
        "  while (true) map.read(nextKeyString() ?: break)",
        "  return map",
        "}",
        "",
      ]
    : []),
].join("\n");

const test = [
  header + "package dev.deepu.fast.core.lane.wire",
  "",
  ...idImports(cases.join("\n")),
  "",
  "internal val PLAIN_CASES: List<PlainCase<*>> =",
  "  listOf(",
  ...cases.map((line) => "  " + line),
  "  )",
  "",
].join("\n");

for (const [path, text] of [
  [mainOut, main],
  [testOut, test],
] as const) {
  NodeFS.mkdirSync(NodePath.dirname(path), { recursive: true });
  NodeFS.writeFileSync(path, text);
}
console.log(roots.size + " plain types, " + rpcLines.length + " rpcs");
