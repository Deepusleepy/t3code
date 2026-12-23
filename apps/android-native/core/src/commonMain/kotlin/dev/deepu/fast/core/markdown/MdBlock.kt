package dev.deepu.fast.core.markdown

/** Markdown parsed at ingest. Inline styling is precomputed as spans over plain text. */
sealed interface MdBlock

data class MdParagraph(val text: MdInline) : MdBlock

data class MdHeading(val level: Int, val text: MdInline) : MdBlock

data class MdCode(val language: String?, val code: String, val highlights: List<CodeSpan>) : MdBlock

data class MdList(val ordered: Boolean, val start: Int, val items: List<MdListItem>) : MdBlock

data class MdListItem(val checked: Boolean?, val blocks: List<MdBlock>)

data class MdQuote(val blocks: List<MdBlock>) : MdBlock

data class MdTable(val header: List<MdInline>, val rows: List<List<MdInline>>) : MdBlock {
  val columns: Int
    get() = maxOf(header.size, rows.maxOfOrNull { it.size } ?: 0)
}

data object MdRule : MdBlock

data class MdImage(val url: String, val alt: String) : MdBlock

data class MdInline(val text: String, val spans: List<InlineSpan>)

data class InlineSpan(val start: Int, val end: Int, val style: InlineStyle, val url: String? = null)

enum class InlineStyle { Bold, Italic, Code, Strike, Link }

data class CodeSpan(val start: Int, val end: Int, val token: CodeToken)

enum class CodeToken { Keyword, String, Number, Comment, Type, Function, Punctuation, Constant }
