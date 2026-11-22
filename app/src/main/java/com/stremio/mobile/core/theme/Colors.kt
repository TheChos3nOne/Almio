package com.stremio.mobile.core.theme

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Shared horizontal screen gutter so Home/Discover/Library/Search align to the same left edge. */
val ScreenGutter = 16.dp

/** Space reserved at the bottom of scrollable content so the last row clears the floating bottom bar. */
val BottomBarSpace = 96.dp

val StremioBackground = Color(0xFF0C0B11)
val SearchBackground = Color(0xFF292932)
val CardFallback = Color(0xFF171724)
val AccentPurple = Color(0xFF7B5BF5)
val MutedText = Color(0xFFB9B5C6)
val GlassSurface = Color(0xB72A2935)

/** Secondary accent used by the web client for primary "play" affordances. */
val AccentGreen = Color(0xFF22B365)

/** Exact CSS custom properties from Stremio/stremio-web (src/App/styles.less). */
val StremioPrimaryBg = Color(0xFF0C0B11)       // --primary-background-color: rgba(12, 11, 17, 1)
val StremioSecondaryBg = Color(0xFF1A173E)     // --secondary-background-color: rgba(26, 23, 62, 1)
val StremioModalBg = Color(0xFF0F0D20)         // --modal-background-color: rgba(15, 13, 32, 1)
val StremioOverlayColor = Color(0x0DFFFFFF)    // --overlay-color: rgba(255, 255, 255, 0.05)
val StremioOverlayStrong = Color(0x18FFFFFF)   // hover/active overlay surface
val StremioPrimaryFg = Color(0xE6FFFFFF)       // --primary-foreground-color: rgba(255, 255, 255, 0.9)
val StremioWatchedYellow = Color(0xFFF6C700)   // --tertiary-accent-color: rgba(246, 199, 0, 1)
val StremioImdbYellow = Color(0xFFF5C518)      // --color-imdb: #f5c518
val StremioBorderRadius = 12.dp                // --border-radius: 0.75rem

/** stremio-web's root background: a 41° dark navy-to-purple diagonal gradient. */
val StremioBackgroundBrush = Brush.linearGradient(
    colors = listOf(StremioPrimaryBg, StremioSecondaryBg),
)
