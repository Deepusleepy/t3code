package dev.deepu.fast.app

import java.lang.reflect.Proxy

inline fun <reified T : Any> unused(): T =
  Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> error("${method.name} is not used here") } as T
