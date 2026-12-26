# curl_cffi.requests 垫片：签名对齐常用子集，impersonate/ja3 等参数丢弃。
import requests as _requests

_DROP = ("impersonate", "ja3", "akamai", "extra_fp", "default_headers",
         "default_encoding", "curl_options", "interface", "dns")


def _clean(kwargs):
    for key in _DROP:
        kwargs.pop(key, None)
    return kwargs


class Session(_requests.Session):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **_clean(kwargs))

    def request(self, method, url, **kwargs):
        return super().request(method, url, **_clean(kwargs))


def request(method, url, **kwargs):
    return _requests.request(method, url, **_clean(kwargs))


def get(url, **kwargs):
    return _requests.get(url, **_clean(kwargs))


def post(url, **kwargs):
    return _requests.post(url, **_clean(kwargs))


def head(url, **kwargs):
    return _requests.head(url, **_clean(kwargs))


def put(url, **kwargs):
    return _requests.put(url, **_clean(kwargs))


def delete(url, **kwargs):
    return _requests.delete(url, **_clean(kwargs))
