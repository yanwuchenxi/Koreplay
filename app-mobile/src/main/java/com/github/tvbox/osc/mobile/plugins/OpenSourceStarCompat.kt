package com.github.tvbox.osc.mobile.plugins

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember

/**
 * Compatibility stubs for pinned UI 1.0.0 (tools/plugin-api/supported-ui.json).
 * The upstream star-farming components were removed in YanPlay, but the
 * already-released UI plugin imports these symbols from the host; keeping
 * no-op stubs lets a host-only upgrade keep loading that UI.
 */
@Stable
class OpenSourceStarState

object OpenSourceStarRepository {
    fun dismissStartupForSession() = Unit
    fun dismissStartupForever(context: Context) = Unit
}

@Suppress("UNUSED_PARAMETER")
fun openOpenSourceStarRepo(context: Context) = Unit

@Composable
fun rememberOpenSourceStarState(): OpenSourceStarState = remember { OpenSourceStarState() }

@Suppress("UNUSED_PARAMETER")
@Composable
fun OpenSourceStarStartupDialog(
    state: OpenSourceStarState,
    onDismiss: () -> Unit,
    onOpenRepo: () -> Unit,
    onNeverShow: () -> Unit,
) = Unit
