package dev.deepu.fast.app

import dev.deepu.fast.core.FastClient

fun fakeClient(): FastClient = error("This build has no fake client. Build with -PfastClient=fake.")
