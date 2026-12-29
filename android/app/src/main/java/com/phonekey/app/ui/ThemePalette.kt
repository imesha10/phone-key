package com.phonekey.app.ui

import android.graphics.Color

data class ThemePalette(
    val id: String,
    val displayName: String,
    val isLight: Boolean,
    val bgTop: Int,
    val bgMid: Int,
    val bgBottom: Int,
    val nebulaPrimary: Int,
    val nebulaSecondary: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textHint: Int,
    val glassSurface: Int,
    val glassBorder: Int,
    val keyCapBg: Int,
    val keyCapSpecialBg: Int,
    val keyCapPressedBg: Int,
    val keyCapBorder: Int,
    val accentPrimary: Int,
    val accentSecondary: Int,
    val accentOnColor: Int,
    val neovimAccent: Int,
    val neovimBg: Int,
    val swatchStart: Int,
    val swatchEnd: Int
)

object ThemePalettes {

    val AURORA = ThemePalette(
        id = "aurora",
        displayName = "Aurora",
        isLight = false,
        bgTop = Color.parseColor("#060A17"),
        bgMid = Color.parseColor("#0C1329"),
        bgBottom = Color.parseColor("#070912"),
        nebulaPrimary = Color.parseColor("#2563EB"),
        nebulaSecondary = Color.parseColor("#9333EA"),
        textPrimary = Color.parseColor("#F8FAFC"),
        textSecondary = Color.parseColor("#94A3B8"),
        textHint = Color.parseColor("#64748B"),
        glassSurface = Color.parseColor("#1DFFFFFF"),
        glassBorder = Color.parseColor("#2EFFFFFF"),
        keyCapBg = Color.parseColor("#26FFFFFF"),
        keyCapSpecialBg = Color.parseColor("#1894A3B8"),
        keyCapPressedBg = Color.parseColor("#5522D3EE"),
        keyCapBorder = Color.parseColor("#26FFFFFF"),
        accentPrimary = Color.parseColor("#22D3EE"),
        accentSecondary = Color.parseColor("#6366F1"),
        accentOnColor = Color.parseColor("#04131A"),
        neovimAccent = Color.parseColor("#5EEAD4"),
        neovimBg = Color.parseColor("#2E14B8A6"),
        swatchStart = Color.parseColor("#00E5FF"),
        swatchEnd = Color.parseColor("#A855F7")
    )

    val EMBER = ThemePalette(
        id = "ember",
        displayName = "Ember",
        isLight = false,
        bgTop = Color.parseColor("#110909"),
        bgMid = Color.parseColor("#1D0F0C"),
        bgBottom = Color.parseColor("#0A0606"),
        nebulaPrimary = Color.parseColor("#EA580C"),
        nebulaSecondary = Color.parseColor("#E11D48"),
        textPrimary = Color.parseColor("#FFF7ED"),
        textSecondary = Color.parseColor("#C4A595"),
        textHint = Color.parseColor("#8A6E60"),
        glassSurface = Color.parseColor("#1EFFFFFF"),
        glassBorder = Color.parseColor("#30FFD7BA"),
        keyCapBg = Color.parseColor("#26FFF7ED"),
        keyCapSpecialBg = Color.parseColor("#18C4A595"),
        keyCapPressedBg = Color.parseColor("#55F97316"),
        keyCapBorder = Color.parseColor("#28FFD7BA"),
        accentPrimary = Color.parseColor("#FB923C"),
        accentSecondary = Color.parseColor("#E11D48"),
        accentOnColor = Color.parseColor("#1A0A04"),
        neovimAccent = Color.parseColor("#FDBA74"),
        neovimBg = Color.parseColor("#30F97316"),
        swatchStart = Color.parseColor("#F97316"),
        swatchEnd = Color.parseColor("#E11D48")
    )

    val SYNTHWAVE = ThemePalette(
        id = "synthwave",
        displayName = "Synthwave",
        isLight = false,
        bgTop = Color.parseColor("#090415"),
        bgMid = Color.parseColor("#180A33"),
        bgBottom = Color.parseColor("#0A0414"),
        nebulaPrimary = Color.parseColor("#D946EF"),
        nebulaSecondary = Color.parseColor("#06B6D4"),
        textPrimary = Color.parseColor("#FAF5FF"),
        textSecondary = Color.parseColor("#B69CE0"),
        textHint = Color.parseColor("#7E65A8"),
        glassSurface = Color.parseColor("#1EFFFFFF"),
        glassBorder = Color.parseColor("#36E879F9"),
        keyCapBg = Color.parseColor("#26FAF5FF"),
        keyCapSpecialBg = Color.parseColor("#1CB69CE0"),
        keyCapPressedBg = Color.parseColor("#55E879F9"),
        keyCapBorder = Color.parseColor("#30E879F9"),
        accentPrimary = Color.parseColor("#E879F9"),
        accentSecondary = Color.parseColor("#06B6D4"),
        accentOnColor = Color.parseColor("#180520"),
        neovimAccent = Color.parseColor("#67E8F9"),
        neovimBg = Color.parseColor("#3006B6D4"),
        swatchStart = Color.parseColor("#FF1CF7"),
        swatchEnd = Color.parseColor("#00F0FF")
    )

    val FOREST = ThemePalette(
        id = "forest",
        displayName = "Emerald",
        isLight = false,
        bgTop = Color.parseColor("#05100D"),
        bgMid = Color.parseColor("#0A201A"),
        bgBottom = Color.parseColor("#040B09"),
        nebulaPrimary = Color.parseColor("#10B981"),
        nebulaSecondary = Color.parseColor("#0EA5E9"),
        textPrimary = Color.parseColor("#ECFDF5"),
        textSecondary = Color.parseColor("#8FB8A9"),
        textHint = Color.parseColor("#5C8577"),
        glassSurface = Color.parseColor("#1DFFFFFF"),
        glassBorder = Color.parseColor("#306EE7B7"),
        keyCapBg = Color.parseColor("#24ECFDF5"),
        keyCapSpecialBg = Color.parseColor("#1A8FB8A9"),
        keyCapPressedBg = Color.parseColor("#5510B981"),
        keyCapBorder = Color.parseColor("#2A6EE7B7"),
        accentPrimary = Color.parseColor("#34D399"),
        accentSecondary = Color.parseColor("#38BDF8"),
        accentOnColor = Color.parseColor("#031912"),
        neovimAccent = Color.parseColor("#6EE7B7"),
        neovimBg = Color.parseColor("#3010B981"),
        swatchStart = Color.parseColor("#10B981"),
        swatchEnd = Color.parseColor("#38BDF8")
    )

    val NOIR_GOLD = ThemePalette(
        id = "noir_gold",
        displayName = "Noir Gold",
        isLight = false,
        bgTop = Color.parseColor("#0B0A09"),
        bgMid = Color.parseColor("#191612"),
        bgBottom = Color.parseColor("#080706"),
        nebulaPrimary = Color.parseColor("#D97706"),
        nebulaSecondary = Color.parseColor("#92400E"),
        textPrimary = Color.parseColor("#FEFCE8"),
        textSecondary = Color.parseColor("#B8A98E"),
        textHint = Color.parseColor("#80725C"),
        glassSurface = Color.parseColor("#1DFFFFFF"),
        glassBorder = Color.parseColor("#33FDE68A"),
        keyCapBg = Color.parseColor("#24FEFCE8"),
        keyCapSpecialBg = Color.parseColor("#1AB8A98E"),
        keyCapPressedBg = Color.parseColor("#55F59E0B"),
        keyCapBorder = Color.parseColor("#2DFDE68A"),
        accentPrimary = Color.parseColor("#FBBF24"),
        accentSecondary = Color.parseColor("#D97706"),
        accentOnColor = Color.parseColor("#1A1203"),
        neovimAccent = Color.parseColor("#FDE68A"),
        neovimBg = Color.parseColor("#30F59E0B"),
        swatchStart = Color.parseColor("#FDE68A"),
        swatchEnd = Color.parseColor("#B45309")
    )

    val DAYLIGHT = ThemePalette(
        id = "daylight",
        displayName = "Daylight",
        isLight = true,
        bgTop = Color.parseColor("#F7F9FE"),
        bgMid = Color.parseColor("#EEF3FC"),
        bgBottom = Color.parseColor("#E6EEFA"),
        nebulaPrimary = Color.parseColor("#60A5FA"),
        nebulaSecondary = Color.parseColor("#C084FC"),
        textPrimary = Color.parseColor("#0F172A"),
        textSecondary = Color.parseColor("#475569"),
        textHint = Color.parseColor("#64748B"),
        glassSurface = Color.parseColor("#D6FFFFFF"),
        glassBorder = Color.parseColor("#240F172A"),
        keyCapBg = Color.parseColor("#F2FFFFFF"),
        keyCapSpecialBg = Color.parseColor("#DCE4F2"),
        keyCapPressedBg = Color.parseColor("#553B82F6"),
        keyCapBorder = Color.parseColor("#220F172A"),
        accentPrimary = Color.parseColor("#2563EB"),
        accentSecondary = Color.parseColor("#6366F1"),
        accentOnColor = Color.parseColor("#FFFFFF"),
        neovimAccent = Color.parseColor("#0D9488"),
        neovimBg = Color.parseColor("#240D9488"),
        swatchStart = Color.parseColor("#93C5FD"),
        swatchEnd = Color.parseColor("#6366F1")
    )

    val all: List<ThemePalette> = listOf(
        AURORA,
        EMBER,
        SYNTHWAVE,
        FOREST,
        NOIR_GOLD,
        DAYLIGHT
    )

    fun byId(id: String?): ThemePalette {
        return all.firstOrNull { it.id == id } ?: AURORA
    }
}
