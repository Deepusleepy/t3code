package dev.deepu.fast.core

import kotlin.jvm.JvmInline
import kotlinx.serialization.Serializable

@Serializable @JvmInline value class EnvironmentId(val value: String)

@Serializable @JvmInline value class ThreadId(val value: String)

@Serializable @JvmInline value class ProjectId(val value: String)

@Serializable @JvmInline value class RunId(val value: String)

@Serializable @JvmInline value class MessageId(val value: String)

@Serializable @JvmInline value class ItemId(val value: String)

@Serializable @JvmInline value class RuntimeRequestId(val value: String)

@Serializable
data class ThreadRef(val environmentId: EnvironmentId, val threadId: ThreadId)
