#coding=utf-8
#!/usr/bin/python
import os
import requests
from importlib.machinery import SourceFileLoader  ### 导入这个模块
from urllib import parse
import json
import sys
import hashlib
import re
import crypto_protocol_dh
sys.dont_write_bytecode = True

# Keep Python requests as the default and fall back to the app's configured
# Java HTTP client when an HTTPS endpoint rejects the embedded transport.
_session_request = requests.sessions.Session.request
try:
    from com.undcover.freedom.pyramid import PythonHttp as _PythonHttp
except Exception:
    _PythonHttp = None

class _JavaResponse:
    def __init__(self, payload):
        self.status_code = int(payload.get("status_code", 0))
        self.headers = payload.get("headers", {})
        self.text = payload.get("text", "")
        self.content = self.text.encode("utf-8")

    def json(self):
        return json.loads(self.text)

def _java_request(session, method, url, kwargs):
    params = kwargs.get("params")
    if params:
        query = parse.urlencode(params, doseq=True)
        url += ("&" if "?" in url else "?") + query
    headers = dict(session.headers)
    headers.update(kwargs.get("headers") or {})
    # Let OkHttp's transparent gzip interceptor decode the response.
    headers.pop("Accept-Encoding", None)
    cookies = getattr(session, "cookies", None)
    if cookies:
        cookie_header = "; ".join(str(key) + "=" + str(value) for key, value in cookies.items())
        if cookie_header:
            headers["Cookie"] = cookie_header
    body = kwargs.get("json")
    if body is not None:
        body = json.dumps(body, ensure_ascii=False)
        headers.setdefault("Content-Type", "application/json")
    elif kwargs.get("data") is not None:
        body = kwargs.get("data")
        if not isinstance(body, str):
            body = str(body)
    else:
        body = ""
    timeout = kwargs.get("timeout")
    if isinstance(timeout, (tuple, list)):
        timeout = sum(float(x) for x in timeout if x)
    raw = _PythonHttp.request(
        method,
        url,
        json.dumps(headers, ensure_ascii=False),
        body,
        kwargs.get("allow_redirects", True),
        float(timeout) if timeout else 0.0,
    )
    payload = json.loads(str(raw))
    if "error" in payload:
        raise requests.RequestException(payload["error"])
    response = _JavaResponse(payload)
    set_cookie = response.headers.get("Set-Cookie") or response.headers.get("set-cookie")
    if set_cookie and cookies is not None:
        for item in str(set_cookie).split(","):
            pair = item.split(";", 1)[0].strip()
            if "=" in pair:
                key, value = pair.split("=", 1)
                cookies.set(key.strip(), value.strip())
    return response

_JAVA_FALLBACK_STATUS = (403, 495, 496, 497, 525, 526, 527)

if not getattr(_session_request, "_tvbox_java_http_fallback", False):
    def _tvbox_session_request(self, method, url, **kwargs):
        if _PythonHttp is None or not str(url).lower().startswith("https://") or kwargs.get("stream"):
            return _session_request(self, method, url, **kwargs)
        try:
            response = _session_request(self, method, url, **kwargs)
            if response.status_code not in _JAVA_FALLBACK_STATUS:
                return response
        except requests.RequestException:
            response = None
        fallback = _java_request(self, method, url, kwargs)
        return fallback if response is None or fallback.status_code < response.status_code else response
    _tvbox_session_request._tvbox_java_http_fallback = True
    requests.sessions.Session.request = _tvbox_session_request

PLUGIN_DOWNLOAD_TIMEOUT = 20

def createFile(file_path):
    if os.path.exists(file_path) is False:
        os.makedirs(file_path)

def redirectResponse(tUrl):
  rsp = requests.get(tUrl, allow_redirects=False, verify=False, timeout=PLUGIN_DOWNLOAD_TIMEOUT)
  if 'Location' in rsp.headers:
    return redirectResponse(rsp.headers['Location'])
  else:
    return rsp

def _stem(url):
    # 文件名主干：只剥 .py 后缀，保留多点与中文（percent 解码），不再 split('.')[0] 截断
    name = parse.unquote(str(url).split('?')[0].split('#')[0].rstrip('/').split('/')[-1])
    if name.lower().endswith('.py'):
        name = name[:-3]
    return name or 'spider'

def _module_name(fileName):
    # 模块名用路径 hash，中文/多点/同名源互不覆盖，sys.modules 查表稳定
    return 'sp_' + hashlib.sha1(str(fileName).encode('utf-8')).hexdigest()[:16]

def _local_proxy_port():
    try:
        from java import jclass
        return int(jclass('com.github.catvod.Proxy').getPort())
    except Exception:
        return 9978

def _resolve_url(url):
    # clan 本地地址 -> 本机文件服务（实际端口）；相对路径留给 Java 侧按配置目录解析，
    # 这里只做兜底：./ 前缀剥掉按本地相对路径处理
    u = str(url).strip()
    if u.startswith('clan://localhost/'):
        return 'http://127.0.0.1:%d/file/%s' % (_local_proxy_port(), u[len('clan://localhost/'):])
    if u.startswith('clan://'):
        rest = u[len('clan://'):]
        host, _, path = rest.partition('/')
        return 'http://%s/file/%s' % (host, path)
    return u

def downloadFile(name,url):
    # 失败必须抛错透传诊断，不再吞异常把错误页存成 .py
    rsp = redirectResponse(url)
    if rsp.status_code != 200:
        raise IOError('HTTP %s 下载源失败: %s' % (rsp.status_code, url))
    content = rsp.content or b''
    if not content.strip():
        raise IOError('下载源为空: %s' % url)
    tmp = name + '.tmp'
    with open(tmp,'wb') as f:
        f.write(content)
    os.replace(tmp, name)  # 原子替换，失败不留旧缓存冒充新代码
    print(url)

def downloadPlugin(basePath,url):
    createFile(basePath)
    url = _resolve_url(url)
    name = _stem(url)
    if url.startswith('file://'):
        pyName = parse.unquote(url.replace('file://',''))
        if not os.path.exists(pyName):
            raise IOError('本地源文件不存在: %s' % pyName)
    elif url.startswith('/') or (len(url) > 2 and url[1] == ':'):
        pyName = url
        if not os.path.exists(pyName):
            raise IOError('本地源文件不存在: %s' % pyName)
    elif url.startswith('http://') or url.startswith('https://'):
        # 缓存名 = hash + 主干：中文/多点不截断，不同目录同名源不覆盖
        digest = hashlib.sha1(url.encode('utf-8')).hexdigest()[:12]
        safe = re.sub(r'[^0-9A-Za-z_\-\u4e00-\u9fff]+', '_', name)
        pyName = basePath + digest + '_' + safe + '.py'
        downloadFile(pyName,url)
    else:
        raise IOError('无法解析的源地址（相对路径需按配置目录解析）: %s' % url)
    sPath = gParam['SpiderPath']
    sPath[name] = pyName
    sParam = gParam['SpiderParam']
    paramList = parse.parse_qs(parse.urlparse(url).query).get('extend')
    if paramList == None:
        paramList = ['']
    sParam[name] = paramList[0]
    return pyName

def registerPluginAlias(alias,fileName):
    if alias == None or alias == '':
        return
    name = _stem(fileName)
    sPath = gParam['SpiderPath']
    sPath[alias] = fileName
    sParam = gParam['SpiderParam']
    sParam[alias] = sParam[name] if name in sParam.keys() else ''

def loadFromDisk(fileName):
    name = _module_name(fileName)
    spList = gParam['SpiderList']
    # 插件文件被替换后要重新 import：不清 sys.modules 会一直拿到老代码
    sys.modules.pop(name, None)
    sp = SourceFileLoader(name, fileName).load_module().Spider()
    spList[name] = sp
    return spList[name]

def clearSpiderInstances():
    # 长按刷新：主源与依赖实例全部失效，下次 loadFromDisk 重新 import 修改后的文件
    gParam['SpiderList'].clear()

def loadBuiltin(name):
    # 内置脚本（随 python 插件分发，如 db_reader）：直接 import 实例化
    import importlib
    module = importlib.import_module(name)
    sp = module.Spider()
    gParam['SpiderList'][name] = sp
    return sp

def str2json(content):
    return json.loads(content)

def getDependenceList(ru):
    get_dependence = getattr(ru, 'getDependence', None)
    if callable(get_dependence):
        result = get_dependence()
        return result if result is not None else []
    return []

def setExtendInfo(ru, extend):
    setter = getattr(ru, 'setExtendInfo', None)
    if callable(setter):
        setter(extend)
    else:
        setattr(ru, 'extend', extend)

# 兼容层：from spider import Spider/BaseSpider 的源（base.spider 别名）
try:
    import base.spider as _base_spider
    sys.modules.setdefault('spider', _base_spider)
except Exception:
    pass

gParam = {
    "SpiderList":{},
    "SpiderPath":{},
    "SpiderParam":{}
}

def getDependence(ru):
    return getDependenceList(ru)

def getName(ru):
    result = ru.getName()
    return result

def init(ru,extend):
    spoList = []
    spList = gParam['SpiderList']
    sPath = gParam['SpiderPath']
    sParam = gParam['SpiderParam']
    for key in getDependenceList(ru):
        sp = None
        if key in sPath.keys():
            # 依赖源文件可能已被修改：有路径就重新读盘 import，不复用旧实例
            sp = loadFromDisk(sPath[key])
        elif key in spList.keys():
            sp = spList[key]
        if sp != None:
            setExtendInfo(sp, sParam[key])
            spoList.append(sp)
    setExtendInfo(ru, extend)
    ru.init(spoList if len(spoList) > 0 else extend)

def homeContent(ru,filter):
    result = ru.homeContent(filter)
    formatJo = json.dumps(result,ensure_ascii=False)
    return formatJo

def homeVideoContent(ru):
    result = ru.homeVideoContent()
    formatJo = json.dumps(result,ensure_ascii=False)
    return formatJo

def categoryContent(ru,tid, pg, filter, extend):
    result = ru.categoryContent(tid, pg, filter, str2json(extend))
    formatJo = json.dumps(result,ensure_ascii=False)
    return formatJo

def detailContent(ru,array):
    result = ru.detailContent(str2json(array))
    formatJo = json.dumps(result,ensure_ascii=False)
    return formatJo

def callExtension(ru, method, args):
    payload = json.loads(args)
    target = getattr(ru, method)
    if method in ('commentContent', 'comment'):
        result = target(payload.get('ids', []), str(payload.get('pg', 1)))
    else:
        result = target(payload)
    return result if isinstance(result, str) else json.dumps(result, ensure_ascii=False)

def playerContent(ru,flag,id,vipFlags):
    result = ru.playerContent(flag,id,str2json(vipFlags))
    formatJo = json.dumps(result,ensure_ascii=False)
    return formatJo

def liveContent(ru,url):
    result = ru.liveContent(url)
    return result

def searchContent(ru,key,quick):
    result = ru.searchContent(key,quick)
    formatJo = json.dumps(result,ensure_ascii=False)
    return formatJo

def action(ru, act, value=None):
    # 动作条目（vod_tag=action / action 字段）：源的 action(action[, value])
    # 两种签名都有人在用，按形参个数分发；返回值统一成字符串给宿主解析
    target = getattr(ru, 'action', None)
    if not callable(target):
        return ''
    try:
        import inspect
        params = [p for p in inspect.signature(target).parameters.values()
                  if p.kind in (p.POSITIONAL_ONLY, p.POSITIONAL_OR_KEYWORD, p.VAR_POSITIONAL)]
        two_args = len(params) >= 2
    except (ValueError, TypeError):
        two_args = False
    result = target(act, value) if two_args else target(act)
    if result is None:
        return ''
    return result if isinstance(result, str) else json.dumps(result, ensure_ascii=False)

def localProxy(ru,param):
    result = ru.localProxy(str2json(param))
    return result

def destroy(ru):
    ru.destroy()

def run():
    pass

if __name__ == '__main__':
    run()
