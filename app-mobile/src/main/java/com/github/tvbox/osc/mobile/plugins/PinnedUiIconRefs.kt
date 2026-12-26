package com.github.tvbox.osc.mobile.plugins

import androidx.annotation.Keep
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.MarkEmailUnread
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Sync

/**
 * Pinned UI 1.0.0 (tools/plugin-api/supported-ui.json) imports these icon
 * classes from the host. They are no longer used by current UI code, so
 * reference them from the host partition to keep them in host exports;
 * otherwise a host-only upgrade breaks the installed UI.
 */
@Keep
internal val pinnedUiIconRefs = listOf<Any>(
    FastOutLinearInEasing,
    Icons.AutoMirrored.Rounded.OpenInNew,
    Icons.Rounded.BookmarkBorder,
    Icons.Rounded.Check,
    Icons.Rounded.ChevronRight,
    Icons.Rounded.Close,
    Icons.Rounded.CloudSync,
    Icons.Rounded.CloudUpload,
    Icons.Rounded.Code,
    Icons.Rounded.ContentCopy,
    Icons.Rounded.ContentPaste,
    Icons.Rounded.Devices,
    Icons.Rounded.Dns,
    Icons.Rounded.Extension,
    Icons.Rounded.LinkOff,
    Icons.Rounded.LocalFireDepartment,
    Icons.Rounded.MarkEmailUnread,
    Icons.Rounded.Public,
    Icons.Rounded.Refresh,
    Icons.Rounded.Star,
    Icons.Rounded.Sync,
)
