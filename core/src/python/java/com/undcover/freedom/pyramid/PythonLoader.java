package com.undcover.freedom.pyramid;

import android.app.Application;
import android.content.Context;
import android.util.Base64;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;
import com.github.catvod.Proxy;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderNull;

import com.github.catvod.net.OkHttp;
import com.github.tvbox.osc.util.OkGoHelper;


import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;

public class PythonLoader {
    private final ConcurrentHashMap<String, Spider> spiders = new ConcurrentHashMap<>();
    private static PythonLoader sInstance;
    private Application app;
    private final HashMap<String, JSONObject> siteMap;
    private volatile int spiderGeneration;
    Python pyInstance;
    PyObject pyApp;
    Python.Platform androidPlatform;

    public PythonLoader() {
        siteMap = new HashMap<>();
    }

    public void clear() {
        for (Spider spider : spiders.values()) {
            spider.destroy();
        }
        spiders.clear();
        siteMap.clear();
    }

    /**
     * 长按刷新失效：销毁全部 py spider 实例、清 app.py 全局实例表、删源文件缓存。
     * siteMap（配置依赖映射）保留；generation 防止刷新前在飞的 init 完成后再把旧实例塞回缓存。
     */
    public void invalidateSpiders() {
        spiderGeneration++;
        for (Spider spider : spiders.values()) {
            try { spider.destroy(); } catch (Throwable ignored) {}
        }
        spiders.clear();
        if (pyApp != null) {
            try { pyApp.callAttr("clearSpiderInstances"); } catch (Throwable ignored) {}
        }
        if (cache != null && !cache.isEmpty()) deleteChildren(new File(cache));
    }

    private static void deleteChildren(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isDirectory()) deleteChildren(file);
            try { file.delete(); } catch (Throwable ignored) {}
        }
    }

    public static PythonLoader getInstance() {
        if (sInstance == null) {
            synchronized (PyToast.class) {
                if (sInstance == null) {
                    sInstance = new PythonLoader();
                }
            }
        }
        return sInstance;
    }

    private void setSdk(Context context) {
        int logLevel = PyLog.LEVEL_V;
        PyLog.getInstance().setLogLevel(logLevel).setFilter(PyLog.FILTER_NW | PyLog.FILTER_LC);
        PyLog.TagConstant.TAG_APP = "PythonLoader";

        PyToast.init(context);
    }

    public void setConfig(String config) {
        try {
            siteMap.clear();
            JSONObject configJo = new JSONObject(config);
            JSONArray siteList = configJo.getJSONArray("sites");
            for (int i = 0; i < siteList.length(); i++) {
                JSONObject jo = siteList.getJSONObject(i);
                String key = jo.optString("api");
                siteMap.put(key, jo);
            }
        } catch (JSONException e) {
            e.printStackTrace();
        }
    }

    public PythonLoader setApplication(Application app) {
        com.github.tvbox.osc.security.ExecutionGuard.require("python");
        this.app = app;
        setSdk(this.app);
        if (pyInstance == null) {
            try {
                if (!Python.isStarted()) {
                    androidPlatform = new AndroidPlatform(app);
                    Python.start(androidPlatform);
                }
                pyInstance = Python.getInstance();
                pyApp = pyInstance.getModule("app");
            } catch (Throwable th) {
                throw new RuntimeException(th);
            }
        }
        File pyCache = new File(app.getCacheDir(), "py");
        if (!pyCache.exists()) pyCache.mkdirs();
        setPluginConfig(pyCache.getAbsolutePath());
        return this;
    }

    String cache = "";

    public PythonLoader setPluginConfig(String config) {
        if (config == null || config.isEmpty()) {
            this.cache = "";
        } else if (config.endsWith(File.separator)) {
            this.cache = config;
        } else {
            this.cache = config + File.separator;
        }
        return this;
    }

    String getCachePath() {
        return cache;
    }

    public String getUrlByApi(String api) {
        String key = "";
        String url = "";
        if (siteMap.containsKey(api)) {
            JSONObject jo = siteMap.get(api);
            key = jo.optString("key");
            url = jo.optString("ext");
        }
        if (!key.isEmpty() && !url.isEmpty()) {
            if (spiders.containsKey(key)) {
                return "";
            } else {
                return url;
            }
        }
        return "";
    }

    public Spider getSpider(String key, String url) throws Exception {
        return getSpider(key, url, "");
    }

    public Spider getSpider(String key, String url, String ext) throws Exception {
        if (app == null) throw new Exception("set application first");
        if (spiders.containsKey(key)) {
            PyLog.d(key + " :缓存加载成功！");
            return spiders.get(key);
        }

        // init 可能联网解析域名（代理优先+直连兜底）叠加 Chaquopy 冷启动：
        // 超时放宽到 90 秒；超时不中断，后台完成后再入缓存，下次进入直接命中
        final int generation = spiderGeneration;
        ExecutorService executor = Executors.newSingleThreadExecutor();
        PythonSpider sp = new PythonSpider(key, cache);
        java.util.concurrent.CompletableFuture<String> task =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        sp.init(app, url, ext);
                        return sp.isLoadSuccess() ? "" : sp.loadError();
                    } catch (Throwable th) {
                        return th.getMessage() != null ? th.getMessage() : th.toString();
                    }
                }, executor);
        task.whenComplete((error, th) -> {
            if ((error == null || error.isEmpty()) && sp.isLoadSuccess() && generation == spiderGeneration) spiders.put(key, sp);
            executor.shutdown();
        });
        try {
            String error = task.get(90, TimeUnit.SECONDS);
            if (error == null || error.isEmpty()) {
                if (generation == spiderGeneration) spiders.put(key, sp);
                return sp;
            }
            PyLog.e("echo-init失败 " + key + ": " + error);
            return new DiagnosticSpider(key, url, error);
        } catch (TimeoutException e) {
            PyLog.e("echo-init方法执行超时(90s) " + key);
            return new DiagnosticSpider(key, url, "init 超时（90 秒），后台仍在加载，稍后重新进入该源");
        } catch (ExecutionException | InterruptedException e) {
            PyLog.e("echo-init:ExecutionException|InterruptedException");
            return new DiagnosticSpider(key, url, "init 异常: " + e.getMessage());
        }
    }

    public String localProxyUrl() {
        return Proxy.getUrl(true);
    }

    public Map<String, String> str2map(String header) {
        Map<String, String> map = new HashMap<>();
        if (header == null || header.isEmpty())
            return map;
        try {
            JSONObject jo = new JSONObject(header);
            for (Iterator<String> it = jo.keys(); it.hasNext(); ) {
                String key = it.next();
                String value = jo.optString(key);
                map.put(key, value);
            }
        } catch (JSONException e) {
            e.printStackTrace();
        }
        return map;
    }

    public InputStream getFileStream(String url, String param, String header) {
        if (streamCallback != null) {
            return streamCallback.get(url, str2map(param), str2map(header));
        } else {
            try {
                okhttp3.OkHttpClient client = OkGoHelper.getDefaultClient();
                if (client == null) client = OkHttp.client();
                Response response = client.newCall(getRequest(url, str2map(param), str2map(header))).execute();
                if (response.body() != null) return response.body().byteStream();
                response.close();
                return new ByteArrayInputStream(new byte[0]);
            } catch (Exception e) {
                return new ByteArrayInputStream(new byte[0]);
            }
        }
    }

    public String getFileString(String url, String header) {
        if (stringCallback != null) {
            return stringCallback.get(url, str2map(header));
        } else {
            return OkHttp.string(url, str2map(header));
        }
    }

    private Request getRequest(String url, Map<String, String> paramsMap, Map<String, String> headerMap) {
        HttpUrl httpUrl = HttpUrl.parse(url);
        if (httpUrl != null && paramsMap != null && !paramsMap.isEmpty()) {
            HttpUrl.Builder builder = httpUrl.newBuilder();
            for (Map.Entry<String, String> entry : paramsMap.entrySet()) {
                builder.addQueryParameter(entry.getKey(), entry.getValue());
            }
            httpUrl = builder.build();
        }
        Request.Builder builder = new Request.Builder();
        if (httpUrl != null) {
            builder.url(httpUrl);
        } else {
            builder.url(url);
        }
        if (headerMap != null) {
            for (Map.Entry<String, String> entry : headerMap.entrySet()) {
                builder.addHeader(entry.getKey(), entry.getValue());
            }
        }
        return builder.build();
    }

    FileStreamCallback streamCallback;
    FileStringCallback stringCallback;

    public PythonLoader setFileStreamCallback(FileStreamCallback callback) {
        streamCallback = callback;
        return this;
    }

    public PythonLoader setFileStringCallback(FileStringCallback callback) {
        stringCallback = callback;
        return this;
    }

    public interface FileStreamCallback {
        InputStream get(String url, Map<String, String> paramsMap, Map<String, String> headerMap);
    }

    public interface FileStringCallback {
        String get(String url, Map<String, String> headerMap);
    }
}
