package com.undcover.freedom.pyramid;

import com.github.catvod.crawler.SpiderNull;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;

/**
 * 源加载失败诊断：不再静默空白，首页/分类/搜索都返回一条可读的诊断条目，
 * 说明失败原因与源地址，方便区分下载失败、本地文件不存在、init 超时等。
 */
public class DiagnosticSpider extends SpiderNull {
    private final String message;

    public DiagnosticSpider(String key, String url, String reason) {
        this.message = "源加载失败 [" + key + "] " + reason + "（api=" + url + "）";
    }

    private String payload() {
        try {
            JSONObject item = new JSONObject();
            item.put("vod_id", "diagnostic");
            item.put("vod_name", message);
            item.put("vod_pic", "");
            item.put("vod_remarks", "诊断");
            JSONObject cls = new JSONObject();
            cls.put("type_id", "diagnostic");
            cls.put("type_name", "加载诊断");
            JSONObject root = new JSONObject();
            root.put("class", new JSONArray().put(cls));
            root.put("list", new JSONArray().put(item));
            return root.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    @Override
    public String homeContent(boolean filter) {
        return payload();
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) {
        return payload();
    }

    @Override
    public String searchContent(String key, boolean quick) {
        return payload();
    }

    @Override
    public String detailContent(List<String> ids) {
        return payload();
    }
}
