package com.github.tvbox.osc.util;

import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.bean.AbsSortXml;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.orhanobut.hawk.Hawk;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 首页分类（homeContent）落盘缓存 + 最近使用站（MRU）名单。
 *
 * 参照 tvbox-mobile 的 SiteCacheStore 口径（该仓 SourceViewModel 的调用契约：
 * persistSort / loadSortAsync / invalidate / invalidateAll / recordMru / getMruKeys），
 * 本地实现要点：
 * - 每站一个 JSON 文件（Gson 序列化 AbsSortXml，带版本号与时间戳信封），
 *   写走单线程 IO 池 + 临时文件改名，杀进程/写一半不留坏文件；
 * - 读异步：loadSortAsync 在 IO 线程读盘解析，回调也在 IO 线程，
 *   调用方只做 postValue / 入内存缓存，主线程零阻塞；
 * - 文件名用 sourceKey 的 MD5，key 里有什么字符都不怕；
 * - MRU 名单存 Hawk（最近在前，上限 8），供预热最近 3 站；
 * - 失效口径与内存缓存一致：clearSortCache → invalidate(key)，
 *   配置变更 clearRuntimeCache → invalidateAll()（含 MRU 一并清，
 *   旧配置的站 key 在新配置里多半不存在，留着只会预热空气）。
 *
 * 注意：落盘的是「上次成功」的首页数据，可能过期——调用方命中后必须
 * 先上屏再后台静默刷新（见 SourceViewModel.getSortInternal），不能当新鲜数据用。
 * 带 action 条目的分类不入缓存（调用方 cacheSort 已过滤），这里不再二次判断。
 */
public final class SiteCacheStore {

    private static final int VERSION = 1;
    private static final int MRU_LIMIT = 8;
    private static final String HAWK_MRU = "yanplay_home_mru";
    /** 落盘缓存最长寿命：超过 7 天的直接当没有，避免很久没打开的站上屏远古数据。 */
    private static final long MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;

    private static final Gson GSON = new Gson();
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "site-cache-io");
        t.setDaemon(true);
        return t;
    });

    private SiteCacheStore() {
    }

    public interface LoadCallback {
        /** diskSort 为 null 表示未命中/已过期/文件损坏，调用方走正常取数。 */
        void onLoaded(AbsSortXml diskSort);
    }

    private static File cacheDir() {
        App app = App.getInstance();
        if (app == null) return null;
        File dir = new File(app.getCacheDir(), "site-home-cache");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static File fileFor(String sourceKey) {
        File dir = cacheDir();
        if (dir == null || sourceKey == null) return null;
        return new File(dir, MD5.string2MD5(sourceKey) + ".json");
    }

    /** 异步落盘一份首页分类（调用方已过滤失败/action 数据）。 */
    public static void persistSort(final String sourceKey, final AbsSortXml sortXml) {
        if (sourceKey == null || sortXml == null) return;
        IO.execute(() -> {
            try {
                File file = fileFor(sourceKey);
                if (file == null) return;
                JsonObject envelope = new JsonObject();
                envelope.addProperty("v", VERSION);
                envelope.addProperty("key", sourceKey);
                envelope.addProperty("ts", System.currentTimeMillis());
                envelope.add("data", GSON.toJsonTree(sortXml));
                File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(envelope.toString().getBytes(StandardCharsets.UTF_8));
                }
                if (!tmp.renameTo(file)) {
                    // 个别文件系统 rename 覆盖失败：删旧再改名，仍失败就清临时文件放弃本轮
                    file.delete();
                    if (!tmp.renameTo(file)) tmp.delete();
                }
            } catch (Throwable th) {
                LOG.i("echo-site-cache persist fail key=" + sourceKey + " " + th.getClass().getSimpleName());
            }
        });
    }

    /** 异步读盘：命中且未过期回调数据，否则回调 null。回调在 IO 线程。 */
    public static void loadSortAsync(final String sourceKey, final LoadCallback callback) {
        if (callback == null) return;
        if (sourceKey == null) {
            callback.onLoaded(null);
            return;
        }
        IO.execute(() -> {
            AbsSortXml result = null;
            try {
                File file = fileFor(sourceKey);
                if (file != null && file.isFile()) {
                    byte[] bytes;
                    try (FileInputStream in = new FileInputStream(file)) {
                        bytes = new byte[(int) Math.min(file.length(), 8 * 1024 * 1024)];
                        int read = 0;
                        while (read < bytes.length) {
                            int n = in.read(bytes, read, bytes.length - read);
                            if (n < 0) break;
                            read += n;
                        }
                    }
                    JsonObject envelope = JsonParser.parseString(
                            new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
                    long ts = envelope.has("ts") ? envelope.get("ts").getAsLong() : 0;
                    String key = envelope.has("key") ? envelope.get("key").getAsString() : null;
                    if (sourceKey.equals(key)
                            && System.currentTimeMillis() - ts <= MAX_AGE_MS
                            && envelope.has("data")) {
                        result = GSON.fromJson(envelope.get("data"), AbsSortXml.class);
                        if (result != null) result.sourceKey = sourceKey;
                    } else {
                        file.delete();
                    }
                }
            } catch (Throwable th) {
                LOG.i("echo-site-cache load fail key=" + sourceKey + " " + th.getClass().getSimpleName());
                result = null;
            }
            callback.onLoaded(result);
        });
    }

    /** 清单站落盘缓存（长按重载/手动刷新走此路，与内存缓存同口径）。 */
    public static void invalidate(final String sourceKey) {
        if (sourceKey == null) return;
        IO.execute(() -> {
            try {
                File file = fileFor(sourceKey);
                if (file != null) file.delete();
            } catch (Throwable ignored) {
            }
        });
    }

    /** 配置变更全量失效：落盘文件 + MRU 名单一起清。 */
    public static void invalidateAll() {
        try {
            Hawk.delete(HAWK_MRU);
        } catch (Throwable ignored) {
        }
        IO.execute(() -> {
            try {
                File dir = cacheDir();
                File[] files = dir == null ? null : dir.listFiles();
                if (files != null) {
                    for (File file : files) file.delete();
                }
            } catch (Throwable ignored) {
            }
        });
    }

    /** 记录一次前台切站（最近在前，去重，上限 {@link #MRU_LIMIT}）。 */
    public static void recordMru(String sourceKey) {
        if (sourceKey == null || sourceKey.isEmpty()) return;
        try {
            List<String> keys = getMruKeys();
            keys.remove(sourceKey);
            keys.add(0, sourceKey);
            while (keys.size() > MRU_LIMIT) keys.remove(keys.size() - 1);
            JsonArray array = new JsonArray();
            for (String key : keys) array.add(key);
            Hawk.put(HAWK_MRU, array.toString());
        } catch (Throwable ignored) {
        }
    }

    /** MRU 名单，最近在前；无记录返回空表。 */
    public static List<String> getMruKeys() {
        List<String> keys = new ArrayList<>();
        try {
            String raw = Hawk.get(HAWK_MRU, "");
            if (raw != null && !raw.isEmpty()) {
                JsonArray array = JsonParser.parseString(raw).getAsJsonArray();
                for (JsonElement element : array) {
                    String key = element.getAsString();
                    if (key != null && !key.isEmpty() && !keys.contains(key)) keys.add(key);
                }
            }
        } catch (Throwable ignored) {
        }
        return keys;
    }
}
