// Startup module-evaluation harness for the hermes CLI (run with -Xhermes-internal-test-methods).
// Stubs the native side of React Native / Expo with inert Proxies, then loads and runs the
// app's release .hbc bundle and times it. globalThis.__BUNDLE_PATH is prepended by run.sh.
(function () {
  var g = globalThis;
  var log = [];
  var touched = Object.create(null);
  // Values a real device would report; everything else is an inert stub.
  var MANIFEST = g.__EXPO_CONFIG || {};
  var EXACT = {
    "NitroModulesProxy.version": "0.37.2",
    "expo.modules.ExpoGo": undefined,
    "nativeModuleProxy.EXDevLauncher": undefined,
    "expo.modules.EXDevLauncher": undefined,
    "expo.modules.ExpoDevLauncher": undefined,
  };
  // Modules a release build does not contain (Expo Go / dev client only).
  var ABSENT = { ExpoGo: 1, EXDevLauncher: 1, ExpoDevLauncher: 1, ExpoDevMenu: 1, DevMenu: 1, EXDevMenu: 1, DevLoadingView: 1, DevSettings: 1, NativeUnimoduleProxy: 1 };
  var CONSTANTS_LIKE = /Constants/;
  var BY_PROP = {
    executionEnvironment: "bare",
    scriptURL: "assets://index.android.bundle",
    linkingUri: "t3code://",
    appOwnership: null,
    isDevice: true,
    manifest: MANIFEST,
    manifestString: JSON.stringify(MANIFEST),
  };
  function stub(name) {
    var fn = function () {
      return stub(name + "()");
    };
    return new Proxy(fn, {
      get: function (t, k) {
        if (k === Symbol.toPrimitive) return function (hint) { return hint === "number" ? 0 : "{}"; };
        // Results of native calls behave like resolved promises (async native methods).
        if (k === "then") return function (res) { var p = Promise.resolve(undefined); return typeof res === "function" ? p.then(res) : p; };
        if (k === "catch" || k === "finally") return function () { return Promise.resolve(undefined); };
        if (k === Symbol.iterator) return undefined;
        if (k === "toString" || k === "valueOf") return function () { return "{}"; };
        if (k === "length") return 0;
        if (k === "prototype") return t.prototype;
        if (k === "$$typeof") return undefined;
        if (k === "__esModule") return false;
        if (typeof k === "symbol") return undefined;
        var key = name + "." + k;
        if (Object.prototype.hasOwnProperty.call(EXACT, key)) return EXACT[key];
        if (ABSENT[k]) return undefined;
        if (Object.prototype.hasOwnProperty.call(BY_PROP, k)) return BY_PROP[k];
        touched[key] = (touched[key] || 0) + 1;
        return stub(key);
      },
      apply: function () { return stub(name + "()"); },
      construct: function () { return stub("new " + name); },
      has: function () { return true; },
      // Spread / Object.keys see the device-reported constants.
      ownKeys: function (t) { return CONSTANTS_LIKE.test(name) ? Reflect.ownKeys(t).concat(Object.keys(BY_PROP)) : Reflect.ownKeys(t); },
      getOwnPropertyDescriptor: function (t, k) {
        if (CONSTANTS_LIKE.test(name) && Object.prototype.hasOwnProperty.call(BY_PROP, k)) return { value: BY_PROP[k], writable: true, enumerable: true, configurable: true };
        return Reflect.getOwnPropertyDescriptor(t, k);
      },
    });
  }
  g.__stubTouched = touched;
  g.RN$Bridgeless = true;
  g.__turboModuleProxy = function (n) { touched["turbo:" + n] = 1; return ABSENT[n] ? null : stub("TM:" + n); };
  g.nativeModuleProxy = stub("nativeModuleProxy");
  g.nativeFabricUIManager = stub("fabric");
  g.__fbBatchedBridgeConfig = { remoteModuleConfig: [] };
  g.nativeCallSyncHook = function () { return null; };
  g.nativeFlushQueueImmediate = function () {};
  g.nativePerformanceNow = function () { return g.__hrnow(); };
  g.RN$registerCallableModule = function () {};
  g.RN$isNativeModuleAvailable = function () { return false; };
  g.__RCTProfileIsProfiling = false;
  g.expo = stub("expo");
  // JSI globals that native modules install before the bundle runs.
  ["__workletsModuleProxy", "__reanimatedModuleProxy", "_WORKLET_RUNTIME", "__RNGestureHandlerModule", "NitroModulesProxy", "__nitroModulesJSICache", "__jsiBridge"].forEach(function (k) {
    g[k] = stub(k);
  });
  var noop = function () {};
  g.__consoleErrors = [];
  console.error = function () { g.__consoleErrors.push(Array.prototype.map.call(arguments, function (a) { return String(a && a.stack ? a.stack : a).slice(0, 600); }).join(" ")); };
  console.warn = function () { g.__consoleErrors.push("WARN " + Array.prototype.map.call(arguments, function (a) { return String(a).slice(0, 300); }).join(" ")); };
  ["info", "debug", "trace", "group", "groupEnd", "groupCollapsed", "table", "assert", "time", "timeEnd", "count"].forEach(function (k) {
    if (typeof console[k] !== "function") console[k] = noop;
  });
  console.log = noop;
  g.window = g;
  g.self = g;
  var t0 = g.__hrnow();
  var bytes = hermescli.loadFile(g.__BUNDLE_PATH);
  var t1 = g.__hrnow();
  var err = null;
  try {
    hermescli.loadHBC(bytes);
  } catch (e) {
    err = String(e && e.stack ? e.stack : e).slice(0, 2000);
  }
  var t2 = g.__hrnow();
  // Did the entry finish? AppRegistry's runnables hold "main" once registerRootComponent ran.
  var appKeys = null;
  try { appKeys = g.__APPREGISTRY_ID != null ? g.__r(g.__APPREGISTRY_ID).getAppKeys() : null; } catch (e) { appKeys = "error: " + e; }
  print("STARTUP " + JSON.stringify({
    readFileMs: t1 - t0,
    evalMs: t2 - t1,
    bytes: bytes.length,
    error: err,
    appKeys: appKeys,
    consoleErrors: g.__consoleErrors.slice(0, 5),
    consoleErrorCount: g.__consoleErrors.length,
    turboModulesRequested: Object.keys(touched).filter(function (k) { return k.indexOf("turbo:") === 0; }).length,
  }));
})();
