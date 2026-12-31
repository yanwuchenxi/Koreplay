package com.github.tvbox.osc.viewmodel;

import android.text.TextUtils;

import android.util.Base64;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

import com.github.catvod.net.OkHttp;
import com.github.catvod.crawler.Spider;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.bean.AbsJson;
import com.github.tvbox.osc.bean.AbsSortJson;
import com.github.tvbox.osc.bean.AbsSortXml;
import com.github.tvbox.osc.bean.AbsXml;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.MovieSort;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.player.thirdparty.RemoteTVBox;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.MD5;
import com.github.tvbox.osc.util.SiteCacheStore;
import com.github.tvbox.osc.util.thunder.Thunder;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.Response;
import com.lzy.okgo.request.GetRequest;
import com.orhanobut.hawk.Hawk;
import com.thoughtworks.xstream.XStream;
import com.thoughtworks.xstream.io.xml.DomDriver;

import org.greenrobot.eventbus.EventBus;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;


import java.io.IOException;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import okhttp3.Call;

/**
 * @author pj567
 * @date :2020/12/18
 * @description:
 */
public class SourceViewModel extends ViewModel {
    private static final String PUSH_AGENT = "push_agent";
    private static final String PUSH_FALLBACK = "push_fallback";
    private static final String PUSH_HEADERS_MARKER = "@Headers=";
    private static final String PUSH_DIRECT_FLAG = "直连";
    private static final String PUSH_SNIFF_FLAG = "嗅探";

    public MutableLiveData<AbsSortXml> sortResult;
    public MutableLiveData<AbsXml> listResult;
    public MutableLiveData<AbsXml> searchResult;
    public MutableLiveData<AbsXml> quickSearchResult;
    public MutableLiveData<AbsXml> detailFallbackSearchResult;
    public MutableLiveData<AbsXml> detailResult;
    public MutableLiveData<JSONObject> actionResult;
    public MutableLiveData<JSONObject> playResult;
    public Gson gson;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger playRequestSeq = new AtomicInteger();
    private boolean resolvePushDetails = true;

    /** 移动端在选中 push:// 集时跳转详情，避免混合线路被整体改成推送源。 */
    public void setResolvePushDetails(boolean resolve) {
        resolvePushDetails = resolve;
    }

    public interface DetailResponseListener { boolean onDetailResponse(String sourceKey, String body); }
    private static volatile DetailResponseListener detailResponseListener;
    public static void setDetailResponseListener(DetailResponseListener listener) { detailResponseListener = listener; }
    private boolean notifyDetailResponse(String sourceKey, String body) {
        DetailResponseListener listener = detailResponseListener;
        return listener != null && body != null && !body.isEmpty() && listener.onDetailResponse(sourceKey, body);
    }

    public SourceViewModel() {
        sortResult = new MutableLiveData<>();
        listResult = new MutableLiveData<>();
        searchResult = new MutableLiveData<>();
        quickSearchResult = new MutableLiveData<>();
        detailFallbackSearchResult = new MutableLiveData<>();
        detailResult = new MutableLiveData<>();
        actionResult = new MutableLiveData<>();
        playResult = new MutableLiveData<>();
        gson=new Gson();
    }

    private static String sourceName(SourceBean sourceBean) {
        return sourceBean == null ? "null" : sourceBean.getName();
    }

    private static void trace(String flow, SourceBean sourceBean, String phase, String detail) {
        LOG.trace(flow, sourceBean == null ? null : sourceBean.getKey(), sourceName(sourceBean), phase, detail);
    }

    private static String safe(String value) {
        return value == null ? "null" : value;
    }

    private static String summarizeSort(AbsSortXml data) {
        if (data == null) return "result=null";
        StringBuilder out = new StringBuilder();
        int classCount = data.classes == null || data.classes.sortList == null ? 0 : data.classes.sortList.size();
        int listCount = data.list == null || data.list.videoList == null ? 0 : data.list.videoList.size();
        int homeCount = data.videoList == null ? 0 : data.videoList.size();
        out.append("classes=").append(classCount).append(" list=").append(listCount).append(" home=").append(homeCount);
        if (data.classes != null && data.classes.sortList != null) {
            for (MovieSort.SortData item : data.classes.sortList) {
                out.append(" | class{id=").append(safe(item.id)).append(",name=").append(safe(item.name))
                        .append(",style=").append(safe(item.style)).append(",flag=").append(safe(item.flag)).append("}");
            }
        }
        appendVideoSummary(out, data.videoList != null ? data.videoList : (data.list == null ? null : data.list.videoList));
        return out.toString();
    }

    private static String summarizeXml(AbsXml data) {
        if (data == null) return "result=null";
        int count = data.movie == null || data.movie.videoList == null ? 0 : data.movie.videoList.size();
        StringBuilder out = new StringBuilder("videos=").append(count).append(" msg=").append(safe(data.msg));
        appendVideoSummary(out, data.movie == null ? null : data.movie.videoList);
        return out.toString();
    }

    private static void appendVideoSummary(StringBuilder out, List<Movie.Video> videos) {
        if (videos == null) return;
        int limit = Math.min(videos.size(), 30);
        for (int i = 0; i < limit; i++) {
            Movie.Video item = videos.get(i);
            if (item == null) continue;
            out.append(" | vod{id=").append(safe(item.id)).append(",name=").append(safe(item.name))
                    .append(",remarks=").append(safe(item.note)).append(",state=").append(safe(item.state))
                    .append(",tag=").append(safe(item.tag)).append(",yearText=").append(safe(item.yearText)).append(",year=").append(item.year)
                    .append(",style=").append(safe(item.style)).append("}");
        }
        if (videos.size() > limit) out.append(" | ...").append(videos.size() - limit).append(" more");
    }

    /**
     * Spider 按站分道执行器（参照 tvbox-mobile 的 SpiderExecutor 口径），
     * 取代原全局单车道优先级队列：
     * - 同站串行：每站一条单线程道，站内按优先级（前台先于后台）+ 提交序，
     *   保住蜘蛛实例会话/内部状态不被同站并发污染（原单车道的立身之本）；
     * - 站间并行：切 A→B 时 B 的 homeContent 立刻发车，不排在 A 的慢请求后面。
     *   站道上限 10 条 LRU，只淘汰空闲道（无排队/在跑/重排等待），全忙时临时超限不丢任务；
     * - 后台让行：后台任务（文件夹补封面/静默刷新/预热）全局最多 2 个并发，
     *   信号量拿不到就延迟重排（300ms 起翻倍、封顶 2s、最多 30 轮后放弃并回调 onPurged），
     *   不占着站道堵同站前台；
     * - purgeLowPriority 语义保留：清掉所有道上未开始的后台任务（含重排等待中），
     *   逐个回调 onPurged 让等待方立刻收尾，不挂满超时；
     * - 无站信息的 execute()/submit()（旧插件、checkThunder 等）走通用道 "" 串行，
     *   spThreadPool 字段类型保持 ExecutorService，老插件按旧描述符引用不炸。
     *
     * Python 源不在这里并行：Chaquopy 单解释器 + app.py 全局表无锁，
     * 由 callSpider 的全局锁把 Python 调用串行化，非 Python 站才真正站间并行。
     */
    public static final class SpiderExecutor extends AbstractExecutorService {
        private static final int PRIORITY_FOREGROUND = 0;
        private static final int PRIORITY_BACKGROUND = 10;
        private static final int MAX_LANES = 10;
        private static final int MAX_BACKGROUND_RUNNING = 2;
        private static final long BACKGROUND_RETRY_DELAY_MS = 300;
        private static final long BACKGROUND_RETRY_MAX_DELAY_MS = 2000;
        private static final int BACKGROUND_MAX_RETRIES = 30;
        private static final String GENERIC_LANE = "";

        private static final class Task implements Runnable, Comparable<Task> {
            final String siteKey;
            final int priority;
            final long sequence;
            final Runnable runnable;
            final Runnable onPurged;
            /** 所属道，入队时定死；active 计数靠它增减，恰好减一次（见状态机注释）。 */
            Lane lane;
            int attempts;
            boolean started;
            boolean purged;

            Task(String siteKey, int priority, long sequence, Runnable runnable, Runnable onPurged) {
                this.siteKey = siteKey;
                this.priority = priority;
                this.sequence = sequence;
                this.runnable = runnable;
                this.onPurged = onPurged;
            }

            boolean isBackground() {
                return priority > PRIORITY_FOREGROUND;
            }

            @Override public void run() { runnable.run(); }

            @Override public int compareTo(Task other) {
                int byPriority = Integer.compare(priority, other.priority);
                return byPriority != 0 ? byPriority : Long.compare(sequence, other.sequence);
            }
        }

        private final class Lane {
            final String siteKey;
            final PriorityBlockingQueue<Task> queue = new PriorityBlockingQueue<>();
            /** 已入队未终结的任务数（排队+在跑+后台重排等待），0 才是可淘汰的空闲道。 */
            final AtomicInteger active = new AtomicInteger();
            volatile boolean stopped;
            final Thread worker;

            Lane(String siteKey) {
                this.siteKey = siteKey;
                worker = new Thread(() -> runLane(this),
                        "yanplay-spider-" + (siteKey.isEmpty() ? "generic" : siteKey));
                worker.setDaemon(true);
                worker.start();
            }
        }

        private final Object lock = new Object();
        /** access-order LRU：get 即刷新最近使用，淘汰从最久未用开始找空闲道。 */
        private final LinkedHashMap<String, Lane> lanes = new LinkedHashMap<>(16, 0.75f, true);
        /** 未终结的后台任务（含重排等待中），purgeLowPriority 靠它全量清。 */
        private final Set<Task> pendingBackground = ConcurrentHashMap.newKeySet();
        private final java.util.concurrent.Semaphore backgroundSemaphore =
                new java.util.concurrent.Semaphore(MAX_BACKGROUND_RUNNING);
        private final java.util.concurrent.ScheduledExecutorService retryScheduler =
                Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "yanplay-spider-bg-retry");
                    t.setDaemon(true);
                    return t;
                });
        /**
         * getFixUrl 等「提交后阻塞等结果」专用池：绝不能进站道（调用方可能正占着
         * 某条道等它，同道自锁）。有界 4/8 + 队列 64，满时 CallerRuns 回落提交线程，
         * Future 仍能完成、等待语义不变（同 tvbox-mobile 的 extendPool 口径）。
         */
        private final ExecutorService extendPool = new java.util.concurrent.ThreadPoolExecutor(
                4, 8, 60L, TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "yanplay-spider-extend");
                    t.setDaemon(true);
                    return t;
                },
                new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
        private final AtomicLong sequence = new AtomicLong();
        private volatile boolean shutdown;

        SpiderExecutor() {
        }

        /** 调用方阻塞等待结果的扩展文本拉取走独立池，不进站道。 */
        public <T> Future<T> submitExtend(Callable<T> callable) {
            return extendPool.submit(callable);
        }

        @Override public void execute(Runnable command) {
            executeForeground(GENERIC_LANE, command);
        }

        /** 前台道：用户正在等的操作（当前站首页/分类/详情/播放）。 */
        public void executeForeground(String siteKey, Runnable command) {
            enqueue(newTask(siteKey, PRIORITY_FOREGROUND, command, null));
        }

        public Future<?> submitForeground(String siteKey, Runnable command) {
            java.util.concurrent.FutureTask<Void> future =
                    new java.util.concurrent.FutureTask<>(command, null);
            executeForeground(siteKey, future);
            return future;
        }

        /** 后台道：补封面/静默刷新/预热。同站排前台之后，全局并发上限 2。 */
        public void executeBackground(String siteKey, Runnable command, Runnable onPurged) {
            Task task = newTask(siteKey, PRIORITY_BACKGROUND, command, onPurged);
            pendingBackground.add(task);
            enqueue(task);
        }

        /** 旧入口保留：无站信息的后台任务走通用道。 */
        public void executeLowPriority(Runnable command, Runnable onPurged) {
            executeBackground(GENERIC_LANE, command, onPurged);
        }

        private Task newTask(String siteKey, int priority, Runnable command, Runnable onPurged) {
            if (command == null) throw new NullPointerException("command");
            if (shutdown) throw new java.util.concurrent.RejectedExecutionException("spider executor shutdown");
            return new Task(siteKey == null ? GENERIC_LANE : siteKey, priority,
                    sequence.getAndIncrement(), command, onPurged);
        }

        private void enqueue(Task task) {
            // 持 task 锁入队：与 purge 标记互斥，避免 purge 在入队前减计数（lane 尚空）
            // 而入队后 active 多计一次、道永不空闲。锁序恒为 task -> lock。
            synchronized (task) {
                if (task.purged) return;
                synchronized (lock) {
                    Lane lane = laneForLocked(task.siteKey);
                    task.lane = lane;
                    lane.active.incrementAndGet();
                    lane.queue.offer(task);
                }
            }
        }

        /** 后台重排再入队：active 计数已在首次入队时计过，不重复计；已被 purge 则跳过。 */
        private void requeueBackground(Task task) {
            synchronized (task) {
                if (task.purged || task.started) return;
                if (shutdown) {
                    task.purged = true;
                    finishCountLocked(task);
                    pendingBackground.remove(task);
                    runOnPurged(task);
                    return;
                }
                // 道还在（active>0 不会被淘汰），直接回原道；持 task 锁与 purge 互斥
                task.lane.queue.offer(task);
            }
        }

        /** 调用方须持有 lock。只淘汰空闲道，全忙允许临时超限。 */
        private Lane laneForLocked(String siteKey) {
            Lane lane = lanes.get(siteKey);
            if (lane != null && !lane.stopped) return lane;
            if (lanes.size() >= MAX_LANES) {
                Iterator<Map.Entry<String, Lane>> it = lanes.entrySet().iterator();
                while (it.hasNext()) {
                    Lane candidate = it.next().getValue();
                    if (candidate.active.get() == 0 && candidate.queue.isEmpty()) {
                        it.remove();
                        candidate.stopped = true;
                        candidate.worker.interrupt();
                        break;
                    }
                }
            }
            Lane created = new Lane(siteKey);
            lanes.put(siteKey, created);
            return created;
        }

        private void runLane(Lane lane) {
            while (!lane.stopped && !shutdown) {
                Task task;
                try {
                    task = lane.queue.take();
                } catch (InterruptedException e) {
                    if (lane.stopped || shutdown) return;
                    continue;
                }
                boolean run = false;
                boolean reschedule = false;
                synchronized (task) {
                    if (task.purged) {
                        // purge 时已减计数、已回调，这里直接丢弃
                        continue;
                    }
                    if (task.isBackground() && !backgroundSemaphore.tryAcquire()) {
                        if (task.attempts >= BACKGROUND_MAX_RETRIES) {
                            task.purged = true;
                            finishCountLocked(task);
                            pendingBackground.remove(task);
                            LOG.i("echo-spider bg give up key=" + task.siteKey
                                    + " retries=" + task.attempts);
                            runOnPurged(task);
                            continue;
                        }
                        task.attempts++;
                        reschedule = true;
                    } else {
                        task.started = true;
                        run = true;
                    }
                }
                if (reschedule) {
                    long delay = Math.min(BACKGROUND_RETRY_MAX_DELAY_MS,
                            BACKGROUND_RETRY_DELAY_MS << Math.min(task.attempts - 1, 3));
                    try {
                        retryScheduler.schedule(() -> requeueBackground(task), delay,
                                TimeUnit.MILLISECONDS);
                    } catch (java.util.concurrent.RejectedExecutionException e) {
                        synchronized (task) {
                            if (!task.purged && !task.started) {
                                task.purged = true;
                                finishCountLocked(task);
                                pendingBackground.remove(task);
                                runOnPurged(task);
                            }
                        }
                    }
                    continue;
                }
                if (!run) continue;
                try {
                    task.runnable.run();
                } catch (Throwable ignored) {
                    // 单个 Spider 任务异常不能杀死整条道
                } finally {
                    if (task.isBackground()) {
                        backgroundSemaphore.release();
                        pendingBackground.remove(task);
                    }
                    synchronized (task) {
                        finishCountLocked(task);
                    }
                    // cancel(true) 的中断标记别毒下一任务的 future.get
                    Thread.interrupted();
                }
            }
        }

        /** active 恰好减一次：终结路径（跑完/purge/放弃）互斥，由 synchronized(task) 保证。 */
        private void finishCountLocked(Task task) {
            if (task.lane != null) task.lane.active.decrementAndGet();
        }

        private void runOnPurged(Task task) {
            if (task.onPurged != null) {
                try { task.onPurged.run(); } catch (Throwable ignored) { }
            }
        }

        /**
         * 用户请求进队前清掉还没开始的后台任务（所有站，含重排等待中），
         * 并回调等待方，别让它挂满超时。已在跑的不动。
         */
        public int purgeLowPriority() {
            List<Task> purged = new ArrayList<>();
            for (Task task : pendingBackground) {
                synchronized (task) {
                    if (!task.started && !task.purged) {
                        task.purged = true;
                        finishCountLocked(task);
                        purged.add(task);
                    }
                }
            }
            if (!purged.isEmpty()) {
                pendingBackground.removeAll(purged);
                synchronized (lock) {
                    for (Lane lane : lanes.values()) {
                        lane.queue.removeIf(task -> task.purged);
                    }
                }
                for (Task task : purged) runOnPurged(task);
            }
            return purged.size();
        }

        @Override public void shutdown() {
            shutdown = true;
            retryScheduler.shutdown();
            extendPool.shutdown();
            synchronized (lock) {
                for (Lane lane : lanes.values()) lane.worker.interrupt();
            }
        }

        @Override public List<Runnable> shutdownNow() {
            shutdown = true;
            retryScheduler.shutdownNow();
            extendPool.shutdownNow();
            List<Runnable> pending = new ArrayList<>();
            synchronized (lock) {
                for (Lane lane : lanes.values()) {
                    Task task;
                    while ((task = lane.queue.poll()) != null) pending.add(task.runnable);
                    lane.worker.interrupt();
                }
            }
            return pending;
        }

        @Override public boolean isShutdown() { return shutdown; }

        @Override public boolean isTerminated() {
            if (!shutdown) return false;
            synchronized (lock) {
                for (Lane lane : lanes.values()) {
                    if (lane.worker.isAlive()) return false;
                }
            }
            return true;
        }

        @Override public boolean awaitTermination(long timeout, TimeUnit unit)
                throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            List<Thread> workers = new ArrayList<>();
            synchronized (lock) {
                for (Lane lane : lanes.values()) workers.add(lane.worker);
            }
            for (Thread worker : workers) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) break;
                worker.join(remainingMs);
            }
            return isTerminated();
        }
    }

    public static final SpiderExecutor spiderExecutor = new SpiderExecutor();
    // 字段类型保持 ExecutorService，老插件按旧描述符引用时不炸
    public static final ExecutorService spThreadPool = spiderExecutor;
    private static final ExecutorService httpPrepareThreadPool = Executors.newFixedThreadPool(3);

    /**
     * 蜘蛛调用统一入口：同站互斥 + Python 全局串行。
     *
     * Chaquopy 并发核查结论（pyramid/PythonLoader/PythonSpider/app.py）：
     * - 单解释器（Python 3.10，GIL 在）：多 Java 线程调 PyObject 本身不会崩解释器，
     *   阻塞 IO 时 GIL 释放，理论上可交错；但 app.py 的 gParam 全局表
     *   （SpiderList/SpiderPath/SpiderParam）、sys.modules.pop+load_module、
     *   requests Session 猴子补丁全无锁，两个 py 站并发 init/调用会互相污染，
     *   源脚本自身的模块级状态更无保证。所以 Python 调用（getCSP 的 init 一并）
     *   走全局公平锁串行化——py 站之间不并行，但也不再堵非 py 站（jar/js/node
     *   各站实例独立，js 每实例一个 QuickJSContext），这正是分道的收益所在。
     * - 同站锁兜住不走站道的直调路径（搜索/快速搜索在调用方线程同步执行、
     *   push 详情解析），与站道内调用互斥，防同站实例并发乱入。
     * 锁序恒为 同站锁 -> Python 锁；同线程重入（py 依赖源 init）靠 ReentrantLock 放行。
     * 未覆盖：localProxy 由本地服务器线程直调 PythonSpider，不经这里（见汇报风险）。
     */
    private static final ReentrantLock PYTHON_LOCK = new ReentrantLock(true);
    private static final ConcurrentHashMap<String, ReentrantLock> SITE_LOCKS = new ConcurrentHashMap<>();

    private interface SpiderCall {
        String run(Spider spider) throws Exception;
    }

    /** 与 ApiConfig.isPySite 同口径（该方法包内可见，这里复刻）：.py / csp_DbReader / py_ 前后缀。 */
    private static boolean isPythonSite(SourceBean sourceBean) {
        if (sourceBean == null) return false;
        String api = sourceBean.getApi() == null ? "" : sourceBean.getApi();
        if ("csp_DbReader".equals(api)) return true;
        String lowerApi = api.toLowerCase();
        if (lowerApi.contains(".py")) return true;
        if (sourceBean.getType() != 3 || lowerApi.contains(".js")) return false;
        String key = sourceBean.getKey() == null ? "" : sourceBean.getKey().toLowerCase();
        return key.startsWith("py_") || key.endsWith("_py");
    }

    private static String callSpider(SourceBean sourceBean, SpiderCall call) throws Exception {
        ReentrantLock siteLock = SITE_LOCKS.computeIfAbsent(
                sourceBean.getKey(), k -> new ReentrantLock(true));
        siteLock.lock();
        try {
            boolean python = isPythonSite(sourceBean);
            if (python) PYTHON_LOCK.lock();
            try {
                Spider spider = ApiConfig.get().getCSP(sourceBean);
                return call.run(spider);
            } finally {
                if (python) PYTHON_LOCK.unlock();
            }
        } finally {
            siteLock.unlock();
        }
    }

    /** 分类不是播放：源配置 timeout 常用 15 秒给播放，聚合源进站判型要更久，下限抬到 30。 */
    private static int spiderCategoryTimeoutSeconds(SourceBean bean) {
        return Math.min(45, Math.max(30, bean.getPlayTimeoutSeconds()));
    }
    private final Map<String, Future<?>> sortTasks = new ConcurrentHashMap<>();
    private final Map<String, Future<?>> listTasks = new ConcurrentHashMap<>();

    /** Cancel an in-flight homepage request when the user leaves loading or switches sites. */
    public void cancelSort(String sourceKey) {
        if (TextUtils.isEmpty(sourceKey)) return;
        OkGo.getInstance().cancelTag(sourceKey + "_sort");
        Future<?> task = sortTasks.remove(sourceKey);
        if (task != null) task.cancel(true);
    }

    public void cancelHomeRequests(String sourceKey) {
        cancelSort(sourceKey);
        cancelList(sourceKey);
    }

    /** Category changes must not cancel the homepage that is refreshing behind its snapshot. */
    public void cancelList(String sourceKey) {
        if (TextUtils.isEmpty(sourceKey)) return;
        OkGo.getInstance().cancelTag(sourceKey + "_list");
        Future<?> task = listTasks.remove(sourceKey);
        if (task != null) task.cancel(true);
    }

    //homeContent缓存：扩容 5→12 站并落盘（SiteCacheStore），杀进程重开仍可先上屏。
    //按站并行后读写来自多条站道线程，访问一律 synchronized(sortCache)。
    private static final Map<String, AbsSortXml> sortCache = new LinkedHashMap<String, AbsSortXml>(12, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Entry<String, AbsSortXml> eldest) {
            return size() > 12;
        }
    };

    private static void cacheSort(String sourceKey, AbsSortXml sortXml) {
        if (sortXml == null || sortXml.requestFailed || sortXml.recommendFailed) return;
        attachSortSource(sourceKey, sortXml);
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1 && !hasHomeRecVideos(sortXml)) {
            return;
        }
        if (!shouldBypassSortCache(sourceKey, sourceBean) && !hasActionSort(sortXml)) {
            synchronized (sortCache) {
                sortCache.put(sourceKey, sortXml);
            }
            // 落盘异步写，下次冷启动/切回该站先上屏再静默刷新
            SiteCacheStore.persistSort(sourceKey, sortXml);
        }
    }

    public static void clearSortCache(String sourceKey) {
        synchronized (sortCache) {
            sortCache.remove(sourceKey);
        }
        // 失效口径与缓存一致：落盘文件一并清（长按重载/手动刷新走此路）
        SiteCacheStore.invalidate(sourceKey);
    }

    public static void clearRuntimeCache() {
        synchronized (sortCache) {
            sortCache.clear();
        }
        extendCache.clear();
        // 配置变更全量失效（落盘文件 + MRU 名单）
        SiteCacheStore.invalidateAll();
    }

    private static AbsSortXml attachSortSource(String sourceKey, AbsSortXml sortXml) {
        if (sortXml != null) {
            sortXml.sourceKey = sourceKey;
        }
        return sortXml;
    }

    private void postSortResult(String sourceKey, AbsSortXml sortXml) {
        if (sortXml == null) {
            sortXml = new AbsSortXml();
            // Keep the source-bearing result expected by observers, without
            // disguising a failed request as a successful empty home response.
            sortXml.requestFailed = true;
        }
        sortResult.postValue(attachSortSource(sourceKey, sortXml));
    }

    private static boolean hasActionSort(AbsSortXml sortXml) {
        if (sortXml == null) return false;
        if (hasActionVideo(sortXml.videoList)) return true;
        return sortXml.list != null && hasActionVideo(sortXml.list.videoList);
    }

    private static boolean hasHomeRecVideos(AbsSortXml sortXml) {
        return sortXml != null && sortXml.videoList != null && !sortXml.videoList.isEmpty();
    }

    private static boolean hasActionVideo(List<Movie.Video> videos) {
        if (videos == null) return false;
        for (Movie.Video video : videos) {
            if (video != null && video.action != null) return true;
        }
        return false;
    }

    private static boolean shouldBypassSortCache(String sourceKey, SourceBean sourceBean) {
        return isFirstSource(sourceKey) && isDoubanSource(sourceBean);
    }

    private static boolean isFirstSource(String sourceKey) {
        List<SourceBean> sources = ApiConfig.get().getSourceBeanList();
        return !sources.isEmpty() && sources.get(0) != null && sourceKey.equals(sources.get(0).getKey());
    }

    private static boolean isDoubanSource(SourceBean sourceBean) {
        if (sourceBean == null) return false;
        return containsDouban(sourceBean.getKey())
                || containsDouban(sourceBean.getName())
                || containsDouban(sourceBean.getApi())
                || containsDouban(sourceBean.getExt());
    }

    private static boolean containsDouban(String value) {
        if (TextUtils.isEmpty(value)) return false;
        String lower = value.toLowerCase();
        return lower.contains("douban") || value.contains("\u8c46\u74e3");
    }


    // 前台切站代际：用户每次前台取分类 +1，预热任务以此判断「用户又切站了」并作废。
    private static final AtomicInteger siteSwitchGeneration = new AtomicInteger();
    /** 正在静默刷新的站（去重：同站不叠两份后台 homeContent）。 */
    private static final Set<String> silentSortInFlight = ConcurrentHashMap.newKeySet();
    /** 静默刷新节流：同站 60 秒内只刷一次，快速来回切站不反复打源（HTTP 站也受此约束）。 */
    private static final ConcurrentHashMap<String, Long> lastSilentSortAt = new ConcurrentHashMap<>();

    /** 结果投递闸门：静默刷新只回填缓存（内存+落盘），不投递 UI，页面无感、滚动不跳。 */
    private void deliverSort(boolean silent, String sourceKey, AbsSortXml sortXml) {
        if (!silent) {
            postSortResult(sourceKey, sortXml);
        }
    }

    private static boolean shouldUseCachedSort(AbsSortXml cached) {
        if (cached == null) return false;
        int homeRec = Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC);
        return (homeRec != 1) || (cached.videoList != null && !cached.videoList.isEmpty());
    }

    // homeContent
    public void getSort(final String sourceKey) {
        getSortInternal(sourceKey, false);
    }

    /**
     * 缓存先行：前台命中内存缓存先上屏 + 后台静默刷新；内存未命中异步读落盘缓存，
     * 命中同样先上屏 + 静默刷新，未命中才走 fetchSort 取数。静默刷新（silent=true）
     * 跳过一切缓存投递、只取数回填缓存，UI 完全无感（下次进入该站即新数据）。
     */
    private void getSortInternal(final String sourceKey, final boolean silent) {
        final long startedAt = System.currentTimeMillis();
        LOG.trace("sort", sourceKey, null, "开始", "method=homeContent sourceKey=" + sourceKey + " silent=" + silent);
        if (sourceKey == null) {
            deliverSort(silent, null, null);
            return;
        }
        if (!silent) {
            cancelSort(sourceKey);
        }

        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null) {
            LOG.i("echo--getSort-source-null--" + sourceKey);
            deliverSort(silent, sourceKey, null);
            if (silent) silentSortInFlight.remove(sourceKey);
            return;
        }
        trace("sort", sourceBean, "开始", "type=" + sourceBean.getType() + " api=" + safe(sourceBean.getApi()));
        if (sourceBean.getName().length() <= 3 && sourceBean.getName().endsWith("搜")) {
            deliverSort(silent, sourceKey, null);
            if (silent) silentSortInFlight.remove(sourceKey);
            return;
        }

        if (!silent) {
            // 用户前台切站：记录 MRU（预热名单来源）+ 代际推进（作废在途预热）
            SiteCacheStore.recordMru(sourceKey);
            siteSwitchGeneration.incrementAndGet();
            if (!shouldBypassSortCache(sourceKey, sourceBean)) {
                AbsSortXml cached;
                synchronized (sortCache) {
                    cached = sortCache.get(sourceKey);
                }
                if (shouldUseCachedSort(cached)) {
                    attachSortSource(sourceKey, cached);
                    postSortResult(sourceKey, cached);
                    trace("sort", sourceBean, "缓存上屏", summarizeSort(cached)
                            + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                    refreshSortSilently(sourceKey);
                    schedulePreheat(sourceKey);
                    return;
                }
                // 内存未命中 → 异步读盘（IO 线程，主线程零阻塞）；读盘期间用户切走，
                // 结果带 sourceKey，观察方按 key 过滤，迟到投递不会串站。
                SiteCacheStore.loadSortAsync(sourceKey, diskSort -> {
                    SourceBean current = ApiConfig.get().getSource(sourceKey);
                    if (shouldUseCachedSort(diskSort) && current != null
                            && !shouldBypassSortCache(sourceKey, current)) {
                        synchronized (sortCache) {
                            sortCache.put(sourceKey, diskSort);
                        }
                        attachSortSource(sourceKey, diskSort);
                        postSortResult(sourceKey, diskSort);
                        trace("sort", current, "落盘缓存上屏", summarizeSort(diskSort));
                        refreshSortSilently(sourceKey);
                        schedulePreheat(sourceKey);
                    } else if (current != null) {
                        fetchSort(sourceKey, current, false, startedAt);
                    } else {
                        postSortResult(sourceKey, null);
                    }
                });
                return;
            }
        }
        fetchSort(sourceKey, sourceBean, silent, startedAt);
    }

    /** 后台静默刷新一个站的首页缓存：只回填缓存不投递 UI，同站去重。 */
    private void refreshSortSilently(final String sourceKey) {
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null) return;
        long now = System.currentTimeMillis();
        Long last = lastSilentSortAt.get(sourceKey);
        if (last != null && now - last < 60_000L) return;
        lastSilentSortAt.put(sourceKey, now);
        if (usesSpider(sourceBean) && !silentSortInFlight.add(sourceKey)) return;
        getSortInternal(sourceKey, true);
    }

    /** 首页已上屏后延迟预热常用站：等用户落定再发车，不与当前站首屏抢资源。 */
    private void schedulePreheat(final String currentKey) {
        mainHandler.postDelayed(() -> preheatRecentSites(currentKey), 3_000L);
    }

    /**
     * 常用站预热：对 MRU 最近 3 个站（排除当前站与已在内存缓存的站）后台预拉
     * 首页数据进缓存（含蜘蛛 init），切过去直接缓存上屏。用户再次前台切站
     * （代际变化）即作废未执行的预热，不与前台抢道；后台全局并发上限 2。
     * 缓存上屏后由 schedulePreheat 延迟 3 秒自动触发；无 MRU 记录即空转。
     */
    public void preheatRecentSites(final String excludeKey) {
        final int gen = siteSwitchGeneration.get();
        int count = 0;
        for (String key : SiteCacheStore.getMruKeys()) {
            if (count >= 3) break;
            if (key == null || key.equals(excludeKey)) continue;
            synchronized (sortCache) {
                if (sortCache.containsKey(key)) continue;
            }
            SourceBean bean = ApiConfig.get().getSource(key);
            if (bean == null || shouldBypassSortCache(key, bean)) continue;
            count++;
            final String k = key;
            spiderExecutor.executeBackground(k, () -> {
                if (siteSwitchGeneration.get() != gen) return;
                synchronized (sortCache) {
                    if (sortCache.containsKey(k)) return;
                }
                refreshSortSilently(k);
            }, null);
        }
    }

    /** 真取数（原 getSort 的类型分支体）：silent 时只回填缓存、不投递 UI。 */
    private void fetchSort(final String sourceKey, final SourceBean sourceBean,
                           final boolean silent, final long startedAt) {
        final int type = sourceBean.getType();
        if (usesSpider(sourceBean)) {
            Runnable waitResponse = new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() throws Exception {
                            String json = callSpider(sourceBean, sp -> sp.homeContent(true));
                            trace("sort", sourceBean, "原始返回 homeContent", json);
                            return json;
                        }
                    });
                    String sortJson = null;
                    try {
                        sortJson = future.get(45, TimeUnit.SECONDS);
                    } catch (TimeoutException e) {
                        LOG.i("echo--getSort-timeout--" + sourceBean.getKey());
                        e.printStackTrace();
                        future.cancel(true);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause();
                        LOG.i("echo--getSort-error--" + sourceBean.getKey() + "--" + e.getClass().getSimpleName() + "--" + (cause != null ? cause.getClass().getSimpleName() + ":" + cause.getMessage() : e.getMessage()));
                        e.printStackTrace();
                    } finally {
                        if (Thread.currentThread().isInterrupted()) {
                            // The owner canceled this request; do not publish a stale empty result.
                        } else if (sortJson != null) {
                            final AbsSortXml sortXml = sortJson(sortResult, sortJson);
                            trace("sort", sourceBean, "解析结果", summarizeSort(sortXml) + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            attachSortSource(sourceKey, sortXml);
                            if (sortXml != null && Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1) {
                                AbsXml absXml = json(null, sortJson, sourceBean.getKey());
                                if (absXml != null && absXml.movie != null && absXml.movie.videoList != null && absXml.movie.videoList.size() > 0) {
                                    sortXml.videoList = absXml.movie.videoList;
                                    deliverSort(silent, sourceKey, sortXml);
                                    cacheSort(sourceKey, sortXml);
                                } else {
                                    getHomeRecList(sourceBean, null, silent, new HomeRecCallback() {
                                        @Override
                                        public void done(List<Movie.Video> videos) {
                                            sortXml.recommendFailed = videos == null;
                                            sortXml.videoList = videos;
                                            deliverSort(silent, sourceKey, sortXml);
                                            cacheSort(sourceKey, sortXml);
                                        }
                                    });
                                }
                            } else {
                                deliverSort(silent, sourceKey, sortXml);
                                cacheSort(sourceKey, sortXml);
                            }
                        } else {
                            trace("sort", sourceBean, "结束", "result=null elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            deliverSort(silent, sourceKey, null);
                        }
                        try {
                            executor.shutdownNow();
                        } catch (Throwable th) {
                            th.printStackTrace();
                        }
                        if (silent) silentSortInFlight.remove(sourceKey);
                    }
                }
            };
            if (silent) {
                // 静默刷新走后台道（全局并发上限 2），被 purge 时清在飞标记，下次切站再刷
                spiderExecutor.executeBackground(sourceKey, waitResponse,
                        () -> silentSortInFlight.remove(sourceKey));
            } else {
                spiderExecutor.purgeLowPriority();
                Future<?> task = spiderExecutor.submitForeground(sourceKey, waitResponse);
                sortTasks.put(sourceKey, task);
            }
        } else if (type == 0 || type == 1) {
            OkGo.<String>get(sourceBean.getApi())
                    .tag(sourceBean.getKey() + "_sort")
                    .execute(new AbsCallback<String>() {
                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return response.body().string();
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            AbsSortXml sortXml = null;
                            if (type == 0) {
                                String xml = response.body();
                                trace("sort", sourceBean, "原始返回 homeContent", xml);
                                sortXml = sortXml(sortResult, xml);
                            } else if (type == 1) {
                                String json = response.body();
                                trace("sort", sourceBean, "原始返回 homeContent", json);
                                sortXml = sortJson(sortResult, json);
                            }
                            trace("sort", sourceBean, "解析结果", summarizeSort(sortXml) + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            attachSortSource(sourceKey, sortXml);
                            if (sortXml != null && Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1 && sortXml.list != null && sortXml.list.videoList != null && sortXml.list.videoList.size() > 0) {
                                ArrayList<String> ids = new ArrayList<>();
                                for (Movie.Video vod : sortXml.list.videoList) {
                                    ids.add(vod.id);
                                }
                                final AbsSortXml finalSortXml = sortXml;
                                getHomeRecList(sourceBean, ids, silent, new HomeRecCallback() {
                                    @Override
                                    public void done(List<Movie.Video> videos) {
                                        finalSortXml.recommendFailed = videos == null;
                                        finalSortXml.videoList = videos;
                                        deliverSort(silent, sourceKey, finalSortXml);
                                        cacheSort(sourceKey, finalSortXml);
                                    }
                                });
                            } else {
                                deliverSort(silent, sourceKey, sortXml);
                                cacheSort(sourceKey, sortXml);
                            }
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            trace("sort", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            deliverSort(silent, sourceKey, null);
                        }
                    });
        }else if (type == 4) {
            String extend=sourceBean.getExt();
            extend=getFixUrl(extend);
            if(URLEncoder.encode(extend).length()<1000){
                GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                        .tag(sourceBean.getKey() + "_sort")
                        .params("filter", "true");
                // 当 extend 不为空且非空字符串时添加参数
                if (extend != null && !extend.isEmpty()) {
                    request.params("extend", extend);
                }
                request.execute(new AbsCallback<String>() {
                            @Override
                            public String convertResponse(okhttp3.Response response) throws Throwable {
                                if (response.body() != null) {
                                    return response.body().string();
                                } else {
                                    throw new IllegalStateException("网络请求错误");
                                }
                            }

                            @Override
                            public void onSuccess(Response<String> response) {
                                String sortJson  = response.body();
                                trace("sort", sourceBean, "原始返回 homeContent", sortJson);
                                if (sortJson != null) {
                                    final AbsSortXml sortXml = sortJson(sortResult, sortJson);
                                    trace("sort", sourceBean, "解析结果", summarizeSort(sortXml) + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                                    attachSortSource(sourceKey, sortXml);
                                    if (sortXml != null && Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1) {
                                        AbsXml absXml = json(null, sortJson, sourceBean.getKey());
                                        if (absXml != null && absXml.movie != null && absXml.movie.videoList != null && absXml.movie.videoList.size() > 0) {
                                            sortXml.videoList = absXml.movie.videoList;
                                        }
                                    }
                                    // Type 4 has no separate homeVideoContent endpoint here.
                                    // An empty recommendation list in its home response is valid.
                                    deliverSort(silent, sourceKey, sortXml);
                                    cacheSort(sourceKey, sortXml);
                                } else {
                                    deliverSort(silent, sourceKey, null);
                                }
                            }

                            @Override
                            public void onError(Response<String> response) {
                                super.onError(response);
                                trace("sort", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                                deliverSort(silent, sourceKey, null);
                            }
                        });
            }else {
                try {
                    Map<String, String> params = new HashMap<>();
                    params.put("filter","true");
                    if (extend != null && !extend.isEmpty()) {
                        params.put("extend",extend);
                    }
                    RemoteTVBox.post(sourceBean.getApi(), params, new okhttp3.Callback() {
                        @Override
                        public void onFailure(@NonNull Call call, IOException e) {
                            deliverSort(silent, sourceKey, null);
                        }

                        @Override
                        public void onResponse(@NonNull Call call, @NonNull okhttp3.Response response) throws IOException {
                            assert response.body() != null;
                            String sortJson = response.body().string();
                            final AbsSortXml sortXml = sortJson(sortResult, sortJson);
                            attachSortSource(sourceKey, sortXml);
                            if (sortXml != null && Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1) {
                                AbsXml absXml = json(null, sortJson, sourceBean.getKey());
                                if (absXml != null && absXml.movie != null && absXml.movie.videoList != null && absXml.movie.videoList.size() > 0) {
                                    sortXml.videoList = absXml.movie.videoList;
                                }
                            }
                            deliverSort(silent, sourceKey, sortXml);
                            cacheSort(sourceKey, sortXml);
                        }
                    });
                } catch (Exception ignored) {
                    deliverSort(silent, sourceKey, null);
                }
            }
        } else {
            deliverSort(silent, sourceKey, null);
        }
    }
    // categoryContent
    public void getList(MovieSort.SortData sortData, int page) {
        final long startedAt = System.currentTimeMillis();
        if (sortData == null) {
            LOG.i("echo-getList-sortData-null");
            listResult.postValue(null);
            return;
        }
        SourceBean homeSourceBean = ApiConfig.get().getHomeSourceBean();
        if (homeSourceBean != null) {
            cancelList(homeSourceBean.getKey());
        }
        trace("list", homeSourceBean, "开始", "method=categoryContent id=" + safe(sortData.id) + " page=" + page + " filters=" + sortData.filterSelect);
        int type = homeSourceBean.getType();
        if (usesSpider(homeSourceBean)) {
            spiderExecutor.purgeLowPriority();
            Future<?> task = spiderExecutor.submitForeground(homeSourceBean.getKey(), new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() throws Exception {
                            return callSpider(homeSourceBean,
                                    sp -> sp.categoryContent(sortData.id, page + "", true, sortData.filterSelect));
                        }
                    });
                    String json = null;
                    try {
                        json = future.get(spiderCategoryTimeoutSeconds(homeSourceBean), TimeUnit.SECONDS);
//                        LOG.i("echo-categoryContent:"+json);
                    } catch (TimeoutException e) {
                        LOG.i("echo--getList-timeout--" + homeSourceBean.getKey());
                        e.printStackTrace();
                        future.cancel(true);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause();
                        LOG.i("echo--getList-error--" + homeSourceBean.getKey() + "--" + e.getClass().getSimpleName() + "--" + (cause != null ? cause.getClass().getSimpleName() + ":" + cause.getMessage() : e.getMessage()));
                        e.printStackTrace();
                    } finally {
                        executor.shutdownNow();
                        if (Thread.currentThread().isInterrupted()) {
                            // The homepage request was canceled; do not publish a stale empty result.
                        } else if (json != null) {
                            trace("list", homeSourceBean, "原始返回 categoryContent", json);
                            json(listResult, json,homeSourceBean.getKey());
                            trace("list", homeSourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        } else {
                            listResult.postValue(null);
                        }
                    }
                }
            });
            listTasks.put(homeSourceBean.getKey(), task);
        } else if (type == 0 || type == 1) {
            OkGo.<String>get(homeSourceBean.getApi())
                    .tag(homeSourceBean.getKey() + "_list")
                    .params("ac", type == 0 ? "videolist" : "detail")
                    .params("t", sortData.id)
                    .params("pg", page)
                    .params(sortData.filterSelect)
                    .params("f", (sortData.filterSelect == null || sortData.filterSelect.size() <= 0) ? "" : new JSONObject(sortData.filterSelect).toString())
                    .execute(new AbsCallback<String>() {

                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return response.body().string();
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            if (type == 0) {
                                String xml = response.body();
                                trace("list", homeSourceBean, "原始返回 categoryContent", xml);
                                xml(listResult, xml, homeSourceBean.getKey());
                            } else {
                                String json = response.body();
                                trace("list", homeSourceBean, "原始返回 categoryContent", json);
                                json(listResult, json, homeSourceBean.getKey());
                            }
                            trace("list", homeSourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            trace("list", homeSourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            listResult.postValue(null);
                        }
                    });
        }else if (type == 4) {
            String ext= "";
            String extend=homeSourceBean.getExt();
            extend=getFixUrl(extend);
            if (sortData.filterSelect != null && sortData.filterSelect.size() > 0) {
                try {
                    String selectExt = new JSONObject(sortData.filterSelect).toString();
                    ext = Base64.encodeToString(selectExt.getBytes("UTF-8"), Base64.DEFAULT |  Base64.NO_WRAP);
                } catch (UnsupportedEncodingException e) {
                    e.printStackTrace();
                }
            }else {
                ext = Base64.encodeToString("{}".getBytes(), Base64.DEFAULT |  Base64.NO_WRAP);
            }

            GetRequest<String> request = OkGo.<String>get(homeSourceBean.getApi())
                    .tag(homeSourceBean.getKey() + "_list")
                    .params("ac", "detail")
                    .params("filter", "true")
                    .params("t", sortData.id)
                    .params("pg", page)
                    .params("ext", ext);
            // 当 extend 不为空且非空字符串时添加参数
            if (extend != null && !extend.isEmpty()) {
                request.params("extend", extend);
            }
            request.execute(new AbsCallback<String>() {
                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            try {
                                if (response.body() != null) {
                                    return response.body().string();
                                } else {
                                    throw new IllegalStateException("网络请求错误，response body 为 null");
                                }
                            } catch (Exception e) {
                                LOG.i("echo-list: convertResponse error"+ e.getMessage());
                                throw e;  // 重新抛出异常
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            String json = response.body();
                            trace("list", homeSourceBean, "原始返回 categoryContent", json);
                            json(listResult, json, homeSourceBean.getKey());
                            trace("list", homeSourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            trace("list", homeSourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            listResult.postValue(null);
                        }
                    });

        } else {
            listResult.postValue(null);
        }
    }

    /** Loads a folder/category for a specific source (used by inline search folders). */
    public void getList(String sourceKey, String id) {
        getList(sourceKey, id, 1, null);
    }

    /** Loads a category page of one source with extend filters (vod_content category links). */
    public void getList(String sourceKey, String id, int page, Map<String, String> filters) {
        getList(sourceKey, id, page, filters, false);
    }

    /** 后台补封面专用：排在用户请求后面，用户请求进队时还没开始的会被清掉。 */
    public void getListLowPriority(String sourceKey, String id) {
        getList(sourceKey, id, 1, null, true);
    }

    private void getList(String sourceKey, String id, int page, Map<String, String> filters, boolean lowPriority) {
        final long startedAt = System.currentTimeMillis();
        final SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null || TextUtils.isEmpty(id)) {
            listResult.postValue(null);
            return;
        }
        final int pg = Math.max(page, 1);
        final HashMap<String, String> extendParams = filters == null ? new HashMap<>() : new HashMap<>(filters);
        final int type = sourceBean.getType();
        trace("list", sourceBean, "开始", "method=categoryContent id=" + id + " page=" + pg + " filters=" + extendParams);
        if (usesSpider(sourceBean)) {
            Runnable task = new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() throws Exception {
                            return callSpider(sourceBean,
                                    sp -> sp.categoryContent(id, String.valueOf(pg), true, extendParams));
                        }
                    });
                    String json = null;
                    try {
                        json = future.get(lowPriority ? 12 : spiderCategoryTimeoutSeconds(sourceBean), TimeUnit.SECONDS);
                    } catch (Throwable ignored) {
                        future.cancel(true);
                    } finally {
                        executor.shutdown();
                        if (json != null) {
                            trace("list", sourceBean, "原始返回 categoryContent", json);
                            json(listResult, json, sourceBean.getKey());
                            trace("list", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        } else {
                            listResult.postValue(null);
                        }
                    }
                }
            };
            if (lowPriority) {
                spiderExecutor.executeBackground(sourceBean.getKey(), task, () -> {
                    AbsXml purged = new AbsXml();
                    purged.msg = "purged-low-priority";
                    listResult.postValue(purged);
                });
            } else {
                spiderExecutor.purgeLowPriority();
                spiderExecutor.executeForeground(sourceBean.getKey(), task);
            }
        } else if (type == 0 || type == 1) {
            GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                    .tag(sourceBean.getKey() + "_folder")
                    .params("ac", type == 0 ? "videolist" : "detail")
                    .params("t", id)
                    .params("pg", pg)
                    .params(extendParams);
            if (!extendParams.isEmpty()) {
                request.params("f", new JSONObject(extendParams).toString());
            }
            request.execute(new AbsCallback<String>() {
                @Override
                public String convertResponse(okhttp3.Response response) throws Throwable {
                    if (response.body() != null) return response.body().string();
                    throw new IllegalStateException("网络请求错误");
                }

                @Override
                public void onSuccess(Response<String> response) {
                    trace("list", sourceBean, "原始返回 categoryContent", response.body());
                    if (type == 0) xml(listResult, response.body(), sourceBean.getKey());
                    else json(listResult, response.body(), sourceBean.getKey());
                    trace("list", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                }

                @Override
                public void onError(Response<String> response) {
                    super.onError(response);
                    trace("list", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                    listResult.postValue(null);
                }
            });
        } else if (type == 4) {
            String extend = getFixUrl(sourceBean.getExt());
            String ext;
            try {
                ext = Base64.encodeToString(
                        new JSONObject(extendParams).toString().getBytes("UTF-8"),
                        Base64.DEFAULT | Base64.NO_WRAP);
            } catch (UnsupportedEncodingException e) {
                ext = Base64.encodeToString("{}".getBytes(), Base64.DEFAULT | Base64.NO_WRAP);
            }
            GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                    .tag(sourceBean.getKey() + "_folder")
                    .params("ac", "detail")
                    .params("filter", "true")
                    .params("t", id)
                    .params("pg", pg)
                    .params("ext", ext);
            if (!TextUtils.isEmpty(extend)) request.params("extend", extend);
            request.execute(new AbsCallback<String>() {
                @Override
                public String convertResponse(okhttp3.Response response) throws Throwable {
                    if (response.body() != null) return response.body().string();
                    throw new IllegalStateException("网络请求错误");
                }

                @Override
                public void onSuccess(Response<String> response) {
                    trace("list", sourceBean, "原始返回 categoryContent", response.body());
                    json(listResult, response.body(), sourceBean.getKey());
                    trace("list", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                }

                @Override
                public void onError(Response<String> response) {
                    super.onError(response);
                    trace("list", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                    listResult.postValue(null);
                }
            });
        } else {
            listResult.postValue(null);
        }
    }

    interface HomeRecCallback {
        void done(List<Movie.Video> videos);
    }
//    homeVideoContent
    void getHomeRecList(SourceBean sourceBean, ArrayList<String> ids, boolean background, HomeRecCallback callback) {
        int type = sourceBean.getType();
        if (usesSpider(sourceBean)) {
            Runnable waitResponse = new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() throws Exception {
                            String json = callSpider(sourceBean, sp -> sp.homeVideoContent());
                            trace("home-rec", sourceBean, "原始返回 homeVideoContent", json);
                            return json;
                        }
                    });
                    String sortJson = null;
                    try {
                        sortJson = future.get(20, TimeUnit.SECONDS);
                    } catch (TimeoutException e) {
                        e.printStackTrace();
                        future.cancel(true);
                    } catch (InterruptedException | ExecutionException e) {
                        e.printStackTrace();
                    } finally {
                        if (sortJson != null) {
                            AbsXml absXml = json(null, sortJson, sourceBean.getKey());
                            trace("home-rec", sourceBean, "解析结果", summarizeXml(absXml));
                            if (absXml != null && absXml.movie != null && absXml.movie.videoList != null) {
                                callback.done(absXml.movie.videoList);
                            } else {
                                callback.done(null);
                            }
                        } else {
                            callback.done(null);
                        }
                        try {
                            executor.shutdown();
                        } catch (Throwable th) {
                            th.printStackTrace();
                        }
                    }
                }
            };
            if (background) {
                spiderExecutor.executeBackground(sourceBean.getKey(), waitResponse,
                        () -> callback.done(null));
            } else {
                spiderExecutor.executeForeground(sourceBean.getKey(), waitResponse);
            }
        } else if (type == 0 || type == 1) {
            OkGo.<String>get(sourceBean.getApi())
                    .tag("detail")
                    .params("ac", sourceBean.getType() == 0 ? "videolist" : "detail")
                    .params("ids", TextUtils.join(",", ids))
                    .execute(new AbsCallback<String>() {

                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return response.body().string();
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            AbsXml absXml;
                            if (sourceBean.getType() == 0) {
                                String xml = response.body();
                                trace("home-rec", sourceBean, "原始返回 homeVideoContent", xml);
                                absXml = xml(null, xml, sourceBean.getKey());
                            } else {
                                String json = response.body();
                                trace("home-rec", sourceBean, "原始返回 homeVideoContent", json);
                                absXml = json(null, json, sourceBean.getKey());
                            }
                            trace("home-rec", sourceBean, "解析结果", summarizeXml(absXml));
                            if (absXml != null && absXml.movie != null && absXml.movie.videoList != null) {
                                callback.done(absXml.movie.videoList);
                            } else {
                                callback.done(null);
                            }
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            callback.done(null);
                        }
                    });
        } else {
            callback.done(null);
        }
    }
    // detailContent
    public void getDetail(String sourceKey, String urlid) {
        getDetail(sourceKey, urlid, false);
    }

    public void getDetail(String sourceKey, String urlid, boolean fallback) {
        final long startedAt = System.currentTimeMillis();
        LOG.trace("detail", sourceKey, null, "开始", "method=detailContent id=" + safe(urlid) + " fallback=" + fallback);
        if (TextUtils.isEmpty(urlid)) {
            postDetailError(sourceKey, "推送或详情地址为空");
            return;
        }
        if (urlid.startsWith("push://")) {
            try {
                urlid = decodePushUrl(urlid);
            } catch (Exception e) {
                postDetailError(sourceKey, "推送地址编码无效");
                return;
            }
            SourceBean requested = ApiConfig.get().getSource(sourceKey);
            if (isCastPushUrl(urlid)) sourceKey = PUSH_FALLBACK;
            else if (!PUSH_FALLBACK.equals(sourceKey) && (requested == null || !requested.isPush())) {
                sourceKey = ApiConfig.get().getPushSourceBean().getKey();
            }
        } else if (PUSH_AGENT.equals(sourceKey) && isCastPushUrl(urlid)) {
            sourceKey = PUSH_FALLBACK;
        }
        String id = urlid;

        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null || TextUtils.isEmpty(id)) {
            postDetailError(sourceKey, sourceBean == null ? "推送站点已失效，请检查接口配置后重试" : "推送地址为空");
            return;
        }
        if (isPushFallback(sourceKey, sourceBean)) {
            trace("detail", sourceBean, "结束", "push-fallback elapsedMs=" + (System.currentTimeMillis() - startedAt));
            AbsXml data = createPushDetail(urlid, PUSH_FALLBACK);
            data.sourceKey = sourceKey;
            detailResult.postValue(data);
            return;
        }
        trace("detail", sourceBean, "开始", "type=" + sourceBean.getType() + " id=" + safe(id));
        int type = sourceBean.getType();
        if (usesSpider(sourceBean)) {
            spiderExecutor.executeForeground(sourceBean.getKey(), new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() {
                            List<String> ids = new ArrayList<>();
                            ids.add(id);
                            try {
                                trace("detail", sourceBean, "请求 detailContent", "ids=" + id);
                                return callSpider(sourceBean, sp -> sp.detailContent(ids));
                            } catch (Exception e) {
                                LOG.i("echo--getDetail--error: " + e.getMessage());
                                return "";
                            }
                        }
                    });

                    String json = null;
                    try {
                        // 移动端详情等待 30 秒，预留自动回退和回传时间。
                        int timeoutSeconds = fallback ? 6 : (!resolvePushDetails && sourceBean.isPush() ? 25 : 30);
                        json = future.get(timeoutSeconds, TimeUnit.SECONDS);
                        trace("detail", sourceBean, "原始返回 detailContent", json);
                    } catch (TimeoutException e) {
                        LOG.i("echo--getDetail--timeout");
                        future.cancel(true);
                    } catch (Exception e) {
                        LOG.i("echo--getDetail--error: " + e.getMessage());
                    } finally {
                        postDetailResponse(json, sourceBean, id, false);
                        executor.shutdown();
                    }
                }
            });
        } else if (type == 0 || type == 1|| type == 4) {
            String extend=sourceBean.getExt();
            extend=fallback ? getFixUrl(extend, 6) : getFixUrl(extend);

            GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                    .tag("detail")
                    .params("ac", type == 0 ? "videolist" : "detail")
                    .params("ids", id);
            // 当 extend 不为空且非空字符串时添加参数
            if (extend != null && !extend.isEmpty()) {
                request.params("extend", extend);
            }
            request.execute(new AbsCallback<String>() {

                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return response.body().string();
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            if (type == 0) {
                                String xml = response.body();
                                trace("detail", sourceBean, "原始返回 detailContent", xml);
                                postDetailResponse(xml, sourceBean, id, true);
                            } else {
                                String json = response.body();
                                trace("detail", sourceBean, "原始返回 detailContent", json);
                                postDetailResponse(json, sourceBean, id, false);
                            }
                            trace("detail", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            trace("detail", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            postDetailResponse("", sourceBean, id, false);
                        }
                    });
        } else {
            AbsXml data = new AbsXml();
            data.sourceKey = sourceKey;
            detailResult.postValue(data);
        }
    }

    private void postDetailError(String sourceKey, String message) {
        AbsXml data = new AbsXml();
        data.sourceKey = sourceKey;
        data.msg = message;
        detailResult.postValue(data);
    }

    private void postDetailResponse(String text, SourceBean source, String id, boolean xmlFormat) {
        if (!xmlFormat && notifyDetailResponse(source.getKey(), text)) return;
        AbsXml data = xmlFormat ? xml(null, text, source.getKey()) : json(null, text, source.getKey());
        if (!hasPlayableDetail(data) && source.isPush() && containsHttpPushUrl(id)) {
            data = createPushDetail(id, PUSH_FALLBACK);
            // 用外层 key 过滤过期回包，实际播放源由 Video.sourceKey 携带。
            data.sourceKey = source.getKey();
        }
        if (data == null) {
            data = new AbsXml();
            data.sourceKey = source.getKey();
        }
        if (source.isPush() && data.movie != null && data.movie.videoList != null && !data.movie.videoList.isEmpty()) {
            data.movie.videoList.get(0).id = id;
        }
        AbsXml resolved = data;
        spThreadPool.execute(() -> checkThunder(resolvePushDetails ? checkPush(resolved) : resolved, 0));
    }

    private String decodePushUrl(String value) throws Exception {
        String payload = value.substring(7);
        if (payload.startsWith("b64:")) {
            String encoded = payload.substring(4).replace('-', '+').replace('_', '/');
            return new String(Base64.decode(encoded, Base64.DEFAULT | Base64.NO_WRAP), "UTF-8");
        }
        // 未转义的 URL 中 '+' 和 '%2F' 都可能参与签名，不应再按表单解码。
        if (payload.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*")) return payload;
        return URLDecoder.decode(payload, "UTF-8");
    }

    private boolean isDirectPushVideo(String url) {
        return isHttpPushUrl(url) && DefaultConfig.isVideoFormat(url);
    }

    private boolean isHttpPushUrl(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
    }

    private boolean containsHttpPushUrl(String text) {
        return text != null && java.util.regex.Pattern.compile("(?i)https?://[^\\s<>\"，。；！]+")
                .matcher(text).find();
    }

    private boolean hasPlayableDetail(AbsXml data) {
        if (data == null || data.movie == null || data.movie.videoList == null || data.movie.videoList.isEmpty()) return false;
        Movie.Video video = data.movie.videoList.get(0);
        if (video == null || video.urlBean == null || video.urlBean.infoList == null) return false;
        for (Movie.Video.UrlBean.UrlInfo route : video.urlBean.infoList) {
            if (route == null || route.beanList == null) continue;
            for (Movie.Video.UrlBean.UrlInfo.InfoBean episode : route.beanList) {
                if (episode != null && !TextUtils.isEmpty(episode.url)) return true;
            }
        }
        return false;
    }

    public void action(String sourceKey, String action) {
        LOG.trace("action", sourceKey, null, "开始", "action=" + safe(action));
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null || action == null) {
            actionResult.postValue(null);
            return;
        }
        if (usesSpider(sourceBean)) {
            spiderExecutor.executeForeground(sourceBean.getKey(), new Runnable() {
                @Override
                public void run() {
                    try {
                        String json = callSpider(sourceBean, sp -> sp.action(action));
                        trace("action", sourceBean, "原始返回 action", json);
                        actionResult.postValue(TextUtils.isEmpty(json) ? null : new JSONObject(json));
                    } catch (Throwable th) {
                        trace("action", sourceBean, "异常", th.getClass().getSimpleName() + ":" + safe(th.getMessage()));
                        th.printStackTrace();
                        actionResult.postValue(null);
                    }
                }
            });
        } else {
            actionResult.postValue(null);
        }
    }

    // searchContent
    public void getSearch(String sourceKey, String wd) {
        getSearch(sourceKey, wd, "");
    }

    public void getSearch(String sourceKey, String wd, String searchToken) {
        getSearch(sourceKey, wd, searchToken, searchResult, "search");
    }

    public void getDetailFallbackSearch(String sourceKey, String wd, String searchToken) {
        getSearch(sourceKey, wd, searchToken, detailFallbackSearchResult, "detail_fallback_search");
    }

    private void getSearch(String sourceKey, String wd, String searchToken, MutableLiveData<AbsXml> result, String requestTag) {
        final long startedAt = System.currentTimeMillis();
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null) {
            postEmptySearchResult(result, sourceKey, searchToken);
            return;
        }
        int type = sourceBean.getType();
        trace("search", sourceBean, "开始", "method=searchContent wd=" + safe(wd) + " quick=false requestTag=" + requestTag);
        if (usesSpider(sourceBean)) {
            try {
                String search = callSpider(sourceBean, sp -> sp.searchContent(wd, false));
                trace("search", sourceBean, "原始返回 searchContent", search);
                if(!TextUtils.isEmpty(search)){
                    json(result, search, sourceBean.getKey(), searchToken);
                } else {
                    json(result, "", sourceBean.getKey(), searchToken);
                }
            } catch (Throwable th) {
                th.printStackTrace();
                json(result, "", sourceBean.getKey(), searchToken);
            }
        } else if (type == 0 || type == 1) {
            OkGo.<String>get(sourceBean.getApi())
                    .params("wd", wd)
                    .params(type == 1 ? "ac" : null, type == 1 ? "detail" : null)
                    .tag(requestTag)
                    .execute(new AbsCallback<String>() {
                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return response.body().string();
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            if (type == 0) {
                                String xml = response.body();
                                trace("search", sourceBean, "原始返回 searchContent", xml);
                                xml(result, xml, sourceBean.getKey(), searchToken);
                            } else {
                                String json = response.body();
                                trace("search", sourceBean, "原始返回 searchContent", json);
                                json(result, json, sourceBean.getKey(), searchToken);
                            }
                            trace("search", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            trace("search", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            postEmptySearchResult(result, sourceBean.getKey(), searchToken);
                        }
                    });
        }else if (type == 4) {
            final String searchWd = wd;
            httpPrepareThreadPool.execute(new Runnable() {
                @Override
                public void run() {
            String extend=sourceBean.getExt();
            extend=getFixUrlDirect(extend);
            GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                    .tag(requestTag)
                    .params("wd", searchWd)
                    .params("ac" ,"detail")
                    .params("quick" ,"false");
            // 当 extend 不为空且非空字符串时添加参数
            if (extend != null && !extend.isEmpty()) {
                request.params("extend", extend);
            }
            request.execute(new AbsCallback<String>() {
                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        if (response.body() != null) {
                            return response.body().string();
                        } else {
                            LOG.i("echo-t4 search-网络请求错误");
                            throw new IllegalStateException("网络请求错误");
                        }
                    }

                    @Override
                    public void onSuccess(Response<String> response) {
                            String json = response.body();
                            trace("search", sourceBean, "原始返回 searchContent", json);
                            json(result, json, sourceBean.getKey(), searchToken);
                            trace("search", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                    }

                    @Override
                    public void onError(Response<String> response) {
                        LOG.i("echo-t4 search-onError");
                        trace("search", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        super.onError(response);
                        postEmptySearchResult(result, sourceBean.getKey(), searchToken);
                    }
                });
                }
            });
        } else {
            postEmptySearchResult(result, sourceBean.getKey(), searchToken);
        }
    }
    // searchContent
    public void getQuickSearch(String sourceKey, String wd) {
        getQuickSearch(sourceKey, wd, "");
    }

    public void getQuickSearch(String sourceKey, String wd, String searchToken) {
        final long startedAt = System.currentTimeMillis();
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null) {
            postEmptySearchResult(quickSearchResult, sourceKey, searchToken);
            return;
        }
        int type = sourceBean.getType();
        trace("quick-search", sourceBean, "开始", "method=searchContent wd=" + safe(wd) + " quick=true");
        if (usesSpider(sourceBean)) {
            try {
                String search = callSpider(sourceBean, sp -> sp.searchContent(wd, true));
                trace("quick-search", sourceBean, "原始返回 searchContent", search);
                json(quickSearchResult, search, sourceBean.getKey(), searchToken);
            } catch (Throwable th) {
                th.printStackTrace();
                postEmptySearchResult(quickSearchResult, sourceBean.getKey(), searchToken);
            }
        } else if (type == 0 || type == 1) {
            OkGo.<String>get(sourceBean.getApi())
                    .params("wd", wd)
                    .params(type == 1 ? "ac" : null, type == 1 ? "detail" : null)
                    .tag("quick_search")
                    .execute(new AbsCallback<String>() {
                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return response.body().string();
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            if (type == 0) {
                                String xml = response.body();
                                trace("quick-search", sourceBean, "原始返回 searchContent", xml);
                                xml(quickSearchResult, xml, sourceBean.getKey(), searchToken);
                            } else {
                                String json = response.body();
                                trace("quick-search", sourceBean, "原始返回 searchContent", json);
                                json(quickSearchResult, json, sourceBean.getKey(), searchToken);
                            }
                            trace("quick-search", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            trace("quick-search", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            postEmptySearchResult(quickSearchResult, sourceBean.getKey(), searchToken);
                        }
                    });
        }else if (type == 4) {
            final String searchWd = wd;
            httpPrepareThreadPool.execute(new Runnable() {
                @Override
                public void run() {
            String extend=sourceBean.getExt();
            extend=getFixUrlDirect(extend);

            GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                    .tag("search")
                    .params("wd", searchWd)
                    .params("ac" ,"detail")
                    .params("quick" ,"true");
            // 当 extend 不为空且非空字符串时添加参数
            if (extend != null && !extend.isEmpty()) {
                request.params("extend", extend);
            }
            request.execute(new AbsCallback<String>() {
                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        if (response.body() != null) {
                            return response.body().string();
                        } else {
                            throw new IllegalStateException("网络请求错误");
                        }
                    }

                    @Override
                    public void onSuccess(Response<String> response) {
                        String json = response.body();
                        trace("quick-search", sourceBean, "原始返回 searchContent", json);
                        json(quickSearchResult, json, sourceBean.getKey(), searchToken);
                        trace("quick-search", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                    }

                    @Override
                    public void onError(Response<String> response) {
                        super.onError(response);
                        trace("quick-search", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        postEmptySearchResult(quickSearchResult, sourceBean.getKey(), searchToken);
                    }
                });
                }
            });
        } else {
            postEmptySearchResult(quickSearchResult, sourceBean.getKey(), searchToken);
        }
    }
    // playerContent
    public void getPlay(String sourceKey, String playFlag, String progressKey, String url, String subtitleKey) {
        final long startedAt = System.currentTimeMillis();
        final int requestSeq = playRequestSeq.incrementAndGet();
        if (!resolvePushDetails && url != null && url.startsWith("push://")) {
            try {
                JSONObject redirect = new JSONObject();
                redirect.put("url", url);
                redirect.put("parse", 0);
                redirect.put("flag", playFlag);
                postPlayResult(requestSeq, redirect);
            } catch (JSONException e) {
                postPlayResult(requestSeq, null);
            }
            return;
        }
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        LOG.trace("play", sourceKey, null, "开始", "method=playerContent flag=" + safe(playFlag) + " url=" + safe(url) + " seq=" + requestSeq);
        boolean pushFallback = isPushFallback(sourceKey, sourceBean);
        PushUrl pushUrl = pushFallback ? parsePushUrl(url) : createPushUrl(url);
        String requestUrl = pushUrl.url;
        if (pushFallback) {
            trace("play", sourceBean, "结束", "push-fallback elapsedMs=" + (System.currentTimeMillis() - startedAt));
            postPlayResult(requestSeq, createPushPlayResult(url, pushUrl, progressKey, subtitleKey, playFlag));
            return;
        }
        if (sourceBean == null) {
            postPlayResult(requestSeq, null);
            return;
        }
        JSONObject pushFallbackResult = sourceBean.isPush() && isDirectPushVideo(requestUrl)
                ? createDirectPlayResult(url, pushUrl, progressKey, subtitleKey, playFlag) : null;
        int type = sourceBean.getType();
        if (usesSpider(sourceBean)) {
            spiderExecutor.executeForeground(sourceBean.getKey(), new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() throws Exception {
                            if (TextUtils.isEmpty(requestUrl)) return "";
                            try {
                                trace("play", sourceBean, "请求 playerContent", "flag=" + playFlag + " url=" + requestUrl);
                                return callSpider(sourceBean, sp -> sp.playerContent(
                                        playFlag, requestUrl, ApiConfig.get().getVipParseFlags()));
                            } catch (Exception e) {
                                LOG.i("echo--getPlay--error: " + e.getMessage());
                                return "";
                            }
                        }
                    });

                    try {
                        String json = future.get(sourceBean.getPlayTimeoutSeconds(), TimeUnit.SECONDS);
                        trace("play", sourceBean, "原始返回 playerContent", json);
                        // 处理返回的 JSON
                        if (!TextUtils.isEmpty(json)) {
                            JSONObject result = normalizePlayerResult(new JSONObject(json));
                            result.put("key", url);
                            mergePushHeaders(result, pushUrl);
                            result.put("proKey", progressKey);
                            result.put("subtKey", subtitleKey);
                            if (!result.has("flag"))
                                result.put("flag", playFlag);
                            if (TextUtils.isEmpty(result.optString("url", "")) && shouldDirectPlay(sourceBean, requestUrl)) {
                                postPlayResult(requestSeq, createDirectPlayResult(url, pushUrl, progressKey, subtitleKey, playFlag));
                            } else {
                                postPlayResult(requestSeq, result);
                            }
                            trace("play", sourceBean, "解析结果", "json=" + result.toString() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        } else {
                            postPlayResult(requestSeq, pushFallbackResult);
                        }
                    } catch (TimeoutException e) {
                        // 如果超时了，处理超时逻辑
                        LOG.i("echo--getPlay--timeout");
                        future.cancel(true);
                        postPlayResult(requestSeq, pushFallbackResult);
                    } catch (Exception e) {
                        // 捕获其他异常
                        LOG.i("echo--getPlay--error: " + e.getMessage());
                            trace("play", sourceBean, "异常", e.getClass().getSimpleName() + ":" + safe(e.getMessage()) + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        postPlayResult(requestSeq, pushFallbackResult);
                    } finally {
                        executor.shutdown();
                    }
                }
            });
        } else if (type == 0 || type == 1) {
            JSONObject result = new JSONObject();
            try {
                result.put("key", url);
                String playUrl = sourceBean.getPlayerUrl().trim();
                if (DefaultConfig.isVideoFormat(requestUrl) && playUrl.isEmpty()) {
                    result.put("parse", 0);
                    result.put("url", requestUrl);
                } else {
                    result.put("parse", 1);
                    result.put("url", requestUrl);
                }
                mergePushHeaders(result, pushUrl);
                result.put("proKey", progressKey);
                result.put("subtKey", subtitleKey);
                result.put("playUrl", playUrl);
                result.put("flag", playFlag);
                postPlayResult(requestSeq, result);
            } catch (Throwable th) {
                th.printStackTrace();
                postPlayResult(requestSeq, pushFallbackResult);
            }
        } else if (type == 4) {
            String extend=sourceBean.getExt();
            extend=getFixUrl(extend);

            GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                    .tag("play")
                    .params("play", requestUrl)
                    .params("flag" ,playFlag);
            // 当 extend 不为空且非空字符串时添加参数
            if (extend != null && !extend.isEmpty()) {
                request.params("extend", extend);
            }
            request.execute(new AbsCallback<String>() {
                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        if (response.body() != null) {
                            return response.body().string();
                        } else {
                            throw new IllegalStateException("网络请求错误");
                        }
                    }

                    @Override
                    public void onSuccess(Response<String> response) {
                        String json = response.body();
                        trace("play", sourceBean, "原始返回 playerContent", json);
                        try {
                            JSONObject result = normalizePlayerResult(new JSONObject(json));
                            result.put("key", url);
                            mergePushHeaders(result, pushUrl);
                            result.put("proKey", progressKey);
                            result.put("subtKey", subtitleKey);
                            if (!result.has("flag"))
                                result.put("flag", playFlag);
                            postPlayResult(requestSeq, result);
                            trace("play", sourceBean, "解析结果", result.toString() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        } catch (Throwable th) {
                            th.printStackTrace();
                            postPlayResult(requestSeq, pushFallbackResult);
                        }
                    }

                    @Override
                    public void onError(Response<String> response) {
                        super.onError(response);
                        trace("play", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        postPlayResult(requestSeq, pushFallbackResult);
                    }
                });
        }else {
            postPlayResult(requestSeq, pushFallbackResult);
        }
    }

    public void cancelPlayRequest() {
        playRequestSeq.incrementAndGet();
    }

    private boolean shouldDirectPlay(SourceBean sourceBean, String requestUrl) {
        return sourceBean != null
                && !TextUtils.isEmpty(requestUrl)
                && (requestUrl.startsWith("http://") || requestUrl.startsWith("https://"));
    }

    private JSONObject createDirectPlayResult(String rawUrl, PushUrl pushUrl, String progressKey, String subtitleKey, String playFlag) {
        try {
            JSONObject result = new JSONObject();
            result.put("key", rawUrl);
            result.put("proKey", progressKey);
            result.put("subtKey", subtitleKey);
            result.put("flag", playFlag);
            result.put("parse", 0);
            result.put("jx", 0);
            result.put("url", pushUrl.url);
            mergePushHeaders(result, pushUrl);
            LOG.i("echo--getPlay--direct:" + pushUrl.url);
            return result;
        } catch (Throwable th) {
            th.printStackTrace();
            return null;
        }
    }

    private JSONObject normalizePlayerResult(JSONObject result) {
        if (result == null) return null;
        try {
            String playUrl = result.optString("playUrl", "");
            String url = result.optString("url", "");
            if (TextUtils.isEmpty(url)) return result;
            if (url.startsWith("[") && url.endsWith("]")) {
                JSONArray array = new JSONArray(url);
                for (int i = 0; i < array.length(); i++) {
                    Object item = array.get(i);
                    if (item instanceof String) {
                        String str = (String) item;
                        if (str.startsWith("proxy://")) {
                            str = DefaultConfig.checkReplaceProxy(str);
                            array.put(i, str);
                        } else if (str.startsWith("video://")) {
                            str = str.substring(8);
                            array.put(i, str);
                        }
                    }
                }
                result.put("url", array.toString());
                result.put("parse", 0);
                return result;
            }
            if (url.startsWith("video://")) {
                url = url.substring(8);
                result.put("url", url);
                result.put("parse", 1);
            } else if (url.startsWith("proxy://")) {
                url = DefaultConfig.checkReplaceProxy(url);
                result.put("url", url);
                result.put("parse", 0);
            } else if (playUrl.length() == 0
                    && DefaultConfig.isVideoFormat(url)
                    && !result.has("parse")
                    && !result.has("jx")) {
                result.put("parse", 0);
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
        return result;
    }

    /** Node 的 type 是服务端爬虫类型，所有 /spider/ 源都通过 NodeSpider 的 POST 协议调用。 */
    private static boolean usesSpider(SourceBean sourceBean) {
        return sourceBean != null && (sourceBean.getType() == 3 || ApiConfig.isNodeJsSource(sourceBean));
    }

    private boolean isPushFallback(String sourceKey, SourceBean sourceBean) {
        return PUSH_FALLBACK.equals(sourceKey) || (sourceBean != null && PUSH_AGENT.equals(sourceBean.getKey()) && sourceBean.getType() == -1);
    }

    private boolean isCastPushUrl(String url) {
        return !TextUtils.isEmpty(url) && url.contains(PUSH_HEADERS_MARKER);
    }

    private AbsXml createPushDetail(String url, String sourceKey) {
        AbsXml data = new AbsXml();
        data.sourceKey = sourceKey;
        Movie movie = new Movie();
        movie.videoList = new ArrayList<>();
        Movie.Video video = new Movie.Video();
        video.id = url;
        video.name = "推送播放";
        video.type = "推送";
        video.sourceKey = sourceKey;
        video.urlBean = new Movie.Video.UrlBean();
        video.urlBean.infoList = new ArrayList<>();
        Movie.Video.UrlBean.UrlInfo urlInfo = new Movie.Video.UrlBean.UrlInfo();
        urlInfo.flag = PUSH_DIRECT_FLAG;
        urlInfo.beanList = new ArrayList<>();
        for (String line : url.split("\\r?\\n")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            String name = "播放 " + (urlInfo.beanList.size() + 1);
            String address = line;
            int separator = line.indexOf('$');
            // URL 本身可以包含 '$'；只有标题位于协议之前时才作为分隔符。
            if (separator > 0 && !line.matches("(?i)^[a-z][a-z0-9+.-]*://.*")
                    && line.substring(separator + 1).trim().matches("(?i)^[a-z][a-z0-9+.-]*://.*")) {
                name = line.substring(0, separator).trim();
                address = line.substring(separator + 1).trim();
            }
            // 普通分享文本的文案可出现在 URL 前后；只裁掉空白/标点，保留签名的 +、%、$ 和头标记。
            java.util.regex.Matcher link = java.util.regex.Pattern.compile("(?i)https?://[^\\s<>\"，。；！]+")
                    .matcher(address);
            if (link.find()) {
                address = link.group();
            } else if (!address.matches("(?i)^(rtsp|rtmp|file|content)://.*")) {
                continue;
            }
            urlInfo.beanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean(name, address));
        }
        if (urlInfo.beanList.isEmpty()) {
            data.msg = "未识别可播放地址，请检查链接或分享内容";
            data.movie = movie;
            return data;
        }
        StringBuilder urls = new StringBuilder();
        for (Movie.Video.UrlBean.UrlInfo.InfoBean item : urlInfo.beanList) {
            if (urls.length() > 0) urls.append('#');
            urls.append(item.name).append('$').append(item.url);
        }
        urlInfo.urls = urls.toString();
        if (!urlInfo.beanList.get(0).name.startsWith("播放 ")) video.name = urlInfo.beanList.get(0).name;
        Movie.Video.UrlBean.UrlInfo sniffInfo = new Movie.Video.UrlBean.UrlInfo();
        sniffInfo.flag = PUSH_SNIFF_FLAG;
        sniffInfo.urls = urlInfo.urls;
        sniffInfo.beanList = new ArrayList<>();
        for (Movie.Video.UrlBean.UrlInfo.InfoBean item : urlInfo.beanList) {
            sniffInfo.beanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean(item.name, item.url));
        }
        // 默认依地址选路；两条线路保留同一原始地址，用户可随时手动切换。
        if (shouldSniffPushUrl(urlInfo.beanList.get(0).url)) {
            video.urlBean.infoList.add(sniffInfo);
            video.urlBean.infoList.add(urlInfo);
        } else {
            video.urlBean.infoList.add(urlInfo);
            video.urlBean.infoList.add(sniffInfo);
        }
        movie.videoList.add(video);
        data.movie = movie;
        return data;
    }

    private JSONObject createPushPlayResult(String rawUrl, PushUrl pushUrl, String progressKey, String subtitleKey, String playFlag) {
        try {
            JSONObject result = new JSONObject();
            result.put("key", rawUrl);
            result.put("proKey", progressKey);
            result.put("subtKey", subtitleKey);
            result.put("flag", playFlag);
            boolean sniff = PUSH_SNIFF_FLAG.equals(playFlag)
                    || (!PUSH_DIRECT_FLAG.equals(playFlag) && shouldSniffPushUrl(rawUrl));
            result.put("parse", sniff ? 1 : 0);
            result.put("url", pushUrl.url);
            mergePushHeaders(result, pushUrl);
            return result;
        } catch (Throwable th) {
            th.printStackTrace();
            return null;
        }
    }

    private boolean shouldSniffPushUrl(String rawUrl) {
        PushUrl parsed = parsePushUrl(rawUrl);
        return isHttpPushUrl(parsed.url) && !DefaultConfig.isVideoFormat(parsed.url) && !isCastPushUrl(rawUrl);
    }

    private void mergePushHeaders(JSONObject result, PushUrl pushUrl) {
        if (result == null || pushUrl == null || pushUrl.headers.isEmpty()) return;
        try {
            JSONObject header = result.optJSONObject("header");
            if (header == null) header = result.optJSONObject("headers");
            if (header == null) header = new JSONObject();
            for (String key : pushUrl.headers.keySet()) {
                header.put(key, pushUrl.headers.get(key));
            }
            result.put("header", header);
        } catch (Throwable ignored) {
        }
    }

    private PushUrl createPushUrl(String rawUrl) {
        PushUrl pushUrl = new PushUrl();
        pushUrl.url = rawUrl == null ? "" : rawUrl;
        return pushUrl;
    }

    private PushUrl parsePushUrl(String rawUrl) {
        PushUrl pushUrl = createPushUrl(rawUrl);
        parseMarkedHeaders(pushUrl);
        return pushUrl;
    }

    private boolean parseMarkedHeaders(PushUrl pushUrl) {
        String marker = PUSH_HEADERS_MARKER;
        int start = pushUrl.url.indexOf(marker);
        if (start < 0) return false;
        int valueStart = start + marker.length();
        int end = pushUrl.url.indexOf('@', valueStart);
        if (end < 0) return false;
        try {
            String text = URLDecoder.decode(pushUrl.url.substring(valueStart, end), "UTF-8");
            JSONObject json = new JSONObject(text);
            Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String value = json.optString(key, "");
                if (!TextUtils.isEmpty(key)) pushUrl.headers.put(key, value);
            }
            pushUrl.url = pushUrl.url.substring(0, start) + pushUrl.url.substring(end + 1);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static class PushUrl {
        String url = "";
        HashMap<String, String> headers = new HashMap<>();
    }

    private void postPlayResult(int requestSeq, JSONObject result) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (requestSeq != playRequestSeq.get()) {
                    LOG.i("echo--getPlay--ignore stale result");
                    return;
                }
                playResult.setValue(result);
            }
        });
    }

    private static final ConcurrentHashMap<String, String> extendCache = new ConcurrentHashMap<>();

    private String getFixUrl(final String extend) {
        return getFixUrl(extend, 20);
    }

    private String getFixUrl(final String extend, final long timeoutSeconds) {
        if (TextUtils.isEmpty(extend)) return "";
        if(!extend.startsWith("http"))return extend;
        final String key = MD5.string2MD5(extend);
        if (extendCache.containsKey(key)) {
            LOG.i("echo-getFixUrl Cache");
            return extendCache.get(key);
        }
        Future<String> future = spiderExecutor.submitExtend(new Callable<String>() {
            @Override
            public String call() {
                String result = extend;
                if (extend.startsWith("http://127.0.0.1")) {
                    String path = extend.replaceAll("^http.+/file/", FileUtils.getRootPath() + "/");
                    path = path.replaceAll("localhost/", "/");
                    result = FileUtils.readFileToString(path, "UTF-8");
                    result = tryMinifyJson(result);
                    extendCache.putIfAbsent(key, result);
                } else if (extend.startsWith("http")) {
                    result = OkHttp.string(extend, null);
                    if (!result.isEmpty()) {
                        result = tryMinifyJson(result);
                        if(result.length()>2500)result = extend;
                        extendCache.putIfAbsent(key, result);
                    }
                }
                return result;
            }
        });

        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            te.printStackTrace();
            future.cancel(true);
            return extend;
        } catch (Exception e) {
            e.printStackTrace();
            return extend;
        }
    }

    private String tryMinifyJson(String raw) {
        try {
            raw = raw.trim();
            JsonElement jsonElement = JsonParser.parseString(raw);
            return gson.toJson(jsonElement);
        } catch (Exception e) {
            return raw;
        }
    }

    private MovieSort.SortFilter getSortFilter(JsonObject obj) {
        String key = obj.get("key").getAsString();
        String name = obj.get("name").getAsString();
        JsonArray kv = obj.getAsJsonArray("value");
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        for (JsonElement ele : kv) {
            JsonObject ele_obj = ele.getAsJsonObject();
            String values_key=ele_obj.has("n")?ele_obj.get("n").getAsString():"";
            String values_value=ele_obj.has("v")?ele_obj.get("v").getAsString():"";
            values.put(values_key, values_value);
        }
        MovieSort.SortFilter filter = new MovieSort.SortFilter();
        filter.key = key;
        filter.name = name;
        filter.values = values;
        return filter;
    }

    private AbsSortXml sortJson(MutableLiveData<AbsSortXml> result, String json) {
        try {
            if (TextUtils.isEmpty(json)) {
                return new AbsSortJson().toAbsSortXml();
            }
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            AbsSortJson sortJson = gson.fromJson(obj, new TypeToken<AbsSortJson>() {
            }.getType());
            AbsSortXml data = sortJson.toAbsSortXml();
            try {
                if (obj.has("filters")) {
                    LinkedHashMap<String, ArrayList<MovieSort.SortFilter>> sortFilters = new LinkedHashMap<>();
                    JsonObject filters = obj.getAsJsonObject("filters");
                    for (String key : filters.keySet()) {
                        ArrayList<MovieSort.SortFilter> sortFilter = new ArrayList<>();
                        JsonElement one = filters.get(key);
                        if (one.isJsonObject()) {
                            sortFilter.add(getSortFilter(one.getAsJsonObject()));
                        } else {
                            for (JsonElement ele : one.getAsJsonArray()) {
                                sortFilter.add(getSortFilter(ele.getAsJsonObject()));
                            }
                        }
                        sortFilters.put(key, sortFilter);
                    }
                    if (data.classes != null && data.classes.sortList != null) {
                        for (MovieSort.SortData sort : data.classes.sortList) {
                            if (sortFilters.containsKey(sort.id) && sortFilters.get(sort.id) != null) {
                                sort.filters = sortFilters.get(sort.id);
                            }
                        }
                    }
                }
            } catch (Throwable th) {

            }
            return data;
        } catch (Exception e) {
            return null;
        }
    }

    private AbsSortXml sortXml(MutableLiveData<AbsSortXml> result, String xml) {
        try {
            XStream xstream = new XStream(new DomDriver());//创建Xstram对象
            xstream.autodetectAnnotations(true);
            xstream.processAnnotations(AbsSortXml.class);
            xstream.ignoreUnknownElements();
            AbsSortXml data = (AbsSortXml) xstream.fromXML(xml);
            for (MovieSort.SortData sort : data.classes.sortList) {
                if (sort.filters == null) {
                    sort.filters = new ArrayList<>();
                }
            }
            return data;
        } catch (Exception e) {
            return null;
        }
    }

    private void absXml(AbsXml data, String sourceKey) {
        absXml(data, sourceKey, "");
    }

    private void absXml(AbsXml data, String sourceKey, String searchToken) {
        data.sourceKey = sourceKey;
        data.searchToken = searchToken;
        if (data.movie != null && data.movie.videoList != null) {
            for (Movie.Video video : data.movie.videoList) {
                if (video.urlBean != null && video.urlBean.infoList != null) {
                    for (Movie.Video.UrlBean.UrlInfo urlInfo : video.urlBean.infoList) {
                        String[] str = null;
                        if (urlInfo.urls.contains("#")) {
                            str = urlInfo.urls.split("#");
                        } else {
                            str = new String[]{urlInfo.urls};
                        }
                        List<Movie.Video.UrlBean.UrlInfo.InfoBean> infoBeanList = new ArrayList<>();
//                        for (String s : str) {
//                            if (s.contains("$")) {
//                                String[] ss = s.split("\\$");
//                                if (ss.length >= 2) {
//                                    infoBeanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean(ss[0], ss[1]));
//                                }
//                                //infoBeanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean(s.substring(0, s.indexOf("$")), s.substring(s.indexOf("$") + 1)));
//                            }
//                        }
                        for (String s : str) {
                            String[] ss = s.split("\\$", 2);
                            if (ss.length > 0) {
                                if (ss.length >= 2) {
                                    infoBeanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean(ss[0], ss[1]));
                                } else {
                                    infoBeanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean((infoBeanList.size() + 1) + "", ss[0]));
                                }
                            }
                        }
                        urlInfo.beanList = infoBeanList;
                    }
                }
                video.sourceKey = sourceKey;
            }
        }
    }

    private AbsXml checkPush(AbsXml data) {
        if (data.movie == null || data.movie.videoList == null || data.movie.videoList.isEmpty()) return data;
        Movie.Video video = data.movie.videoList.get(0);
        if (video == null || video.urlBean == null || video.urlBean.infoList == null) return data;
        for (int i = 0; i < video.urlBean.infoList.size(); i++) {
            Movie.Video.UrlBean.UrlInfo route = video.urlBean.infoList.get(i);
            if (route == null || route.beanList == null) continue;
            for (Movie.Video.UrlBean.UrlInfo.InfoBean episode : route.beanList) {
                if (episode.url == null || !episode.url.startsWith("push://")) continue;
                ExecutorService executor = Executors.newSingleThreadExecutor();
                Future<AbsXml> request = executor.submit(() -> resolvePushDetail(decodePushUrl(episode.url), data.sourceKey));
                try {
                    AbsXml resolved = request.get(15, TimeUnit.SECONDS);
                    Movie.Video pushed = resolved == null || resolved.movie == null || resolved.movie.videoList == null
                            || resolved.movie.videoList.isEmpty() ? null : resolved.movie.videoList.get(0);
                    if (pushed != null && pushed.urlBean != null && pushed.urlBean.infoList != null
                            && !pushed.urlBean.infoList.isEmpty()) {
                        if (route.beanList.size() == 1) video.urlBean.infoList.remove(i);
                        else route.beanList.remove(episode);
                        video.urlBean.infoList.addAll(pushed.urlBean.infoList);
                        video.sourceKey = pushed.sourceKey;
                        video.id = decodePushUrl(episode.url);
                        return data;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return data;
                } catch (Exception e) {
                    LOG.i("echo--push-detail--error: " + e.getMessage());
                } finally {
                    request.cancel(true);
                    executor.shutdownNow();
                }
                episode.name = "解析失败 >>> " + episode.name;
            }
        }
        return data;
    }

    private AbsXml resolvePushDetail(String url, String sourceKey) throws Exception {
        if (TextUtils.isEmpty(url)) return null;
        SourceBean source = ApiConfig.get().getSource(sourceKey);
        if (source == null || !source.isPush()) source = ApiConfig.get().getPushSourceBean();
        if (isCastPushUrl(url) || isPushFallback(source.getKey(), source)) {
            return createPushDetail(url, PUSH_FALLBACK);
        }
        AbsXml data = null;
        try {
        if (usesSpider(source)) {
            List<String> ids = new ArrayList<>();
            ids.add(url);
            data = json(null, callSpider(source, sp -> sp.detailContent(ids)), source.getKey());
        } else if (source.getType() == 0 || source.getType() == 1 || source.getType() == 4) {
            GetRequest<String> request = OkGo.<String>get(source.getApi())
                    .params("ac", source.getType() == 0 ? "videolist" : "detail")
                    .params("ids", url);
            if (!TextUtils.isEmpty(source.getExt())) request.params("extend", getFixUrlDirect(source.getExt()));
            try (okhttp3.Response response = request.execute()) {
                String body = response.body() == null ? "" : response.body().string();
                data = source.getType() == 0 ? xml(null, body, source.getKey()) : json(null, body, source.getKey());
            }
        }
        } catch (Exception e) {
            if (!containsHttpPushUrl(url)) throw e;
        }
        if (!hasPlayableDetail(data) && containsHttpPushUrl(url)) return createPushDetail(url, PUSH_FALLBACK);
        return data;
    }
    public void checkThunder(AbsXml data, int index) {
        boolean thunderParse = false;
        if (data.movie != null && data.movie.videoList != null && data.movie.videoList.size() == 1) {
            Movie.Video video = data.movie.videoList.get(0);
            if (video != null && video.urlBean != null && video.urlBean.infoList != null) {
                boolean hasThunder=false;
                thunderLoop:
                for (int idx=0;idx<video.urlBean.infoList.size();idx++) {
                    Movie.Video.UrlBean.UrlInfo urlInfo = video.urlBean.infoList.get(idx);
                    for (Movie.Video.UrlBean.UrlInfo.InfoBean infoBean : urlInfo.beanList) {
                        if(Thunder.isSupportUrl(infoBean.url)){
                            hasThunder=true;
                            break thunderLoop;
                        }
                    }
                }
                if (hasThunder) {
                    thunderParse = true;
                    Thunder.parse(App.getInstance(), video.urlBean, new Thunder.ThunderCallback() {
                        @Override
                        public void status(int code, String info) {
                            if (code >= 0) {
                                LOG.i(info);
                            } else {
                                video.urlBean.infoList.get(0).beanList.get(0).name = info;
                                detailResult.postValue(data);
                            }
                        }

                        @Override
                        public void list(Map<Integer, String> urlMap) {
                            for (int key : urlMap.keySet()) {
                                String playList=urlMap.get(key);
                                video.urlBean.infoList.get(key).urls = playList;
                                String[] str = playList.split("#");
                                List<Movie.Video.UrlBean.UrlInfo.InfoBean> infoBeanList = new ArrayList<>();
                                for (String s : str) {
                                    if (s.contains("$")) {
                                        String[] ss = s.split("\\$", 2);

                                        if (ss.length > 0) {
                                            if (ss.length >= 2) {
                                                infoBeanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean(ss[0], ss[1]));
                                            } else {
                                                infoBeanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean((infoBeanList.size() + 1) + "", ss[0]));
                                            }
                                        }
                                    }
                                }
                                video.urlBean.infoList.get(key).beanList = infoBeanList;
                            }
                            detailResult.postValue(data);
                        }

                        @Override
                        public void play(String url) {

                        }
                    });
                }
            }
        }
        if (!thunderParse && index==0) {
            detailResult.postValue(data);
        }
    }

    private AbsXml xml(MutableLiveData<AbsXml> result, String xml, String sourceKey) {
        return xml(result, xml, sourceKey, "");
    }

    private AbsXml xml(MutableLiveData<AbsXml> result, String xml, String sourceKey, String searchToken) {
        try {
            XStream xstream = new XStream(new DomDriver());//创建Xstram对象
            xstream.autodetectAnnotations(true);
            xstream.processAnnotations(AbsXml.class);
            xstream.ignoreUnknownElements();
            if (xml.contains("<year></year>")) {
                xml = xml.replace("<year></year>", "<year>0</year>");
            }
            if (xml.contains("<state></state>")) {
                xml = xml.replace("<state></state>", "<state>0</state>");
            }
            AbsXml data = (AbsXml) xstream.fromXML(xml);
            absXml(data, sourceKey, searchToken);
            trace("parse", ApiConfig.get().getSource(sourceKey), "XML解析结果", summarizeXml(data));
            if (searchResult == result) {
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_SEARCH_RESULT, data));
            } else if (quickSearchResult == result) {
                postSearchResult(result, data);
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH_RESULT, data));
            } else if (result != null) {
                if (result == detailResult) {
                	data = checkPush(data);
                    checkThunder(data,0);
                }else {
                    postSearchResult(result, data);
                }
            }
            return data;
        } catch (Exception e) {
            LOG.trace("parse", sourceKey, null, "XML解析异常", e.getClass().getSimpleName() + ":" + safe(e.getMessage()));
            if (searchResult == result || quickSearchResult == result || detailFallbackSearchResult == result) {
                postEmptySearchResult(result, sourceKey, searchToken);
            } else if (result != null) {
                if (result == detailResult) {
                    AbsXml data = new AbsXml();
                    data.sourceKey = sourceKey;
                    result.postValue(data);
                } else {
                    result.postValue(null);
                }
            }
            return null;
        }
    }

    private AbsXml json(MutableLiveData<AbsXml> result, String json, String sourceKey) {
        return json(result, json, sourceKey, "");
    }

    private AbsXml json(MutableLiveData<AbsXml> result, String json, String sourceKey, String searchToken) {
        try {
            // 测试数据
//            json = "{\n" +
//                    "\t\"list\": [{\n" +
//                    "\t\t\"vod_id\": \"137133\",\n" +
//                    "\t\t\"vod_name\": \"磁力测试\",\n" +
//                    "\t\t\"vod_pic\": \"https:/img9.doubanio.com/view/photo/s_ratio_poster/public/p2656327176.webp\",\n" +
//                    "\t\t\"type_name\": \"剧情 / 爱情 / 古装\",\n" +
//                    "\t\t\"vod_year\": \"2022\",\n" +
//                    "\t\t\"vod_area\": \"中国大陆\",\n" +
//                    "\t\t\"vod_remarks\": \"40集全\",\n" +
//                    "\t\t\"vod_actor\": \"刘亦菲\",\n" +
//                    "\t\t\"vod_director\": \"杨阳\",\n" +
//                    "\t\t\"vod_content\": \"　　在钱塘开茶铺的赵盼儿（刘亦菲 饰）惊闻未婚夫、新科探花欧阳旭（徐海乔 饰）要另娶当朝高官之女，不甘命运的她誓要上京讨个公道。在途中她遇到了出自权门但生性正直的皇城司指挥顾千帆（陈晓 饰），并卷入江南一场大案，两人不打不相识从而结缘。赵盼儿凭借智慧解救了被骗婚而惨遭虐待的“江南第一琵琶高手”宋引章（林允 饰）与被苛刻家人逼得离家出走的豪爽厨娘孙三娘（柳岩 饰），三位姐妹从此结伴同行，终抵汴京，见识世间繁华。为了不被另攀高枝的欧阳旭从东京赶走，赵盼儿与宋引章、孙三娘一起历经艰辛，将小小茶坊一步步发展为汴京最大的酒楼，揭露了负心人的真面目，收获了各自的真挚感情和人生感悟，也为无数平凡女子推开了一扇平等救赎之门。\",\n" +
//                    "\t\t\"vod_play_from\": \"磁力测试\",\n" +
//                    "\t\t\"vod_play_url\": \"0$magnet:?xt=urn:btih:e398ca38fb9d64897ed19b4d16efeea11af4d03b\"\n" +
//                    "\t}]\n" +
//                    "}";
            AbsJson absJson = gson.fromJson(json, new TypeToken<AbsJson>() {
            }.getType());
            AbsXml data = absJson.toAbsXml();
            absXml(data, sourceKey, searchToken);
            trace("parse", ApiConfig.get().getSource(sourceKey), "JSON解析结果", summarizeXml(data));
            if (searchResult == result) {
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_SEARCH_RESULT, data));
            } else if (quickSearchResult == result) {
                postSearchResult(result, data);
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH_RESULT, data));
            } else if (result != null) {
                if (result == detailResult) {
                	data = checkPush(data);
                    checkThunder(data,0);
                }else {
                    postSearchResult(result, data);
                }
            }
            return data;
        } catch (Exception e) {
            LOG.trace("parse", sourceKey, null, "JSON解析异常", e.getClass().getSimpleName() + ":" + safe(e.getMessage()));
            if (searchResult == result || quickSearchResult == result || detailFallbackSearchResult == result) {
                postEmptySearchResult(result, sourceKey, searchToken);
            } else if (result != null) {
                if (result == detailResult) {
                    AbsXml data = new AbsXml();
                    data.sourceKey = sourceKey;
                    result.postValue(data);
                } else {
                    result.postValue(null);
                }
            }
            return null;
        }
    }

    private String getFixUrlDirect(final String extend) {
        if (TextUtils.isEmpty(extend)) return "";
        if (!extend.startsWith("http")) return extend;
        final String key = MD5.string2MD5(extend);
        if (extendCache.containsKey(key)) {
            return extendCache.get(key);
        }
        String result = extend;
        try {
            if (extend.startsWith("http://127.0.0.1")) {
                String path = extend.replaceAll("^http.+/file/", FileUtils.getRootPath() + "/");
                path = path.replaceAll("localhost/", "/");
                result = FileUtils.readFileToString(path, "UTF-8");
                result = tryMinifyJson(result);
                extendCache.putIfAbsent(key, result);
            } else {
                result = OkHttp.string(extend, null);
                if (!TextUtils.isEmpty(result)) {
                    result = tryMinifyJson(result);
                    if (result.length() > 2500) result = extend;
                    extendCache.putIfAbsent(key, result);
                }
            }
        } catch (Throwable th) {
            th.printStackTrace();
            return extend;
        }
        return result;
    }

    private void postEmptySearchResult(MutableLiveData<AbsXml> result, String sourceKey) {
        postEmptySearchResult(result, sourceKey, "");
    }

    private void postEmptySearchResult(MutableLiveData<AbsXml> result, String sourceKey, String searchToken) {
        AbsXml data = new AbsXml();
        data.sourceKey = sourceKey;
        data.searchToken = searchToken;
        if (searchResult == result) {
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_SEARCH_RESULT, data));
        } else if (quickSearchResult == result) {
            postSearchResult(result, data);
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH_RESULT, data));
        } else if (result != null) {
            postSearchResult(result, data);
        }
    }

    private void postSearchResult(final MutableLiveData<AbsXml> result, final AbsXml data) {
        if (result == detailFallbackSearchResult) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    result.setValue(data);
                }
            });
        } else {
            result.postValue(data);
        }
    }

    @Override
    protected void onCleared() {
        super.onCleared();
    }
}
