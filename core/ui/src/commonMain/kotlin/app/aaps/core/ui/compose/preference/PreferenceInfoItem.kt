package app.aaps.core.ui.compose.preference

import androidx.compose.runtime.Composable
import app.aaps.core.keys.interfaces.PreferenceItem

/**
 * A line in a preference list that only shows something: no setting, nothing to change. For a value a
 * user needs to see next to the settings that use it, for example the last ketone value on the AIMI
 * DKA page.
 *
 * It is part of the screen definition, so every renderer draws it: the plugin's own pages, the plain
 * preference screen a notification or the search opens, and the sheet. Search and the tree checks skip
 * it, because it has no preference key.
 *
 * @param key a name for the line, unique on its screen. Not a preference key.
 * @param content what to draw. It reads its own state, so it stays up to date.
 */
class PreferenceInfoItem(val key: String, val content: @Composable () -> Unit) : PreferenceItem
