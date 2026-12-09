// Minimal host globals for a bare Hermes runtime (no React Native). Timers are queued and never
// run: the spike only calls synchronous decoders.
(function () {
  var g = globalThis;
  var log = typeof __nativeLog === "function" ? __nativeLog : typeof print === "function" ? print : function () {};
  if (!g.console) {
    var write = function () { log(Array.prototype.map.call(arguments, String).join(" ")); };
    g.console = { log: write, info: write, warn: write, error: write, debug: write, trace: write };
  }
  var timers = 0;
  if (!g.setTimeout) g.setTimeout = function () { return ++timers; };
  if (!g.clearTimeout) g.clearTimeout = function () {};
  if (!g.setInterval) g.setInterval = function () { return ++timers; };
  if (!g.clearInterval) g.clearInterval = function () {};
  if (!g.queueMicrotask) g.queueMicrotask = function (fn) { Promise.resolve().then(fn); };
  if (!g.performance) g.performance = { now: typeof __nowMs === "function" ? __nowMs : function () { return Date.now(); } };
})();
