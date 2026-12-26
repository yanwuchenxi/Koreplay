package com.github.tvbox.osc.player;

import android.content.Context;

import xyz.doikki.videoplayer.mpv.MpvPlayer;

/** Host-side mpv player; construction requires the mpv plugin to be installed. */
public class MpvMediaPlayer extends MpvPlayer {

    public MpvMediaPlayer(Context context) {
        super(context);
        com.github.tvbox.osc.security.ExecutionGuard.require("mpv");
    }
}
