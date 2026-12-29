package dev.deepu.fast.core.facts

import dev.deepu.fast.core.domain.OptionValue
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.evidence.JsonTree
import dev.deepu.fast.core.evidence.JsonTree.Arr
import dev.deepu.fast.core.evidence.JsonTree.Obj
import dev.deepu.fast.core.evidence.JsonTree.Str
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.WireFault

data class ModelFavorite(val provider: String, val model: String)

internal class FavoriteReceipt(val session: SessionIdentity, val favorites: List<ModelFavorite>?) {
  fun applyTo(facts: HostFacts): HostFacts =
    if (facts.confirmedSession !== session || facts.favorites == favorites) facts else facts.copy(favorites = favorites)
}

data class OptionChoice(val id: String, val label: String, val isDefault: Boolean)

enum class OptionType { Select, Boolean }

data class OptionDescriptor(
  val id: String,
  val label: String,
  val type: OptionType,
  val role: String?,
  val currentValue: OptionValue?,
  val options: List<OptionChoice>,
) {
  val isEffort: Boolean get() = type == OptionType.Select && (role == "reasoning" || id in effortIds)
}

private val effortIds = setOf("reasoningEffort", "effort", "reasoning", "variant", "reasoning_effort", "thinking_level", "thought_level", "thinking")

internal fun List<ModelFavorite>.encodeFavorites() = joinToString(",", "[", "]") {
  "{\"provider\":" + JsonWriter.quote(it.provider) + ",\"model\":" + JsonWriter.quote(it.model) + "}"
}

internal fun readFavorites(text: String): List<ModelFavorite> {
  val values = (text.boundedTree() as? Arr)?.items ?: throw WireFault("invalid favorites")
  return values.map {
    val provider = (it as? Obj)?.string("provider") ?: throw WireFault("missing favorite provider")
    ModelFavorite(provider, it.string("model") ?: throw WireFault("missing favorite model"))
  }
}

private fun String.boundedTree() = if (length <= 1_048_576) JsonTree.parse(this) else null

internal fun readProfiles(text: String?): Map<String, List<OptionDescriptor>> =
  (text?.boundedTree() as? Obj)?.members?.associate { it.first to options(it.second) }.orEmpty()

internal fun readDescriptors(text: String?): List<OptionDescriptor> = options(text?.boundedTree())

private fun options(value: JsonTree?): List<OptionDescriptor> =
  (value as? Arr)?.items.orEmpty().mapNotNull { item ->
    val descriptor = item as? Obj ?: return@mapNotNull null
    val type = when (descriptor.string("type")) {
      "select" -> OptionType.Select
      "boolean" -> OptionType.Boolean
      else -> return@mapNotNull null
    }
    val current = when (val held = descriptor["currentValue"]) {
      is Str -> OptionValue.Text(held.value)
      is JsonTree.Literal -> held.text.toBooleanStrictOrNull()?.let { OptionValue.Flag(it) }
      else -> null
    }
    val choices = (descriptor["options"] as? Arr)?.items.orEmpty().mapNotNull choice@{ value ->
      val obj = value as? Obj ?: return@choice null
      OptionChoice(obj.string("id") ?: return@choice null, obj.string("label") ?: return@choice null, (obj["isDefault"] as? JsonTree.Literal)?.text == "true")
    }
    OptionDescriptor(descriptor.string("id") ?: return@mapNotNull null, descriptor.string("label") ?: return@mapNotNull null, type, descriptor.string("role"), current, choices)
  }
