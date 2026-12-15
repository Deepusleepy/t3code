package dev.deepu.fast.app

import dev.deepu.fast.app.fake.FakeClient
import dev.deepu.fast.core.FastClient

fun fakeClient(): FastClient = FakeClient()
