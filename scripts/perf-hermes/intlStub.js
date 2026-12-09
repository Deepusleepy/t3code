// Minimal Intl stand-in for the Android hermes CLI, which is built without Intl (RN's Android
// Hermes gets Intl from Java via fbjni, which a CLI cannot load). Installed only where Intl is
// missing, unless globalThis.__FORCE_INTL_STUB is set (used on the host to measure what the stub
// changes). Formatting returns String(x); no locale data is consulted, so any Intl work the app
// does at startup is NOT measured where this stub is used.
(function () {
  var g = globalThis;
  if (typeof g.Intl !== "undefined" && !g.__FORCE_INTL_STUB) return;
  function mk() {
    function C(locales, opts) {
      if (!(this instanceof C)) return new C(locales, opts);
      this._o = opts || {};
    }
    var p = C.prototype;
    p.format = function (x) { return String(x); };
    p.formatToParts = function (x) { return [{ type: "literal", value: String(x) }]; };
    p.formatRange = function (a, b) { return String(a) + "-" + String(b); };
    p.resolvedOptions = function () {
      var r = { locale: "en-US", numberingSystem: "latn", calendar: "gregory", timeZone: "UTC" };
      for (var k in this._o) r[k] = this._o[k];
      return r;
    };
    p.compare = function (a, b) { a = String(a); b = String(b); return a < b ? -1 : a > b ? 1 : 0; };
    p.select = function (n) { return n === 1 ? "one" : "other"; };
    p.of = function (c) { return String(c); };
    C.supportedLocalesOf = function (l) { return Array.isArray(l) ? l.slice() : l ? [String(l)] : []; };
    return C;
  }
  function Locale(tag) {
    if (!(this instanceof Locale)) throw new TypeError("Intl.Locale requires new");
    var s = String(tag);
    this.baseName = s;
    this.language = s.split("-")[0];
  }
  Locale.prototype.toString = function () { return this.baseName; };
  Locale.prototype.maximize = function () { return this; };
  Locale.prototype.minimize = function () { return this; };
  g.Intl = {
    DateTimeFormat: mk(),
    NumberFormat: mk(),
    Collator: mk(),
    PluralRules: mk(),
    RelativeTimeFormat: mk(),
    ListFormat: mk(),
    DisplayNames: mk(),
    Segmenter: mk(),
    Locale: Locale,
    getCanonicalLocales: function (l) { return Array.isArray(l) ? l.map(String) : l ? [String(l)] : []; },
    supportedValuesOf: function () { return []; },
  };
  g.__intlStubbed = true;
})();
