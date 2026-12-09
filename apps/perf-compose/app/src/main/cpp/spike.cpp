// Headless Hermes for the perf-compose spike: one runtime on the caller's (background) thread,
// no React Native. Kotlin evaluates a Hermes bytecode bundle and calls global functions with
// JSON strings; nothing here touches the UI.
#include <jni.h>
#include <android/log.h>
#include <hermes/hermes.h>
#include <jsi/instrumentation.h>
#include <jsi/jsi.h>

#include <chrono>
#include <memory>
#include <string>

using namespace facebook;

namespace {

struct Spike {
  std::unique_ptr<facebook::hermes::HermesRuntime> runtime;
};

class ByteBuffer : public jsi::Buffer {
 public:
  explicit ByteBuffer(std::string bytes) : bytes_(std::move(bytes)) {}
  size_t size() const override { return bytes_.size(); }
  const uint8_t* data() const override { return reinterpret_cast<const uint8_t*>(bytes_.data()); }
 private:
  std::string bytes_;
};

std::string toStdString(JNIEnv* env, jstring s) {
  if (s == nullptr) return {};
  const char* chars = env->GetStringUTFChars(s, nullptr);
  std::string out(chars);
  env->ReleaseStringUTFChars(s, chars);
  return out;
}

jstring toJString(JNIEnv* env, const std::string& s) { return env->NewStringUTF(s.c_str()); }

double nowMs() {
  using namespace std::chrono;
  return duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
}

void installHost(jsi::Runtime& rt) {
  auto global = rt.global();
  global.setProperty(rt, "__nativeLog", jsi::Function::createFromHostFunction(
      rt, jsi::PropNameID::forAscii(rt, "__nativeLog"), 1,
      [](jsi::Runtime& rt, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
        if (count > 0) {
          auto text = args[0].toString(rt).utf8(rt);
          __android_log_print(ANDROID_LOG_INFO, "T3HermesJS", "%s", text.c_str());
        }
        return jsi::Value::undefined();
      }));
  global.setProperty(rt, "__nowMs", jsi::Function::createFromHostFunction(
      rt, jsi::PropNameID::forAscii(rt, "__nowMs"), 0,
      [](jsi::Runtime&, const jsi::Value&, const jsi::Value*, size_t) -> jsi::Value {
        return jsi::Value(nowMs());
      }));
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_t3_perf_compose_HermesSpike_nativeCreate(JNIEnv*, jclass) {
  auto config = ::hermes::vm::RuntimeConfig::Builder().withMicrotaskQueue(true).build();
  auto spike = new Spike{facebook::hermes::makeHermesRuntime(config)};
  installHost(*spike->runtime);
  return reinterpret_cast<jlong>(spike);
}

/** Evaluates a bundle (bytecode or source). Returns null, or the error message. */
JNIEXPORT jstring JNICALL Java_t3_perf_compose_HermesSpike_nativeEval(
    JNIEnv* env, jclass, jlong handle, jbyteArray bytes, jstring url) {
  auto spike = reinterpret_cast<Spike*>(handle);
  jsize length = env->GetArrayLength(bytes);
  std::string data(static_cast<size_t>(length), '\0');
  env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte*>(data.data()));
  try {
    spike->runtime->evaluateJavaScript(std::make_shared<ByteBuffer>(std::move(data)), toStdString(env, url));
    spike->runtime->drainMicrotasks();
    return nullptr;
  } catch (const std::exception& e) {
    return toJString(env, e.what());
  }
}

/** Calls `globalThis[name](arg)` and returns its string result (or "ERR:" + message). */
JNIEXPORT jstring JNICALL Java_t3_perf_compose_HermesSpike_nativeCall(
    JNIEnv* env, jclass, jlong handle, jstring name, jstring arg) {
  auto spike = reinterpret_cast<Spike*>(handle);
  auto& rt = *spike->runtime;
  try {
    auto fn = rt.global().getPropertyAsFunction(rt, toStdString(env, name).c_str());
    auto argument = jsi::String::createFromUtf8(rt, toStdString(env, arg));
    auto result = fn.call(rt, argument);
    rt.drainMicrotasks();
    return toJString(env, result.isString() ? result.getString(rt).utf8(rt) : std::string("undefined"));
  } catch (const std::exception& e) {
    return toJString(env, std::string("ERR:") + e.what());
  }
}

JNIEXPORT jlong JNICALL Java_t3_perf_compose_HermesSpike_nativeHeapBytes(JNIEnv*, jclass, jlong handle) {
  auto spike = reinterpret_cast<Spike*>(handle);
  auto info = spike->runtime->instrumentation().getHeapInfo(false);
  auto it = info.find("hermes_allocatedBytes");
  return it == info.end() ? -1 : static_cast<jlong>(it->second);
}

JNIEXPORT void JNICALL Java_t3_perf_compose_HermesSpike_nativeDestroy(JNIEnv*, jclass, jlong handle) {
  delete reinterpret_cast<Spike*>(handle);
}

}  // extern "C"
