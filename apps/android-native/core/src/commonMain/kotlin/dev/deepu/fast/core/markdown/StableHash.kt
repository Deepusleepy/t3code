package dev.deepu.fast.core.markdown

import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdImage
import dev.deepu.fast.core.model.MdInline
import dev.deepu.fast.core.model.MdList
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdQuote
import dev.deepu.fast.core.model.MdRule
import dev.deepu.fast.core.model.MdTable

internal class StableHasher {
  private var state = OFFSET

  fun reset(): StableHasher {
    state = OFFSET
    return this
  }

  fun long(value: Long): StableHasher {
    state = (state xor value) * PRIME
    return this
  }

  fun int(value: Int) = long(value.toLong())

  fun bool(value: Boolean) = long(if (value) 1 else 2)

  fun nullableLong(value: Long?) = if (value == null) long(NULL) else long(0).long(value)

  fun nullableInt(value: Int?) = nullableLong(value?.toLong())

  fun string(value: String?): StableHasher {
    if (value == null) return long(NULL)
    val len = value.length
    var s = (state xor len.toLong()) * PRIME
    for (i in 0 until len) s = (s xor value[i].code.toLong()) * PRIME
    state = s
    return this
  }

  fun finish(): Long {
    var z = state
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    z = z xor (z ushr 31)
    return if (z == 0L) 1L else z
  }

  private companion object {
    const val OFFSET = -0x340d631b7bdddcdbL
    const val PRIME = 0x100000001b3L
    const val NULL = -0x5a5a5a5a5a5a5a5bL
  }
}

internal object BlockHash {
  fun of(block: MdBlock): Long = StableHasher().also { block(it, block) }.finish()

  fun block(hasher: StableHasher, block: MdBlock) {
    when (block) {
      is MdParagraph -> inline(hasher.int(1), block.text)
      is MdHeading -> inline(hasher.int(2).int(block.level), block.text)
      is MdCode -> {
        hasher.int(3).string(block.language).string(block.code).int(block.highlights.size)
        for (span in block.highlights) hasher.int(span.start).int(span.end).int(span.token.ordinal)
      }
      is MdList -> {
        hasher.int(4).bool(block.ordered).int(block.start).int(block.items.size)
        for (item in block.items) {
          hasher.int(if (item.checked == null) 0 else if (item.checked) 1 else 2).int(item.blocks.size)
          for (child in item.blocks) block(hasher, child)
        }
      }
      is MdQuote -> {
        hasher.int(5).int(block.blocks.size)
        for (child in block.blocks) block(hasher, child)
      }
      is MdTable -> {
        hasher.int(6).int(block.header.size)
        for (cell in block.header) inline(hasher, cell)
        hasher.int(block.rows.size)
        for (row in block.rows) {
          hasher.int(row.size)
          for (cell in row) inline(hasher, cell)
        }
      }
      MdRule -> hasher.int(7)
      is MdImage -> hasher.int(8).string(block.url).string(block.alt)
    }
  }

  private fun inline(hasher: StableHasher, inline: MdInline) {
    hasher.string(inline.text).int(inline.spans.size)
    for (span in inline.spans) hasher.int(span.start).int(span.end).int(span.style.ordinal).string(span.url)
  }
}
