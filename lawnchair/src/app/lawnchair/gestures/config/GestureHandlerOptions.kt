package app.lawnchair.gestures.config

import android.app.Activity
import android.content.Context

val gestureHandlerOptions = listOf(
    GestureHandlerOption.NoOp,
    GestureHandlerOption.Sleep,
    GestureHandlerOption.Recents,
    GestureHandlerOption.OpenNotifications,
    GestureHandlerOption.OpenQuickSettings,
    GestureHandlerOption.OpenAppDrawer,
    GestureHandlerOption.OpenAppSearch,
    GestureHandlerOption.OpenSearch,
    GestureHandlerOption.OpenApp,
    GestureHandlerOption.OpenAssistant,
)

// Fork: app search stays available with the deck layout (the drawer still exists and its
// search works), only "open app drawer" is hidden.
private val optionsDisabledInDeckLayout = setOf(
    GestureHandlerOption.OpenAppDrawer,
)

fun filterGestureHandlerOptions(deckLayoutEnabled: Boolean): List<GestureHandlerOption> {
    if (!deckLayoutEnabled) return gestureHandlerOptions
    return gestureHandlerOptions.filterNot { it in optionsDisabledInDeckLayout }
}

suspend fun GestureHandlerOption.buildConfigFrom(context: Context): GestureHandlerConfig? {
    val activity = context as? Activity ?: return null
    return buildConfig(activity)
}
