package xyz.doikki.videoplayer.player;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Locale;

/** 播放事件流水，环形缓冲最近 N 条，诊断报告用；只存格式与错误，不存 URL 和请求头 */
public final class PlaybackEventLog {

    private static final int MAX_EVENTS = 200;
    private static final Deque<String> EVENTS = new ArrayDeque<>(MAX_EVENTS + 8);
    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA);

    /** 宿主注入的镜像出口（运行日志文件/logcat）；此前流水只进诊断报告，用户日志里看不到 MPV 行 */
    private static volatile java.util.function.Consumer<String> sink;

    private PlaybackEventLog() {
    }

    public static void setSink(java.util.function.Consumer<String> consumer) {
        sink = consumer;
    }

    public static synchronized void log(String event) {
        if (EVENTS.size() >= MAX_EVENTS) EVENTS.pollFirst();
        EVENTS.addLast(TIME.format(new Date()) + " " + event);
        java.util.function.Consumer<String> mirror = sink;
        if (mirror != null) {
            try {
                mirror.accept(event);
            } catch (Throwable ignored) {
            }
        }
    }

    public static synchronized void clear() {
        EVENTS.clear();
    }

    public static synchronized String dump(String linePrefix) {
        StringBuilder builder = new StringBuilder();
        for (String event : EVENTS) {
            if (builder.length() > 0) builder.append('\n');
            builder.append(linePrefix).append(event);
        }
        return builder.toString();
    }
}
