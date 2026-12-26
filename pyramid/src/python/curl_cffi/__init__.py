# curl_cffi 兼容垫片：Android/Chaquopy 无 curl_cffi wheel（libcurl-impersonate 原生库），
# 用 requests 兜底同名 API，impersonate 等指纹参数静默忽略。
# 效果：源能加载、普通请求可用；靠 TLS 指纹绕过的站点可能仍被拦（源侧降级口径）。
from . import requests  # noqa: F401
from .requests import Session, get, post, head, put, delete, request  # noqa: F401

__all__ = ["requests", "Session", "get", "post", "head", "put", "delete", "request"]
