package com.github.catvod.crawler.python;

import com.github.catvod.crawler.Spider;

import java.util.Map;

public interface IPyLoader {
    void clear();
    /** 长按刷新：失效已加载实例与源文件缓存，下次 getSpider 重新读源文件并 init。 */
    default void invalidate(String key) { clear(); }
    void setConfig(String jsonStr);
    void setRecentPyKey(String key);
    Spider getSpider(String key, String cls, String ext);
    Object[] proxyInvoke(Map<String, String> params);
    Object[] proxyInvoke(Map<String, String> params, String key);
}
