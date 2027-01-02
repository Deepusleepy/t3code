package dev.deepu.fast.app.theme

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.LocalAutofillHighlightBrush
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.R
import dev.deepu.fast.core.markdown.CodeToken

@Immutable
data class FastColors(
  val isDark: Boolean,
  val screen: Color,
  val headerForeground: Color,
  val card: Color,
  val cardAlt: Color,
  val groupedCard: Color,
  val groupedBackground: Color,
  val surfaceTertiary: Color,
  val control: Color,
  val glassMuted: Color,
  val focus: Color,
  val foreground: Color,
  val foregroundMuted: Color,
  val foregroundTertiary: Color,
  val icon: Color,
  val iconMuted: Color,
  val border: Color,
  val borderSubtle: Color,
  val separator: Color,
  val subtle: Color,
  val primary: Color,
  val primaryForeground: Color,
  val primaryText: Color,
  val secondary: Color,
  val secondaryForeground: Color,
  val secondaryBorder: Color,
  val danger: Color,
  val dangerForeground: Color,
  val warningForeground: Color,
  val composerPanel: Color,
  val composerSurface: Color,
  val composerBorder: Color,
  val placeholder: Color,
  val userBubble: Color,
  val userBubbleForeground: Color,
  val userBubbleForegroundMuted: Color,
  val mdBody: Color,
  val mdStrong: Color,
  val mdLink: Color,
  val mdCodeBg: Color,
  val mdCodeText: Color,
  val mdRule: Color,
  val mdUserFenceBg: Color,
  val floatingFill: Color,
  val statusSky: Color,
  val statusIndigo: Color,
  val statusFuchsia: Color,
  val statusDone: Color,
  val statusEmerald: Color,
  val statusRose: Color,
  val statusAmber: Color,
  val selection: Color,
) {
  val switchThumb = Color.White
  val switchTrackOff = if (isDark) Color(0xFF3A3A3D) else Color(0xFFD8D8DC)
  val switchTrackOn = Color(0xFF30B85F)
  val sendDisabledFill = foreground.copy(alpha = 0.12f)
  val sendDisabledIcon = foreground.copy(alpha = 0.38f)
  val failedIcon = dangerForeground.copy(alpha = 0.4f)
  val header = if (isDark) card else groupedCard
  val sheet = card
  val choice = if (isDark) Color(0x17FFFFFF) else Color(0x10000000)
  val selectedRow = choice.compositeOver(card)
  val scrim = if (isDark) Color(0x7A000000) else Color.Black.copy(alpha = .28f)
  val chatCard = if (isDark) Color(0xFF1C1C1E) else Color.White
  val inlineCodeBg = if (isDark) Color(0x14FFFFFF) else Color(0x0F000000)
  val blockquoteBg = primary.copy(alpha = if (isDark) 0.08f else 0.06f)
  val blockquoteBorder = primary.copy(alpha = if (isDark) 0.34f else 0.26f)
  val fileLink = if (isDark) Color(0xFF22B8CF) else Color(0xFF00788C)
  val dockedBarBg = control
  val dockedIndicator = choice.copy(alpha = if (isDark) 0.14f else 0.09f).compositeOver(dockedBarBg)
  val dockedSelected = foreground
  val dockedUnselected = foregroundMuted
  val busyForeground = foreground.copy(alpha = BUSY_ROW_ALPHA)
  val busyForegroundMuted = foregroundMuted.copy(alpha = BUSY_ROW_ALPHA)
  val busyForegroundTertiary = foregroundTertiary.copy(alpha = BUSY_ROW_ALPHA)
  val busyIconMuted = iconMuted.copy(alpha = BUSY_ROW_ALPHA)
  val busyStatusSky = statusSky.copy(alpha = BUSY_ROW_ALPHA)
}

private const val BUSY_ROW_ALPHA = 0.55f

@Immutable
class SyntaxColors(
  val keyword: Color,
  val string: Color,
  val number: Color,
  val comment: Color,
  val function: Color,
  val type: Color,
  val punctuation: Color,
  val constant: Color,
) {
  fun of(token: CodeToken): Color =
    when (token) {
      CodeToken.Keyword -> keyword
      CodeToken.String -> string
      CodeToken.Number -> number
      CodeToken.Comment -> comment
      CodeToken.Type -> type
      CodeToken.Function -> function
      CodeToken.Punctuation -> punctuation
      CodeToken.Constant -> constant
    }

  private val spans = Array(CodeToken.entries.size) { SpanStyle(color = of(CodeToken.entries[it])) }

  fun span(token: CodeToken): SpanStyle = spans[token.ordinal]
}

@Immutable
class FastType(
  val sans: FontFamily,
  val mono: FontFamily,
  val micro: TextStyle,
  val caption: TextStyle,
  val label: TextStyle,
  val footnote: TextStyle,
  val body: TextStyle,
  val headline: TextStyle,
  val title: TextStyle,
  val secondaryHeader: TextStyle,
  val section: TextStyle,
  val chatRow: TextStyle,
  val meta: TextStyle,
  val assistant: TextStyle,
  val inboxTitle: TextStyle,
  val inboxAction: TextStyle,
  val inboxMeta: TextStyle,
  val codeScale: Float,
  val headingSizes: List<TextUnit>,
  val headingLineHeightScale: Float,
  val eyebrowTracking: TextUnit,
  val regular: FontWeight,
  val medium: FontWeight,
  val semibold: FontWeight,
  val bold: FontWeight,
) {
  private class Extras(
    val captionMedium: TextStyle,
    val captionMono: TextStyle,
    val eyebrow: TextStyle,
    val footnoteBold: TextStyle,
    val footnoteMono: TextStyle,
    val footnoteMonoTnum: TextStyle,
    val bodyBold: TextStyle,
    val bodyCentered: TextStyle,
    val headlineBold: TextStyle,
    val titleCentered: TextStyle,
    val code: TextStyle,
    val headings: List<TextStyle>,
    val rootTitle: TextStyle,
    val threadTitle: TextStyle,
    val threadStatus: TextStyle,
    val appBarTitle: TextStyle,
    val settingsTitle: TextStyle,
    val labelCentered: TextStyle,
    val fileRow: TextStyle,
    val usageHero: TextStyle,
    val usageHeroEmpty: TextStyle,
  )

  private val extras by lazy(LazyThreadSafetyMode.NONE) {
    Extras(
      captionMedium = caption.copy(fontWeight = medium),
      captionMono = caption.copy(fontFamily = mono, letterSpacing = 0.em),
      eyebrow = caption.copy(fontWeight = bold, letterSpacing = eyebrowTracking),
      footnoteBold = footnote.copy(fontWeight = bold),
      footnoteMono = footnote.copy(fontFamily = mono, letterSpacing = 0.em),
      footnoteMonoTnum = footnote.copy(fontFamily = mono, letterSpacing = 0.em, fontFeatureSettings = TABULAR),
      bodyBold = body.copy(fontWeight = bold),
      bodyCentered = body.copy(textAlign = TextAlign.Center),
      headlineBold = headline.copy(fontWeight = bold),
      titleCentered = title.copy(textAlign = TextAlign.Center),
      code = body.copy(fontFamily = mono, letterSpacing = 0.em, fontSize = body.fontSize * codeScale, lineHeight = body.lineHeight * codeScale),
      headings = headingSizes.map { size -> body.copy(fontSize = size, lineHeight = (size.value * headingLineHeightScale).sp, fontWeight = bold) },
      rootTitle = title.copy(letterSpacing = (-0.035f).em),
      threadTitle = body.copy(lineHeight = body.fontSize * 1.25f, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.023f).em),
      threadStatus = body.copy(fontSize = body.fontSize * (12.5f / 16f), lineHeight = body.fontSize * (15f / 16f), letterSpacing = (-0.023f).em),
      appBarTitle = secondaryHeader.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.025f).em),
      settingsTitle = secondaryHeader.copy(fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
      labelCentered = label.copy(textAlign = TextAlign.Center),
      fileRow = body.copy(fontSize = 15.sp),
      usageHero = title.copy(fontSize = 40.sp, lineHeight = 48.sp, fontWeight = FontWeight.SemiBold),
      usageHeroEmpty = title.copy(fontSize = 22.sp, lineHeight = 48.sp, fontWeight = FontWeight.SemiBold),
    )
  }

  val captionMedium: TextStyle get() = extras.captionMedium
  val captionMono: TextStyle get() = extras.captionMono
  val eyebrow: TextStyle get() = extras.eyebrow
  val microBadge = micro.copy(fontWeight = bold, textAlign = TextAlign.Center)
  val labelMedium = label.copy(fontWeight = medium)
  val labelTnum = label.copy(fontFeatureSettings = TABULAR)
  val labelBoldTnum = label.copy(fontWeight = bold, fontFeatureSettings = TABULAR)
  val labelMediumTnum = labelMedium.copy(fontFeatureSettings = TABULAR)
  val footnoteMedium = footnote.copy(fontWeight = medium)
  val footnoteBold: TextStyle get() = extras.footnoteBold
  val footnoteMono: TextStyle get() = extras.footnoteMono
  val footnoteMonoTnum: TextStyle get() = extras.footnoteMonoTnum
  val bodyMedium = body.copy(fontWeight = medium)
  val bodyBold: TextStyle get() = extras.bodyBold
  val bodyCentered: TextStyle get() = extras.bodyCentered
  val headlineBold: TextStyle get() = extras.headlineBold
  val titleBold = title
  val titleCentered: TextStyle get() = extras.titleCentered
  val code: TextStyle get() = extras.code
  val headings: List<TextStyle> get() = extras.headings
  val rootTitle: TextStyle get() = extras.rootTitle
  val threadTitle: TextStyle get() = extras.threadTitle
  val threadStatus: TextStyle get() = extras.threadStatus
  val appBarTitle: TextStyle get() = extras.appBarTitle
  val settingsTitle: TextStyle get() = extras.settingsTitle
  val labelCentered: TextStyle get() = extras.labelCentered
  val fileRow: TextStyle get() = extras.fileRow
  val usageHero: TextStyle get() = extras.usageHero
  val usageHeroEmpty: TextStyle get() = extras.usageHeroEmpty
}

private const val TABULAR = "tnum"

@Immutable
class FastSpace(
  val unit: Dp,
  val gutter: Dp,
  val listTop: Dp,
  val rowOuterH: Dp,
  val rowOuterV: Dp,
  val rowPadH: Dp,
  val rowPadV: Dp,
  val rowLineGap: Dp,
  val iconTextGap: Dp,
  val feedTop: Dp,
  val feedBottom: Dp,
  val userBubblePadH: Dp,
  val userBubblePadV: Dp,
  val userRowGap: Dp,
  val userRowGapGrouped: Dp,
  val assistantPadH: Dp,
  val assistantGapFinal: Dp,
  val assistantGap: Dp,
  val blockGap: Dp,
  val listMarkerGap: Dp,
  val quoteGap: Dp,
  val codePad: Dp,
  val cardPad: Dp,
  val cardGap: Dp,
  val composerBandH: Dp,
  val composerBandTop: Dp,
  val composerBandBottom: Dp,
  val composerMinBottomInset: Dp,
  val panelGap: Dp,
  val tableCellPadH: Dp,
  val tableCellPadV: Dp,
  val emptyStatePad: Dp,
  val composerPillPadV: Dp,
  val composerFieldPadV: Dp,
)

@Immutable
class FastRadius(
  val bubble: Dp,
  val card: Dp,
  val code: Dp,
  val workRow: Dp,
  val composer: Dp,
  val button: Dp,
  val optionGroup: Dp,
  val small: Dp,
  val field: Dp,
) {
  private class ExtraShapes(
    val bubbleShape: RoundedCornerShape,
    val cardShape: RoundedCornerShape,
    val codeShape: RoundedCornerShape,
    val composerShape: RoundedCornerShape,
    val buttonShape: RoundedCornerShape,
    val optionGroupShape: RoundedCornerShape,
    val smallShape: RoundedCornerShape,
    val fieldShape: RoundedCornerShape,
  )

  private val extras by lazy(LazyThreadSafetyMode.NONE) {
    ExtraShapes(
      bubbleShape = RoundedCornerShape(bubble),
      cardShape = RoundedCornerShape(card),
      codeShape = RoundedCornerShape(code),
      composerShape = RoundedCornerShape(composer),
      buttonShape = RoundedCornerShape(button),
      optionGroupShape = RoundedCornerShape(optionGroup),
      smallShape = RoundedCornerShape(small),
      fieldShape = RoundedCornerShape(field),
    )
  }

  val bubbleShape: RoundedCornerShape get() = extras.bubbleShape
  val cardShape: RoundedCornerShape get() = extras.cardShape
  val codeShape: RoundedCornerShape get() = extras.codeShape
  val composerShape: RoundedCornerShape get() = extras.composerShape
  val buttonShape: RoundedCornerShape get() = extras.buttonShape
  val optionGroupShape: RoundedCornerShape get() = extras.optionGroupShape
  val smallShape: RoundedCornerShape get() = extras.smallShape
  val fieldShape: RoundedCornerShape get() = extras.fieldShape
}

@Immutable
class FastSizes(
  val appBarHeight: Dp,
  val appBarBottomPad: Dp,
  val appBarMinTopPad: Dp,
  val touch: Dp,
  val icon: Dp,
  val iconSmall: Dp,
  val iconStatus: Dp,
  val iconTiny: Dp,
  val projectIcon: Dp,
  val slimRowMinHeight: Dp,
  val shelfHeaderMinHeight: Dp,
  val workRowMinHeight: Dp,
  val workIconSlot: Dp,
  val foldRowMinHeight: Dp,
  val composerRow: Dp,
  val sendCircle: Dp,
  val capsule: Dp,
  val stopCircle: Dp,
  val queueRow: Dp,
  val queueThumb: Dp,
  val modelNameMaxWidth: Dp,
  val buttonMinHeight: Dp,
  val optionMinHeight: Dp,
  val navBar: Dp,
  val navBarShrunk: Dp,
  val navTab: Dp,
  val navTabShrunk: Dp,
  val scrollButton: Dp,
  val readableMaxWidth: Dp,
  val userBubbleMaxFraction: Float,
  val workGroupMaxHeight: Dp,
  val detailMaxHeight: Dp,
  val approvalDetailMaxHeight: Dp,
  val tableCellMaxWidth: Dp,
  val hairline: Dp,
  val composerMaxLines: Int,
  val codeHeaderHeight: Dp,
  val iconCode: Dp,
  val listMarkerMinWidth: Dp,
  val quoteBar: Dp,
  val iconComposer: Dp,
  val providerLabelMax: Dp,
  val panelMaxHeightFraction: Float,
  val questionPanelMaxHeightFraction: Float,
  val panelOperationsMaxShare: Float,
  val panelListsMaxShare: Float,
)

@Immutable
class MdPalette(
  val body: Color,
  val strong: Color,
  val link: Color,
  val inlineCode: Color,
  val codeBg: Color,
  val codeText: Color,
  val rule: Color,
  val quoteBar: Color,
  val boldSpan: SpanStyle,
  val italicSpan: SpanStyle,
  val strikeSpan: SpanStyle,
  val codeSpan: SpanStyle,
  val linkSpan: SpanStyle,
  val linkStyles: TextLinkStyles,
) {
  val codeHeaderRule = codeText.copy(alpha = 0.2f)
  val codeLabel = codeText.copy(alpha = 0.6f)
  val tableHeader: MdPalette by lazy { withBody(strong) }

  private fun withBody(body: Color) =
    MdPalette(
      body = body,
      strong = strong,
      link = link,
      inlineCode = inlineCode,
      codeBg = codeBg,
      codeText = codeText,
      rule = rule,
      quoteBar = quoteBar,
      boldSpan = boldSpan,
      italicSpan = italicSpan,
      strikeSpan = strikeSpan,
      codeSpan = codeSpan,
      linkSpan = linkSpan,
      linkStyles = linkStyles,
    )
}

private object MdSpans {
  val italic = SpanStyle(fontStyle = FontStyle.Italic)
  val strike = SpanStyle(textDecoration = TextDecoration.LineThrough)
}

fun FastColors.assistantMarkdown(type: FastType): MdPalette {
  val linkSpan = SpanStyle(color = mdLink)
  return MdPalette(
    body = mdBody,
    strong = mdStrong,
    link = mdLink,
    inlineCode = mdCodeText,
    codeBg = mdCodeBg,
    codeText = mdCodeText,
    rule = mdRule,
    quoteBar = blockquoteBorder,
    boldSpan = SpanStyle(fontWeight = type.bold, color = mdStrong),
    italicSpan = MdSpans.italic,
    strikeSpan = MdSpans.strike,
    codeSpan = SpanStyle(fontFamily = type.mono, letterSpacing = 0.em, fontSize = type.codeScale.em, color = mdCodeText, background = inlineCodeBg),
    linkSpan = linkSpan,
    linkStyles = TextLinkStyles(linkSpan),
  )
}

@Immutable
class FastTheme(
  val colors: FastColors,
  syntaxFactory: () -> SyntaxColors,
  val type: FastType,
  val space: FastSpace,
  val radius: FastRadius,
  val size: FastSizes,
  val motion: FastMotion,
) {
  constructor(
    colors: FastColors,
    syntax: SyntaxColors,
    type: FastType,
    space: FastSpace,
    radius: FastRadius,
    size: FastSizes,
    motion: FastMotion,
  ) : this(colors, { syntax }, type, space, radius, size, motion)

  private class Extras(
    val syntax: SyntaxColors,
    val composerTextStyle: TextStyle,
    val cursorBrush: SolidColor,
    val assistantMd: MdPalette,
    val userBubbleMd: MdPalette,
  )

  private val extras by lazy(LazyThreadSafetyMode.NONE) {
    Extras(
      syntax = syntaxFactory(),
      composerTextStyle = type.body.copy(color = colors.foreground),
      cursorBrush = SolidColor(colors.primary),
      assistantMd = colors.assistantMarkdown(type),
      userBubbleMd = colors.copy(
        mdBody = colors.userBubbleForeground,
        mdStrong = colors.userBubbleForeground,
        mdCodeBg = colors.mdUserFenceBg,
      ).assistantMarkdown(type),
    )
  }

  val baseFontSp: Int get() = type.body.fontSize.value.toInt()
  val syntax: SyntaxColors get() = extras.syntax
  val textSelectionColors = TextSelectionColors(colors.primary, colors.selection)
  val composerTextStyle: TextStyle get() = extras.composerTextStyle
  val cursorBrush: SolidColor get() = extras.cursorBrush
  val assistantMd: MdPalette get() = extras.assistantMd
  val userBubbleMd: MdPalette get() = extras.userBubbleMd

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is FastTheme) return false
    return colors == other.colors && type === other.type && space === other.space &&
      radius === other.radius && size === other.size && motion === other.motion
  }

  override fun hashCode(): Int {
    var result = colors.hashCode()
    result = 31 * result + System.identityHashCode(type)
    result = 31 * result + System.identityHashCode(space)
    result = 31 * result + System.identityHashCode(radius)
    result = 31 * result + System.identityHashCode(size)
    result = 31 * result + System.identityHashCode(motion)
    return result
  }
}

private fun makeColors(dark: Boolean): FastColors {
  fun tone(night: Long, day: Long) = Color(if (dark) night else day)
  val canvas = tone(0xFF0A0A0A, 0xFFFFFFFF)
  val grouped = tone(0xFF0A0A0A, 0xFFF2F2F6)
  val surface = tone(0xFF1C1C1E, 0xFFFFFFFF)
  val secondary = tone(0xFF29292B, 0xFFF1F1F3)
  val control = tone(0xFF252527, 0xFFFFFFFF)
  val text = tone(0xFFFAFAFA, 0xFF111111)
  val muted = tone(0xFFA5A5AB, 0xFF66666B)
  val border = tone(0x1CFFFFFF, 0x17141419)
  val separator = tone(0x22FFFFFF, 0x1C16161B)
  val accent = tone(0xFF469AFF, 0xFF0066D6)
  val warning = tone(0xFFFFB449, 0xFF965400)
  val error = tone(0xFFFF605A, 0xFFCF302A)
  val success = tone(0xFF49CE79, 0xFF157E41)
  return FastColors(
    isDark = dark,
    screen = canvas,
    headerForeground = text,
    card = surface,
    cardAlt = secondary,
    groupedCard = if (dark) surface else grouped,
    groupedBackground = grouped,
    surfaceTertiary = tone(0xFF363638, 0xFFE4E4E7),
    control = control,
    glassMuted = tone(0xFFD2D3D9, 0xFF454956),
    focus = tone(0xFF79B7FF, 0xFF154CCB),
    foreground = text,
    foregroundMuted = muted,
    foregroundTertiary = tone(0xFF909097, 0xFF6D6D72),
    icon = text,
    iconMuted = muted,
    border = border,
    borderSubtle = border.copy(alpha = 0.06f),
    separator = separator,
    subtle = tone(0xFF111111, 0xFFFAFAFA),
    primary = accent,
    primaryForeground = canvas,
    primaryText = accent,
    secondary = secondary,
    secondaryForeground = text,
    secondaryBorder = border,
    danger = tone(0xFF301214, 0xFFFFF2F2),
    dangerForeground = error,
    warningForeground = warning,
    composerPanel = canvas,
    composerSurface = control,
    composerBorder = border,
    placeholder = muted,
    userBubble = tone(0xFF19191A, 0xFFF2F2F3),
    userBubbleForeground = text,
    userBubbleForegroundMuted = muted,
    mdBody = text,
    mdStrong = text,
    mdLink = accent,
    mdCodeBg = tone(0xFF141417, 0xFFF7F7F9),
    mdCodeText = text,
    mdRule = separator,
    mdUserFenceBg = tone(0x47000000, 0x29000000),
    floatingFill = control.copy(alpha = 0.95f),
    statusSky = accent,
    statusIndigo = tone(0xFFA9B4CE, 0xFF565B7C),
    statusFuchsia = tone(0xFFF4A8FF, 0xFFBC00D2),
    statusDone = success,
    statusEmerald = success,
    statusRose = error,
    statusAmber = warning,
    selection = tone(0x38FFFFFF, 0x29000000),
  )
}

private fun makeLightSyntax() =
  SyntaxColors(
    keyword = Color(0xFFCF222E),
    string = Color(0xFF0A3069),
    number = Color(0xFF0550AE),
    comment = Color(0xFF6E7781),
    function = Color(0xFF8250DF),
    type = Color(0xFF953800),
    punctuation = Color(0xFF57606A),
    constant = Color(0xFF0550AE),
  )

private fun makeDarkSyntax() =
  SyntaxColors(
    keyword = Color(0xFFFF7B72),
    string = Color(0xFFA5D6FF),
    number = Color(0xFF79C0FF),
    comment = Color(0xFF8B949E),
    function = Color(0xFFD2A8FF),
    type = Color(0xFFFFA657),
    punctuation = Color(0xFF8B949E),
    constant = Color(0xFF79C0FF),
  )

private val tightLines =
  LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.None)

private val dmSans by lazy(LazyThreadSafetyMode.NONE) {
  FontFamily(
    Font(R.font.dm_400, FontWeight.Normal, loadingStrategy = FontLoadingStrategy.Async),
    Font(R.font.dm_500, FontWeight.Medium, loadingStrategy = FontLoadingStrategy.Async),
    Font(R.font.dm_700, FontWeight.Bold, loadingStrategy = FontLoadingStrategy.Async),
  )
}

internal fun makeType(font: FontChoice, baseFontSp: Int): FastType {
  val sans = if (font == FontChoice.DMSans) dmSans else FontFamily.SansSerif
  val scale = baseFontSp.coerceIn(14, 20) / 16f
  fun style(size: Float, line: Float, weight: FontWeight = FontWeight.Normal) =
    TextStyle(
      fontFamily = sans,
      fontSize = size.sp * scale,
      fontWeight = weight,
      letterSpacing = (-0.016f).em,
      lineHeight = line.sp * scale,
      lineHeightStyle = tightLines,
    )

  return FastType(
    sans = sans,
    mono = FontFamily.Monospace,
    micro = style(11f, 14f),
    caption = style(12f, 16f),
    label = style(13f, 17.55f),
    footnote = style(14f, 19f),
    body = style(16f, 23.2f),
    headline = style(18f, 23f),
    title = style(24f, 26.4f, FontWeight(650)),
    secondaryHeader = style(17f, 22f, FontWeight(650)),
    section = style(13.5f, 19f, FontWeight.SemiBold),
    chatRow = style(16f, 22f, FontWeight.Medium),
    meta = style(13.5f, 20f),
    assistant = style(16.5f, 24.25f),
    inboxTitle = style(16f, 23f, FontWeight.Medium),
    inboxAction = style(15f, 21f),
    inboxMeta = style(14f, 20f),
    codeScale = 0.875f,
    headingSizes = listOf(21.sp, 19.sp, 17.sp, 15.sp, 15.sp, 15.sp).map { it * scale },
    headingLineHeightScale = 1.35f,
    eyebrowTracking = 1.1.sp,
    regular = FontWeight.Normal,
    medium = FontWeight.Medium,
    semibold = FontWeight.SemiBold,
    bold = FontWeight.Bold,
  )
}

private val sharedType = makeType(FontChoice.DMSans, 16)

private val space =
  FastSpace(
    unit = 4.dp,
    gutter = FastGeometry.rootInset,
    listTop = 16.dp,
    rowOuterH = 4.dp,
    rowOuterV = 4.dp,
    rowPadH = FastGeometry.rowPaddingHorizontal,
    rowPadV = FastGeometry.rowPaddingVertical,
    rowLineGap = 4.dp,
    iconTextGap = 8.dp,
    feedTop = 12.dp,
    feedBottom = 12.dp,
    userBubblePadH = 12.dp,
    userBubblePadV = 8.dp,
    userRowGap = 8.dp,
    userRowGapGrouped = 4.dp,
    assistantPadH = 4.dp,
    assistantGapFinal = 16.dp,
    assistantGap = 4.dp,
    blockGap = 8.dp,
    listMarkerGap = 8.dp,
    quoteGap = 12.dp,
    codePad = 12.dp,
    cardPad = 16.dp,
    cardGap = 8.dp,
    composerBandH = FastGeometry.threadDockInset,
    composerBandTop = 8.dp,
    composerBandBottom = 8.dp,
    composerMinBottomInset = 12.dp,
    panelGap = 12.dp,
    tableCellPadH = 12.dp,
    tableCellPadV = 8.dp,
    emptyStatePad = 28.dp,
    composerPillPadV = 4.dp,
    composerFieldPadV = 12.dp,
  )

private val radius =
  FastRadius(
    bubble = 20.dp,
    card = FastGeometry.groupRadius,
    code = 8.dp,
    workRow = 5.25.dp,
    composer = FastGeometry.composerRadius,
    button = 24.dp,
    optionGroup = 28.dp,
    small = 7.dp,
    field = 14.dp,
  )

private val sizes =
  FastSizes(
    appBarHeight = FastGeometry.headerHeight,
    appBarBottomPad = 8.dp,
    appBarMinTopPad = 12.dp,
    touch = 48.dp,
    icon = 24.dp,
    iconSmall = 16.dp,
    iconStatus = 13.dp,
    iconTiny = 11.dp,
    projectIcon = FastGeometry.projectIcon,
    slimRowMinHeight = 44.dp,
    shelfHeaderMinHeight = 28.dp,
    workRowMinHeight = 28.dp,
    workIconSlot = 21.dp,
    foldRowMinHeight = 38.5.dp,
    composerRow = 44.dp,
    sendCircle = 30.dp,
    capsule = 40.dp,
    stopCircle = 26.dp,
    queueRow = 44.dp,
    queueThumb = 32.dp,
    modelNameMaxWidth = 92.dp,
    buttonMinHeight = 48.dp,
    optionMinHeight = 49.dp,
    navBar = FastGeometry.dockHeight,
    navBarShrunk = FastGeometry.dockHeight,
    navTab = 96.dp,
    navTabShrunk = 56.dp,
    scrollButton = 44.dp,
    readableMaxWidth = 640.dp,
    userBubbleMaxFraction = 0.85f,
    workGroupMaxHeight = 256.dp,
    detailMaxHeight = 210.dp,
    approvalDetailMaxHeight = 140.dp,
    tableCellMaxWidth = 260.dp,
    hairline = 1.dp,
    composerMaxLines = 4,
    codeHeaderHeight = 32.dp,
    iconCode = 14.dp,
    listMarkerMinWidth = 14.dp,
    quoteBar = 2.dp,
    iconComposer = 20.dp,
    providerLabelMax = 140.dp,
    panelMaxHeightFraction = 0.55f,
    questionPanelMaxHeightFraction = 0.7f,
    panelOperationsMaxShare = 1f / 5,
    panelListsMaxShare = 1f / 2,
  )

private val motion =
  FastMotion(
    timerTickMs = 1_000,
    relativeTimeTickMs = 30_000,
    copiedFlashMs = 1_200,
    disabledAlpha = 0.5f,
  )

val LightTheme: FastTheme by lazy(LazyThreadSafetyMode.NONE) {
  FastTheme(makeColors(dark = false), ::makeLightSyntax, sharedType, space, radius, sizes, motion)
}

val DarkTheme: FastTheme by lazy(LazyThreadSafetyMode.NONE) {
  FastTheme(makeColors(dark = true), ::makeDarkSyntax, sharedType, space, radius, sizes, motion)
}

internal val LocalFastPalette = staticCompositionLocalOf { ThemePalette.Default }
val LocalFastTheme = staticCompositionLocalOf { LightTheme }

object Fast {
  val theme: FastTheme
    @Composable @ReadOnlyComposable get() = LocalFastTheme.current

  val colors: FastColors
    @Composable @ReadOnlyComposable get() = LocalFastTheme.current.colors

  val type: FastType
    @Composable @ReadOnlyComposable get() = LocalFastTheme.current.type

  val space: FastSpace
    @Composable @ReadOnlyComposable get() = LocalFastTheme.current.space

  val radius: FastRadius
    @Composable @ReadOnlyComposable get() = LocalFastTheme.current.radius

  val size: FastSizes
    @Composable @ReadOnlyComposable get() = LocalFastTheme.current.size

  val motion: FastMotion
    @Composable @ReadOnlyComposable get() = LocalFastTheme.current.motion
}

@Composable
fun FastThemeProvider(
  dark: Boolean = isSystemInDarkTheme(),
  appearance: AppearanceState? = null,
  mode: ThemeMode = appearance?.mode ?: ThemeMode.System,
  palette: ThemePalette = appearance?.palette ?: ThemePalette.Default,
  font: FontChoice = appearance?.font ?: FontChoice.DMSans,
  baseFontSp: Int = appearance?.textSize?.sp ?: 16,
  content: @Composable () -> Unit,
) {
  val night = when (mode) {
    ThemeMode.System -> dark
    ThemeMode.Dark -> true
    ThemeMode.Light -> false
  }
  val base = if (night) DarkTheme else LightTheme
  val context = LocalContext.current
  val config = if (palette == ThemePalette.MaterialYou) LocalConfiguration.current else Unit
  val theme = remember(base, palette, font, baseFontSp, context, config) {
    if (palette == ThemePalette.Default && font == FontChoice.DMSans && baseFontSp == 16) base
    else FastTheme(
      base.colors.withPalette(palette, context),
      { base.syntax },
      if (font == FontChoice.DMSans && baseFontSp == 16) sharedType else makeType(font, baseFontSp),
      space, radius, sizes, motion,
    )
  }
  CompositionLocalProvider(
    LocalFastTheme provides theme,
    LocalFastPalette provides palette,
    LocalIndication provides FastPress.Row,
    LocalAutofillHighlightBrush provides SolidColor(Color.Transparent),
    LocalTextSelectionColors provides theme.textSelectionColors,
    content = content,
  )
}
