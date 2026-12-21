package dev.deepu.fast.core

import kotlin.jvm.JvmInline

@JvmInline value class EnvironmentId(val value: String)

@JvmInline value class ThreadId(val value: String)

@JvmInline value class ProjectId(val value: String)

@JvmInline value class RunId(val value: String)

@JvmInline value class MessageId(val value: String)

@JvmInline value class ItemId(val value: String)

@JvmInline value class RuntimeRequestId(val value: String)

data class ThreadRef(val environmentId: EnvironmentId, val threadId: ThreadId)
