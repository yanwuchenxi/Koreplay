# YanPlay 内置 db_reader：移植自 tvbox-mobile assets/spiders/db_reader.py（小百合 Universal_DB_Spider 内嵌版），
# 适配：sqlite 只读打开（mode=ro，去 WAL/synchronous 写操作）、ext 支持 clan/file/本地路径。
# 海报修复（2026-12-26）：移植 tvbox-mobile Java 版 DbReaderJavaSpider 的海报逻辑
# （db_config 说明表、候选列非空采样选列、头像列兜底、\/ 还原、// 补 https、missav 防盗链头），
# 并补 Python 版缺失的本地/相对路径海报（旧版 startswith('http') 把本地路径全过滤成空）。
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
import sys
import sqlite3
import json
import os
import base64
import re  # 保留基础正则模块，用于自然排序与分片路由逻辑
from urllib.parse import quote as _url_quote, unquote as _url_unquote
from base.spider import Spider

class Spider(Spider):
    def getName(self):
        return "Universal_DB_Spider"

    # ==========================================================================   
    # 💎 【1. 配置与物理路径】 db数据库 路径自适应
    # ==========================================================================
    SCAN_DIR_LIST = [
                "bh", "tvbox",          #👈电视📺专用文件夹，把db文件放在这里# 👈 u盘也用这个文件夹                                          
                "lz", "纯福利", "江湖", "本地/db", "本地"        # 👈 前面加#关闭   这里可以修改 
              
            ]  
   
    MIN_DB_SIZE = 0.5 * 1024 * 1024   # 门限小于0.5M不显示
    FP_LOGO = "https://t9.baidu.com/it/u=59951231,564237437&fm=193"
    DB_LOGO = "https://img.icons8.com/color/96/opened-folder.png"

    # 海报候选列（顺序即优先权重；含 Java 版别名 + 常见变体，匹配不分大小写）
    PIC_ALIASES = ["vod_pic", "pic", "poster", "cover", "image", "img", "thumbnail", "thumb",
                   "vod_img", "vod_poster", "vod_cover", "vod_thumb", "vod_pic_thumb",
                   "pic_url", "image_url", "poster_url", "cover_url", "img_url",
                   "picture", "photo", "vod_picture"]
    AVATAR_ALIASES = ["actress_avatar", "avatar", "actor_pic", "star_pic"]

    def _normalize_pic(self, raw, db_path=None):
        """海报值清洗：网络图/本地绝对路径/相对路径/带 headers 后缀统一成宿主图片加载器能吃的形态。
        本地路径转 file:// 并编码（Coil 对裸路径字符串不走文件加载；路径含 @/# 须编码，
        宿主 Pic.kt 按 @ 切 headers 后缀）。相对路径按 db 文件所在目录解析。"""
        if raw is None:
            return ""
        if isinstance(raw, (bytes, bytearray)):
            blob = bytes(raw)
            for magic, mime in ((b"\xff\xd8\xff", "image/jpeg"), (b"\x89PNG", "image/png"),
                                (b"GIF8", "image/gif"), (b"RIFF", "image/webp")):
                if blob.startswith(magic):
                    return "data:%s;base64,%s" % (mime, base64.b64encode(blob).decode())
            raw = blob.decode("utf-8", "ignore")
        s = str(raw).strip()
        if len(s) >= 2 and s[0] == s[-1] and s[0] in "\"'":
            s = s[1:-1].strip()
        if not s or s.lower() in ("null", "none", "---", "-", "no"):
            return ""
        s = s.replace("\\/", "/")
        # JSON 数组/对象形态：取第一个像海报的字符串
        if s[0] in "[{":
            try:
                obj = json.loads(s)
                found = []
                def _walk(o):
                    if isinstance(o, str):
                        found.append(o)
                    elif isinstance(o, list):
                        for i in o: _walk(i)
                    elif isinstance(o, dict):
                        for k in ("vod_pic", "pic", "url", "poster", "cover", "image", "src"):
                            if k in o: _walk(o[k])
                        for v in o.values(): _walk(v)
                _walk(obj)
                for cand in found:
                    if cand and cand.strip() and cand.strip().lower() not in ("null", "none"):
                        s = cand.strip().replace("\\/", "/")
                        break
                else:
                    return ""
            except Exception:
                pass
        # 多图分隔取第一张
        for sep in ("$$$", "\n"):
            if sep in s:
                parts = [x.strip() for x in s.split(sep) if x.strip()]
                if parts:
                    s = parts[0]
        if s.startswith("data:"):
            return s
        # 拆 TVBox headers 后缀（@Referer=/@User-Agent=/@Cookie=/@Headers=），清洗完再拼回
        suffix = ""
        m = re.search(r"@(Headers|Referer|User-Agent|Cookie)=", s)
        if m:
            suffix = s[m.start():]
            s = s[:m.start()].strip()
        if not s:
            return ""
        if s.startswith("//"):
            s = "https:" + s
        low = s.lower()
        if low.startswith("http://") or low.startswith("https://"):
            # 编码空格/中文等（保留已有 %XX 与 URL 结构字符），Ktor/Coil 对裸中文地址会失败
            url = _url_quote(s, safe=":/?#[]@!$&'()*+,;=%~._-")
            if not suffix and "missav" in low:
                # 照 Java 版：MissAV 图床防盗链，带 Referer/UA 后缀
                suffix = ("@Referer=https://missav.run/"
                          "@User-Agent=Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36"
                          " (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
            return url + suffix
        # 本地路径形态
        path = s
        if low.startswith("clan://localhost/"):
            path = "/storage/emulated/0/" + s[len("clan://localhost/"):]
        elif low.startswith("file://"):
            path = s[len("file://"):]
        elif "\\" in path and not low.startswith("http"):
            path = path.replace("\\", "/")
        path = _url_unquote(path)
        if path.startswith("storage/emulated/0/") or path.startswith("sdcard/"):
            path = "/" + path
        if not path.startswith("/"):
            # 相对路径：按 db 文件目录解析（海报常与 db 同目录或其子目录）
            base = os.path.dirname(db_path) if db_path else "/storage/emulated/0"
            path = os.path.normpath(os.path.join(base, path))
        return "file://" + _url_quote(path, safe="/~._-!$&'()*+,;=:")

    def _pic_expr(self, mapping):
        """海报列 SQL 表达式：多候选列逐行 COALESCE，治「vod_pic 列空、image 列有图」
        与同库混存网络/本地两种海报列。无候选列返回空串字面量。"""
        cols = mapping.get("vod_pic_cols") or ([mapping["vod_pic"]] if mapping.get("vod_pic") else [])
        if not cols:
            return "''"
        parts = ["NULLIF(TRIM(CAST(`%s` AS TEXT)), '')" % c.replace("`", "") for c in cols]
        return "COALESCE(%s, '')" % ", ".join(parts)

    def _folder_pic(self, cursor, table, mapping, where, params, db_path):
        """文件夹封面：取该分类下第一个有海报的子项首图，无图回退文件夹图标。"""
        try:
            cursor.execute(
                f"SELECT {self._pic_expr(mapping)} FROM `{table}` WHERE {where} "
                f"AND {self._pic_expr(mapping)} != '' LIMIT 1", params)
            row = cursor.fetchone()
            if row:
                pic = self._normalize_pic(row[0], db_path)
                if pic:
                    return pic
        except Exception:
            pass
        return self.DB_LOGO
    
    def init(self, extend=""):
        self.inited = True
        self.databases = {}
        self.scan_roots = ["/storage/emulated/0"]
        # 🚀 建立运行时高频查询轻量动态缓冲区，防止全量清单读取时重复摩擦硬盘
        self._query_cache = {}
        self._db_cache = {}  # 💎 引入专属特区的多级树状类目及头像缓存池
        
        # 增强型多挂载点路径扫描 源文件可放在SD卡和U盘
        try:
            if os.path.exists("/storage"):
                for s in os.listdir("/storage"):
                    if s not in ["self", "emulated", "knox", "sdcard0", "runtime"]:
                        full_s = os.path.join("/storage", s)
                        if os.path.isdir(full_s):
                            self.scan_roots.append(full_s)
        except: pass
        # 1.0.73 内嵌适配：ext 指向存在的 .db 文件 → 单库模式（绕过体积过滤，不扫目录）
        self._single_db_key = ""
        _ext = extend.strip() if isinstance(extend, str) else ""
        # YanPlay 适配：ext 可为 clan://localhost/相对配置目录解析后的本地路径形式
        if _ext.startswith("clan://localhost/"):
            _ext = "/storage/emulated/0/" + _ext[len("clan://localhost/"):]
        elif _ext.startswith("file://"):
            _ext = _ext[len("file://"):]
        elif "/file/" in _ext and ("127.0.0.1" in _ext or "localhost" in _ext):
            _ext = "/storage/emulated/0/" + _ext.split("/file/", 1)[1]
        try:
            from urllib import parse as _parse
            _ext = _parse.unquote(_ext)
        except Exception:
            pass
        if _ext and _ext.lower().endswith(".db") and os.path.isfile(_ext):
            _key = base64.b64encode(_ext.encode()).decode()
            self.databases[_key] = {
                "name": os.path.splitext(os.path.basename(_ext))[0],
                "path": _ext,
                "size_str": self._format_size(os.path.getsize(_ext)),
                "valid": 1
            }
            self._single_db_key = _key
        else:
            self._differential_scan()

    def _format_size(self, sz):
        if sz >= 1024**3: return f"{sz/1024**3:.1f}G"
        if sz >= 1024**2: return f"{sz/1024**2:.1f}M"
        return f"{sz/1024:.1f}K"

    def _differential_scan(self):
        temp_list = []
        for root_p in self.scan_roots:
            is_ext = not root_p.startswith("/storage/emulated/0")
            star = "☆" if is_ext else ""
            for target in self.SCAN_DIR_LIST:
                base_p = os.path.join(root_p, target)
                if not os.path.isdir(base_p): continue
                for root, dirs, files in os.walk(base_p):
                    for file in files:
                        if not file.lower().endswith(".db"): continue
                        f_path = os.path.join(root, file)
                        try:
                            sz_raw = os.path.getsize(f_path)
                            if sz_raw < self.MIN_DB_SIZE: continue
                            
                            # 📺 物理路径层级显示逻辑
                            rel_path = f_path.replace("/storage/emulated/0/", "").replace(root_p, "")
                            display_name = f"{os.path.basename(f_path)}({self._format_size(sz_raw)}){star}"                            

                            db_key = base64.b64encode(f_path.encode()).decode()
                            temp_list.append({
                                "key": db_key, "name": display_name, "path": f_path,
                                "is_ext": is_ext, "size_bytes": sz_raw
                            })
                        except: continue
        # 🔒 严格遵循物理大小排序锁（从小到大）
        temp_list.sort(key=lambda x: (x["is_ext"], x["size_bytes"]))
  
        for item in temp_list:
            self.databases[item["key"]] = {
                "name": item["name"], 
                "path": item["path"], 
                "size_str": self._format_size(item["size_bytes"]),
                "valid": 1
            }

    # ==========================================================================
    # ⚡ 【硬件级加速调优连接池】
    # ==========================================================================
    def _get_connection(self, db_path):
        if not db_path or not os.path.exists(db_path): return None
        try:
            conn = sqlite3.connect('file:%s?mode=ro' % db_path, uri=True)  # 只读打开，不写库文件
            conn.row_factory = sqlite3.Row
            
            # 🚀🔴 [核心提速补丁] 通过 PRAGMA 指令直接下达硬件级内存加速
            cursor = conn.cursor()
            cursor.execute("PRAGMA cache_size = -8000;")       # 强制分配约8MB的纯内存高速页缓存
            cursor.execute("PRAGMA mmap_size = 268435456;")     # 开启内存映射（MMap），允许直读256MB数据内核
            cursor.execute("PRAGMA temp_store = MEMORY;")       # 强制将临时表、排序操作全部丢进内存运行
            
            return conn
        except: return None

    # ==========================================================================
    # ♥【2. 核心智能探测 system - 打分机制+全量备选指纹高级探测器】
    # ==========================================================================
    def _get_auto_mapping(self, conn):
        try:
            cursor = conn.cursor()
            cursor.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name != 'android_metadata'")
            tables = [row[0] for row in cursor.fetchall()]
            
            # db_config 说明表（统一视频库格式，照 Java 版）：table_name / field_mapping
            db_config = {}
            if "db_config" in tables:
                try:
                    cursor.execute("SELECT config_key, config_value FROM db_config")
                    db_config = {str(r[0]): str(r[1]) for r in cursor.fetchall() if r[0] is not None}
                except Exception:
                    db_config = {}
            explicit_mapping = {}
            try:
                _fm = json.loads(db_config.get("field_mapping") or "{}")
                if isinstance(_fm, dict):
                    explicit_mapping = {str(k): str(v) for k, v in _fm.items() if v}
            except Exception:
                explicit_mapping = {}

            priority_tables = ["videos", "vod_unified_data", "cj", "vod", "data", "video_detail", "list", "video"]
            _wanted = (db_config.get("table_name") or "").strip()
            _content_tables = [t for t in tables if t != "db_config"]
            target_table = _wanted if _wanted in tables else next(
                (t for t in priority_tables if t in tables),
                _content_tables[0] if _content_tables else None)
            if not target_table: return None
            
            cat_tables = ["categories", "type", "vod_type", "classes"]
            target_cat_table = next((t for t in cat_tables if t in tables), None)
            
            cursor.execute(f"PRAGMA table_info(`{target_table}`);")
            cols = [str(row[1]) for row in cursor.fetchall()]
            cols_lower = {c.lower(): c for c in cols}  # 列名匹配不分大小写（Vod_Pic/PIC 等）
            
            mapping = {}
            field_candidates = {
                "vod_id": ["id", "vod_id", "uuid", "aid", "rowid"],
                "vod_name": ["name", "vod_name", "title", "subject"],
                "vod_pic": list(self.PIC_ALIASES),
                "vod_play_url": ["play_url", "vod_play_url", "url", "link"],
                "vod_remarks": ["remarks", "vod_remarks", "quality", "note"],
                "vod_content": ["content", "vod_content", "description", "summary"],
                "category_field": ["type_id", "category_id", "type_name", "class_id", "actress_id", "category", "type", "class"]
            }
            
            for k, candidates in field_candidates.items():
                # db_config 显式映射优先（列须真实存在，不分大小写）
                _explicit = explicit_mapping.get(k)
                if _explicit and _explicit.lower() in cols_lower:
                    mapping[k] = cols_lower[_explicit.lower()]
                    continue
                matches = [cols_lower[c] for c in candidates if c in cols_lower]
                if not matches:
                    mapping[k] = None
                    continue
                
                best_match = matches[0]
                max_score = -1
                for match in matches:
                    score = 0
                    cursor.execute(f'SELECT `{match}` FROM `{target_table}` WHERE `{match}` IS NOT NULL AND `{match}` != "" LIMIT 10')
                    results = cursor.fetchall()
                    if not results: continue
                    
                    if k == "category_field":
                        distinct_vals = set([str(r[0]) for r in results])
                        if len(distinct_vals) <= 1 and len(results) > 1: score -= 50
                        if target_cat_table: score += 30
                    
                    score += (20 if match == candidates[0] else 5)
                    if score > max_score:
                        max_score = score
                        best_match = match
                mapping[k] = best_match
            
            # 海报列数据感知选列（照 Java 版 1.0.71/1.0.72）：采样前 100 行非空数 + 别名优先权重，
            # 治「image 列存在但全空、vod_pic 才有图」时旧版按候选顺序选空列、海报全灭。
            # 同时保留全部候选列（含头像列兜底）供 _pic_expr 逐行 COALESCE。
            _pic_cols = [cols_lower[c] for c in self.PIC_ALIASES if c in cols_lower]
            _explicit_pic = explicit_mapping.get("vod_pic")
            if _explicit_pic and _explicit_pic.lower() in cols_lower:
                _ec = cols_lower[_explicit_pic.lower()]
                _pic_cols = [_ec] + [c for c in _pic_cols if c != _ec]
            if _pic_cols:
                _scored = []
                for _idx, _col in enumerate(_pic_cols):
                    _nonempty = 0
                    try:
                        cursor.execute(f"SELECT `{_col}` FROM `{target_table}` LIMIT 100")
                        _nonempty = sum(1 for r in cursor.fetchall()
                                        if r[0] is not None and str(r[0]).strip())
                    except Exception:
                        pass
                    _bonus = 25 if _idx == 0 else (15 if _idx == 1 else 0)
                    _scored.append((_nonempty + _bonus, -_idx, _col))
                _scored.sort(reverse=True)
                mapping["vod_pic"] = _scored[0][2]
                mapping["vod_pic_cols"] = [c for _, _, c in _scored]
            for _alias in self.AVATAR_ALIASES:
                if _alias in cols_lower:
                    mapping.setdefault("vod_pic_cols", [])
                    if cols_lower[_alias] not in mapping["vod_pic_cols"]:
                        mapping["vod_pic_cols"].append(cols_lower[_alias])
                    break

            if not mapping.get("vod_id") and len(cols) > 0:
                mapping["vod_id"] = "vod_id" if "vod_id" in cols else ("id" if "id" in cols else cols[0])
            
            if not mapping.get("vod_name") and len(cols) > 1:
                mapping["vod_name"] = "vod_name" if "vod_name" in cols else ("title" if "title" in cols else cols[1])
            elif not mapping.get("vod_name") and len(cols) > 0:
                mapping["vod_name"] = cols[0]
                
            if not mapping.get("vod_play_url") and len(cols) > 2:
                mapping["vod_play_url"] = "play_url" if "play_url" in cols else ("vod_play_url" if "vod_play_url" in cols else cols[2])
            
            if not mapping.get("category_field"):
                cat_field = ""
                for f in ['type_name', 'vod_type_name', 'category', 'type', 'class']:
                    if f in cols_lower:
                        cat_field = cols_lower[f]
                        break
                if not cat_field:
                    for f in cols:
                        if 'type' in f.lower() or 'cat' in f.lower():
                            cat_field = f
                            break
                mapping['category_field'] = cat_field

            return {
                "table_name": target_table,
                "cat_table_name": target_cat_table if target_cat_table else target_table,
                "field_mapping": mapping
            }
        except Exception:
            return None

    # ==========================================================================
    # 📺 【3. 渲染逻辑 - 首页秒开】 屏蔽隐藏后缀.db
    # ==========================================================================
    def homeContent(self, filter):
        # 1.0.73 内嵌适配：单库模式首页直接呈现该库分类（跳过库列表层，tid 复用脚本路由）
        if getattr(self, "_single_db_key", ""):
            _key = self._single_db_key
            try:
                _res = self.categoryContent(_key, "1", filter, {})
                _items = _res.get("list", []) if isinstance(_res, dict) else []
                _classes = [{"type_id": it.get("vod_id", ""), "type_name": it.get("vod_name", "")} for it in _items if it.get("vod_id")]
                if _classes:
                    return {"class": _classes}
            except Exception:
                pass
            _info = self.databases.get(_key, {})
            return {"class": [{"type_id": _key, "type_name": _info.get("name", "数据库")}]}
        classes = []
        for key, info in self.databases.items():
            display_name = info["name"].replace(".db", "").replace(".DB", "")            
            classes.append({"type_id": key, "type_name": display_name})
            
        return {"class": classes}
        
    # ==========================================================================
    # ⚡ 【全量多层套娃路由探测过滤引擎】
    # ==========================================================================
    def categoryContent(self, tid, pg, filter, extend):
        parts = tid.split('$')
        db_key = parts[0]
        category_val = parts[1] if len(parts) > 1 else None
        
        # 🛡️ 多重路由物理路径解析守护
        db_path = None
        if db_key in self.databases:
            db_path = self.databases[db_key].get("path")
        if not db_path:
            try: db_path = base64.b64decode(db_key).decode() if len(db_key) > 32 else db_key
            except: db_path = db_key
        if db_path in self.databases:
            db_path = self.databases[db_path].get("path", db_path)

        conn = self._get_connection(db_path)
        if not conn: return {"list": []}
        
        auto = self._get_auto_mapping(conn)
        if not auto: 
            conn.close()
            return {"list": []}
        
        table, cat_table, m = auto["table_name"], auto["cat_table_name"], auto["field_mapping"]
        cursor = conn.cursor()
        vod_list = []

        # 🎯 【自然排序提取核心】：将文本切分为“文字”与“数字”，使数字按大小排序
        def _natural_sort_key(s):
            return [int(text) if text.isdigit() else text.lower() for text in re.split(r'(\d+)', str(s))]

        # 💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎
        # 👑 【特区拦截锁一：主路由直接切断】
        # 💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎
        cursor.execute(f"PRAGMA table_info(`{table}`)")
        all_cols = [str(r[1]) for r in cursor.fetchall()]
        
        if "actress_avatar" in all_cols or db_key.startswith("SP_ZONE_") or (category_val and "SP_" in category_val):
            result_sp = self._special_avatar_zone_category(conn, db_key, parts, pg, table, m, all_cols, db_path)
            conn.close()
            return result_sp
        # 💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎💎

        # 🚀🔴 【第一层：首次点击数据库，拉出全量一级大类】
        if category_val is None:
            has_valid_categories = False  # 🔓 建立分类检测锚点锁
            
            # 🎵 优先走多表内联翻译转换通道，将数字代码转义成真正的人类语言歌名/频道名
            if m.get("join_cat_table") and m.get("join_cat_id") and m.get("join_cat_name"):
                try:
                    sql_join = f"""
                        SELECT DISTINCT CAST(C.`{m['join_cat_name']}` AS TEXT) 
                        FROM `{table}` AS T 
                        INNER JOIN `{m['join_cat_table']}` AS C ON CAST(T.`{m['category_field']}` AS TEXT) = CAST(C.`{m['join_cat_id']}` AS TEXT)
                        WHERE C.`{m['join_cat_name']}` IS NOT NULL AND C.`{m['join_cat_name']}` != ''
                    """
                    cursor.execute(sql_join)
                    level1_set = set([str(r[0]).strip() for r in cursor.fetchall() if r[0]])
                    if level1_set:
                        has_valid_categories = True
                        sorted_level1 = sorted(list(level1_set), key=_natural_sort_key)
                        for r_dir in sorted_level1:
                            safe_route = base64.b64encode(r_dir.encode('utf-8', 'ignore')).decode()
                            vod_list.append({
                                "vod_id": f"{db_key}$LEVEL1_{safe_route}",
                                "vod_name": r_dir,
                                "vod_pic": self.DB_LOGO,
                                "vod_tag": "folder",
                                "vod_remarks": "进入查看"
                            })
                except: pass

            # 🛠️ 备用单表扫描原生分类通道（如果未建立跨表关联，或者关联未成功）
            if (not has_valid_categories or not vod_list) and m.get("category_field"):
                try:
                    sql_select_all = f"SELECT DISTINCT CAST(`{m['category_field']}` AS TEXT) FROM `{table}` WHERE `{m['category_field']}` IS NOT NULL AND `{m['category_field']}` != ''"
                    cursor.execute(sql_select_all)
                    rows = cursor.fetchall()
                    
                    unique_clean_check = set()
                    level1_set = set()
                    
                    for r in rows:
                        if not r[0]: continue
                        s_cat = str(r[0]).strip()
                        if not s_cat: continue
                        
                        unique_clean_check.add(s_cat.split("/")[0].strip() if '/' in s_cat else s_cat)
                        
                        l1_name = s_cat.split("/")[0].strip() if '/' in s_cat else s_cat
                        if l1_name: 
                            level1_set.add(l1_name)
                  
                    if len(unique_clean_check) > 1:
                        has_valid_categories = True
                    
                    if has_valid_categories and level1_set:
                        sorted_level1 = sorted(list(level1_set), key=_natural_sort_key)
                        for r_dir in sorted_level1:
                            safe_route = base64.b64encode(r_dir.encode('utf-8', 'ignore')).decode()
                            
                            final_show_name = r_dir
                            # 如果实在无法匹配且显示出来的还是纯数字分类，且包含了媒体标题，动态抽取首个字词包装
                            if final_show_name.isdigit() and m.get("vod_name"):
                                try:
                                    cursor.execute(f"SELECT `{m['vod_name']}` FROM `{table}` WHERE `{m['category_field']}` = ? LIMIT 1", (r_dir,))
                                    v_row = cursor.fetchone()
                                    if v_row and v_row[0]:
                                        # 截取歌曲名前4个字或者括号部分作为分类说明，防止跷跷板
                                        final_show_name = f"{r_dir} ({str(v_row[0])[:4]})"
                                except: pass
                            
                            if final_show_name.isdigit():
                                final_show_name = f"第{int(final_show_name):02d}分类"

                            vod_list.append({
                                "vod_id": f"{db_key}$LEVEL1_{safe_route}",
                                "vod_name": final_show_name,
                                "vod_pic": self._folder_pic(
                                    cursor, table, m,
                                    f"CAST(`{m['category_field']}` AS TEXT) = ? OR CAST(`{m['category_field']}` AS TEXT) LIKE ?",
                                    (r_dir, r_dir + "/%"), db_path),
                                "vod_tag": "folder",
                                "vod_remarks": "进入查看"
                            })
                except: pass

            # ⚙️ 保持原本的图片，绝不更换虚拟分片图片
            if not has_valid_categories or not vod_list:
                vod_list = []
                try:
                    cursor.execute(f"SELECT COUNT(*) FROM `{table}`")
                    total = cursor.fetchone()[0]
                except: total = 0
                for i in range(0, total, 500):
                    end_idx = min(i + 500, total)
                    current_chunk_pg = (i // 500) + 1
                    vod_list.append({
                        "vod_id": f"{db_key}$CHUNK_{i}",
                        "vod_name": f"本页 第{i+1}-{end_idx}条", 
                        "vod_pic": self._folder_pic(cursor, table, m, "rowid >= (SELECT rowid FROM `%s` ORDER BY rowid ASC LIMIT 1 OFFSET %d)" % (table, i), (), db_path),
                        "vod_tag": "folder",
                        "vod_remarks": f"第{current_chunk_pg}页/共{total}条" 
                    })
            conn.close()
            return {"page": 1, "pagecount": 1, "limit": 999, "list": vod_list}
         
        # 🚀🔴 【第二层：点击一级文件夹 -> 渲染二级文件夹 OR 直接渲染视频列表】
        if category_val.startswith("LEVEL1_"):
            raw_b64 = category_val.replace("LEVEL1_", "").strip()
            try: target_level1 = base64.b64decode(raw_b64).decode('utf-8', 'ignore').strip()
            except: target_level1 = raw_b64
            
            # 如果使用了联表翻译，target_level1 就是文本歌名。我们需要反向找回它的数字 ID 条件
            cat_id_condition = target_level1
            if m.get("join_cat_table") and m.get("join_cat_id") and m.get("join_cat_name"):
                try:
                    cursor.execute(f"SELECT `{m['join_cat_id']}` FROM `{m['join_cat_table']}` WHERE `{m['join_cat_name']}` = ? LIMIT 1", (target_level1,))
                    c_row = cursor.fetchone()
                    if c_row: cat_id_condition = str(c_row[0])
                except: pass

            try:
                sql_scan = f"SELECT DISTINCT CAST(`{m['category_field']}` AS TEXT) FROM `{table}` WHERE CAST(`{m['category_field']}` AS TEXT) LIKE ? OR CAST(`{m['category_field']}` AS TEXT) = ?"
                cursor.execute(sql_scan, (f"%{cat_id_condition}%", cat_id_condition))
                matched_rows = cursor.fetchall()
                
                sub_folders = set()
                for r in matched_rows:
                    if not r[0]: continue
                    s_cat = str(r[0]).strip()
                    if '/' in s_cat:
                        parts_path = [p.strip() for p in s_cat.split('/') if p.strip()]
                        if cat_id_condition in parts_path:
                            idx = parts_path.index(cat_id_condition)
                            if idx + 1 < len(parts_path): sub_folders.add(parts_path[idx + 1])

                if sub_folders:
                    sorted_sub = sorted(list(sub_folders), key=_natural_sort_key)
                    for sub_f in sorted_sub:
                        combine_str = f"{cat_id_condition}##SUB##{sub_f}"
                        safe_route = base64.b64encode(combine_str.encode('utf-8', 'ignore')).decode()
                        
                        final_sub_name = sub_f
                        if final_sub_name.isdigit():
                            final_sub_name = f"第{int(final_sub_name):02d}分类"
                        
                        display_parent = f"第{int(target_level1):02d}栏" if target_level1.isdigit() else target_level1
                        vod_list.append({
                            "vod_id": f"{db_key}$LEVEL2_{safe_route}",
                            "vod_name": final_sub_name,
                            "vod_pic": self._folder_pic(
                                cursor, table, m,
                                f"CAST(`{m['category_field']}` AS TEXT) LIKE ?",
                                (f"%{cat_id_condition}/{sub_f}%",), db_path),
                            "vod_tag": "folder",
                            "vod_remarks": f"[{display_parent}] 子栏目"
                        })
                    conn.close()
                    return {"page": 1, "pagecount": 1, "limit": 999, "list": vod_list}
            except: pass

            limit = 60
            offset = (int(pg) - 1) * limit
            f_id, f_name = m.get("vod_id") or "rowid", m.get("vod_name") or "rowid"
            f_pic, f_rem = self._pic_expr(m), m.get("vod_remarks") or "''"
            f_cnt = m.get("vod_content") or "''"

            try:
                # 配合自然语言歌名列表拉取
                sql = f"""
                    SELECT {f_id}, {f_name}, {f_pic}, {f_rem}, {f_cnt} 
                    FROM `{table}` 
                    WHERE CAST(`{m['category_field']}` AS TEXT) = ? OR CAST(`{m['category_field']}` AS TEXT) LIKE ? 
                    ORDER BY rowid ASC LIMIT ? OFFSET ?
                """
                cursor.execute(sql, (cat_id_condition, f"%{cat_id_condition}%", limit, offset))
                for row in cursor.fetchall():
                    vod_list.append({
                        "vod_id": f"{db_key}#ID#{row[0]}",
                        "vod_name": str(row[1]), 
                        "vod_pic": self._normalize_pic(row[2], db_path),
                        "vod_remarks": str(row[3]) if row[3] else "媒体文件",
                        "vod_content": str(row[4])
                    })
            except: pass
            finally: conn.close()
            return {"page": int(pg), "pagecount": int(pg)+1, "limit": limit, "list": vod_list}

        # 🚀🔴 【第三层：点击二级文件夹 -> 精准渲染最底层终极视频清单】
        if category_val.startswith("LEVEL2_"):
            raw_b64 = category_val.replace("LEVEL2_", "").strip()
            try: combine_de = base64.b64decode(raw_b64).decode('utf-8', 'ignore').strip()
            except: combine_de = raw_b64
            
            target_level1, _, target_level2 = combine_de.partition("##SUB##")
            
            limit = 60
            offset = (int(pg) - 1) * limit
            f_id, f_name = m.get("vod_id") or "rowid", m.get("vod_name") or "rowid"
            f_pic, f_rem = self._pic_expr(m), m.get("vod_remarks") or "''"
            f_cnt = m.get("vod_content") or "''"

            try:
                sql = f"""
                    SELECT {f_id}, {f_name}, {f_pic}, {f_rem}, {f_cnt} 
                    FROM `{table}` 
                    WHERE (CAST(`{m['category_field']}` AS TEXT) LIKE ? OR CAST(`{m['category_field']}` AS TEXT) = ?)
                      AND CAST(`{m['category_field']}` AS TEXT) LIKE ?
                    ORDER BY rowid ASC LIMIT ? OFFSET ?
                """
                cursor.execute(sql, (f"%{target_level1}%", target_level1, f"%{target_level2}%", limit, offset))
                for row in cursor.fetchall():
                    vod_list.append({
                        "vod_id": f"{db_key}#ID#{row[0]}",
                        "vod_name": str(row[1]), 
                        "vod_pic": self._normalize_pic(row[2], db_path),
                        "vod_remarks": str(row[3]) if row[3] else "媒体文件",
                        "vod_content": str(row[4])
                    })
            except: pass
            finally: conn.close()
            return {"page": int(pg), "pagecount": int(pg)+1, "limit": limit, "list": vod_list}

        # 🚀🔴 【第四层：无分类时的 Chunk 虚拟分片渲染】
        if category_val.startswith("CHUNK_"):
            limit = 60
            offset = (int(pg) - 1) * limit
            start_i = int(category_val.replace("CHUNK_", ""))
            f_id, f_name = m.get("vod_id") or "rowid", m.get("vod_name") or "rowid"
            f_pic, f_rem = self._pic_expr(m), m.get("vod_remarks") or "''"
            f_cnt = m.get("vod_content") or "''"
            try:
                sql = f"SELECT {f_id}, {f_name}, {f_pic}, {f_rem}, {f_cnt} FROM `{table}` ORDER BY rowid ASC LIMIT ? OFFSET ?"
                cursor.execute(sql, (limit, start_i + offset))
                for row in cursor.fetchall():
                    vod_list.append({
                        "vod_id": f"{db_key}#ID#{row[0]}",
                        "vod_name": str(row[1]), 
                        "vod_pic": self._normalize_pic(row[2], db_path),
                        "vod_remarks": str(row[3]) if row[3] else "媒体文件",
                        "vod_content": str(row[4])
                    })
            except: pass
            finally: conn.close()
            return {"page": int(pg), "pagecount": int(pg)+1, "limit": limit, "list": vod_list}

        conn.close()
        return {"list": []}

    # ==========================================================================
    # 💎💎💎 【头像区专属特区处理器】 彻底粉碎分片，点击图片直达全量节目清单
    # ==========================================================================
    def _special_avatar_zone_category(self, conn, db_key, parts, pg, table_name, mapping, all_cols, db_path=None):
        category_val = parts[1] if len(parts) > 1 else ""
        cache_key = f"tree_{db_key}"
        cursor = conn.cursor()

        # 1. 构造多级层级树与大名鼎鼎的 avatar_map 字典
        if cache_key not in self._db_cache:
            filter_field = "type_name" if "type_name" in all_cols else mapping.get("category_field")
            if not filter_field: filter_field = "type_name"
            
            try:
                cursor.execute(f"SELECT `{filter_field}`, COUNT(*) FROM `{table_name}` WHERE `{filter_field}` IS NOT NULL GROUP BY `{filter_field}`")
                raw_data = cursor.fetchall()
                type_counts = {str(row[0]): row[1] for row in raw_data}
            except: type_counts = {}

            avatar_map = {}
            if "actress_avatar" in all_cols:
                try:
                    cursor.execute(f"SELECT DISTINCT `{filter_field}`, `actress_avatar` FROM `{table_name}` WHERE `actress_avatar` IS NOT NULL AND `actress_avatar` != ''")
                    for row in cursor.fetchall():
                        avatar_map[str(row[0])] = str(row[1])
                except: pass

            self._db_cache[cache_key] = {
                "types": list(type_counts.keys()), "counts": type_counts,
                "field": filter_field, "avatar_map": avatar_map
            }

        db_data = self._db_cache[cache_key]
        all_vals = db_data["types"]
        all_counts = db_data["counts"]
        avatar_map = db_data["avatar_map"]
        filter_field = db_data["field"]

        # 处理特区内部多级目录面包屑
        curr_path = ""
        if category_val.startswith("SP_PATH_"):
            try: curr_path = base64.b64decode(category_val.replace("SP_PATH_", "")).decode('utf-8', 'ignore')
            except: curr_path = category_val
        elif category_val.startswith("SP_CHUNK_"):
            # 兼容老路由字段，反解出实际路径
            chunk_parts = category_val.split("_")
            try: curr_path = base64.b64decode(chunk_parts[2]).decode('utf-8', 'ignore')
            except: pass
            if curr_path == "EMPTY": curr_path = ""

        # 解析子分类层
        sub_dirs_info = {}
        for val in all_vals:
            count = all_counts.get(val, 0)
            if curr_path == "":
                d = val.split('/')[0]
                sub_dirs_info[d] = sub_dirs_info.get(d, 0) + count
            elif val.startswith(curr_path + "/"):
                suffix = val[len(curr_path):].lstrip('/')
                if suffix:
                    d = f"{curr_path}/{suffix.split('/')[0]}"
                    sub_dirs_info[d] = sub_dirs_info.get(d, 0) + count

        limit = 60
        offset = (int(pg) - 1) * limit

        # 🚀🎯 【核心粉碎锁】：检测到点击的是图片分类节点且无下级目录时，直接暴力出货拉取列表！
        # 彻底砍掉任何多于500条返回虚拟分片的逻辑，把它完全独立在一边！
        if not sub_dirs_info or category_val.startswith("SP_CHUNK_"):
            start_offset = offset
            if category_val.startswith("SP_CHUNK_"):
                chunk_parts = category_val.split("_")
                try: start_offset = int(chunk_parts[-1]) + offset
                except: pass

            f_id, f_name = mapping.get("vod_id") or "rowid", mapping.get("vod_name") or "rowid"
            f_pic, f_rem = self._pic_expr(mapping), mapping.get("vod_remarks") or "''"
            f_cnt = mapping.get("vod_content") or "''"
            
            vod_list = []
            try:
                if curr_path:
                    sql = f"SELECT {f_id}, {f_name}, {f_pic}, {f_rem}, {f_cnt} FROM `{table_name}` WHERE `{filter_field}` = ? LIMIT ? OFFSET ?"
                    cursor.execute(sql, (curr_path, limit, start_offset))
                else:
                    sql = f"SELECT {f_id}, {f_name}, {f_pic}, {f_rem}, {f_cnt} FROM `{table_name}` LIMIT ? OFFSET ?"
                    cursor.execute(sql, (limit, start_offset))
                
                for row in cursor.fetchall():
                    pic_url = self._normalize_pic(row[2], db_path) or self._normalize_pic(avatar_map.get(curr_path), db_path)
                    vod_list.append({
                        "vod_id": f"{db_key}#ID#{row[0]}",
                        "vod_name": str(row[1]),
                        "vod_pic": pic_url,
                        "vod_remarks": str(row[3]) if row[3] else "媒体文件",
                        "vod_content": str(row[4])
                    })
            except: pass
            return {"page": int(pg), "pagecount": int(pg) + 1, "limit": limit, "list": vod_list}

        # 🚀 渲染树状文件夹目录层级（优先加载完美的头像）
        sorted_dirs = sorted(sub_dirs_info.keys(), key=lambda d: (-sub_dirs_info[d], d))
        paged_dirs = sorted_dirs[offset : offset + limit]
        
        vod_list = []
        for d in paged_dirs:
            display_name = d.split('/')[-1]
            num = sub_dirs_info[d]
            # 💎 核心无损读取：优先从 avatar_map 匹配真正的远程网络大图头像
            pic = (self._normalize_pic(avatar_map.get(d), db_path)
                   or self._normalize_pic(avatar_map.get(curr_path + "/" + d if curr_path else d), db_path)
                   or self.DB_LOGO)
            
            safe_p = base64.b64encode(d.encode('utf-8', 'ignore')).decode()
            vod_list.append({
                "vod_id": f"{db_key}$SP_PATH_{safe_p}",
                "vod_name": f"{display_name} ({num})",
                "vod_pic": pic,
                "vod_tag": "folder",
                "vod_remarks": "专属特区"
            })
        return {"page": int(pg), "pagecount": int(pg) + 1, "limit": limit, "list": vod_list}

    def clean_vod_url(self, raw_url):
        if not raw_url or not isinstance(raw_url, str):
            return ""
        clean_url = raw_url.split("$")[-1].split("|")[0]
        for ext in [".m3u8", ".mp4", ".mkv", ".m4v"]:
            pos = clean_url.lower().find(ext)
            if pos != -1:
                clean_url = clean_url[:pos + len(ext)]
                break
        if "&" in clean_url and ".m3u" not in clean_url.lower():
             clean_url = clean_url.split("&")[0]
        return clean_url.strip()


    # ==========================================================================
    # 【4. 详情页渲染】 增量无损加速版
    # ==========================================================================
    def detailContent(self, ids):
        mid_full = ids[0]
        
        # =================【核心雷达：九宫格分类点击拦截中转站】=================
        # 🚀🔴 [特区专属拦截修正锁]：如果检测到包含 SP_ 特区路径，直接提取当前页数，强行定向扔给 categoryContent 执行无损特区渲染
        if "SP_" in mid_full:
            current_pg = "1"
            if hasattr(self, 'cur_page') and self.cur_page:
                current_pg = str(self.cur_page)
            res = self.categoryContent(mid_full, current_pg, None, None)
            return {"list": res.get("list", [])} if isinstance(res, dict) else {"list": []}

        if "LEVEL1_" in mid_full or "LEVEL2_" in mid_full or "CHUNK_" in mid_full or "#CAT#" in mid_full:
            current_pg = "1"
            if hasattr(self, 'cur_page') and self.cur_page:
                current_pg = str(self.cur_page)
                
            res = self.categoryContent(mid_full, current_pg, None, None)
            
            if isinstance(res, dict) and "list" in res:
                out_res = {"list": res.get("list", [])}
                if "page" in res: out_res["page"] = res["page"]
                if "pagecount" in res: out_res["pagecount"] = res["pagecount"]
                if "limit" in res: out_res["limit"] = res["limit"]
                return out_res
            return {"list": res.get("list", [])} if isinstance(res, dict) else {"list": []}
        # ===================================================================
        
        # 1. 外部网络直链绿色通道 - 瞬间秒开
        if mid_full.startswith("http"):
            return {
                "list": [{
                    "vod_id": mid_full, "vod_name": "网络视频预览", "vod_remarks": "直链播放",
                    "vod_content": f"📍 外部链接: {mid_full}", "vod_play_from": "直链", "vod_play_url": mid_full
                }]
            }

        # 2. 高频内存高阶缓存拦截 - 0毫秒返回
        if mid_full in self._query_cache:
            return {"list": [self._query_cache[mid_full]]}

        if "#ID#" in mid_full:
            db_key, _, real_id = mid_full.partition("#ID#")
        else:
            parts_fallback = mid_full.split('$')
            db_key = parts_fallback[0]
            real_id = parts_fallback[-1]

        try: db_path = base64.b64decode(db_key).decode('utf-8', 'ignore') if len(db_key) > 32 else db_key
        except: db_path = db_key
        
        db_info = self.databases.get(db_key, {})
        if not db_info and db_path in self.databases:
             db_info = self.databases[db_path]
        
        actual_path = db_info.get("path", db_path)
        conn = self._get_connection(actual_path)
        if not conn: return {"list": [{"vod_name": "数据库连接失败"}]}
        
        try:
            if not hasattr(self, '_table_meta_cache'):
                self._table_meta_cache = {}
            if not hasattr(self, '_db_total_cache'):
                self._db_total_cache = {}

            if actual_path in self._table_meta_cache:
                auto_info = self._table_meta_cache[actual_path]
            else:
                auto_info = self._get_auto_mapping(conn)
                if auto_info:
                    self._table_meta_cache[actual_path] = auto_info

            main_cfg = db_info.get("tables", {}).get("main", {})
            table_name = main_cfg.get("table_name") or auto_info["table_name"]
            mapping = main_cfg.get("field_mapping") or auto_info["field_mapping"]

            conn.row_factory = sqlite3.Row 
            cursor = conn.cursor()
            id_col = mapping.get("vod_id") or "rowid"
            
            cursor.execute(f"SELECT * FROM `{table_name}` WHERE `{id_col}` = ?", (real_id,))
            row = cursor.fetchone()
            if not row: return {"list": []}

            def get_raw_field(m_key):
                col = mapping.get(m_key)
                if col and col in row.keys() and row[col] is not None:
                    return str(row[col]).strip()
                return ""

            def get_pic_field():
                for col in (mapping.get("vod_pic_cols")
                            or ([mapping["vod_pic"]] if mapping.get("vod_pic") else [])):
                    if col in row.keys() and row[col] is not None and str(row[col]).strip():
                        pic = self._normalize_pic(row[col], actual_path)
                        if pic:
                            return pic
                return ""

            raw_play_url = get_raw_field("vod_play_url").replace(r'\/', '/')
            
            final_from_list = []
            final_url_list = []
            
            sources = raw_play_url.split('$$$')
            for idx, s_content in enumerate(sources):
                s_strip = s_content.strip()
                if not s_strip or s_strip.lower() == 'no': continue
                
                episodes = s_strip.split('#')
                clean_episodes = []
                for ep in episodes:
                    if not ep.strip(): continue
                    if '$' in ep:
                        parts = ep.split('$')
                        e_name = parts[0].strip()
                        e_url = parts[1].strip()
                        if '%' in e_url or '\\' in e_url:
                            e_url = re.sub(r'[^a-zA-Z0-9\.\:\/\-\_\=\&\?\%\#]', '', e_url)
                        if e_url: clean_episodes.append(f"{e_name}${e_url}")
                    else:
                        found_url = re.search(r'https?://[a-zA-Z0-9\.\:\/\-\_\=\&\?\%\#]+', ep)
                        if found_url: clean_episodes.append(f"播放${found_url.group().strip()}")
                
                if clean_episodes:
                    final_from_list.append(f"线路{idx + 1}")
                    final_url_list.append("#".join(clean_episodes))

            if actual_path in self._db_total_cache:
                db_total = self._db_total_cache[actual_path]
            else:
                try:
                    cursor.execute(f"SELECT COUNT(*) FROM `{table_name}`")
                    db_total = cursor.fetchone()[0]
                    self._db_total_cache[actual_path] = db_total
                except: 
                    db_total = "N/A"

            vod = {
                "vod_id": mid_full, 
                "vod_name": get_raw_field("vod_name") or "未知",
                "vod_pic": get_pic_field(),
                "vod_actor": get_raw_field("vod_actor") or "主演暂无",
                "vod_director": get_raw_field("vod_director") or "导演暂无",
                "vod_remarks": get_raw_field("vod_remarks") or "详情",
                "vod_area": get_raw_field("vod_area") or "其他", 
                "vod_year": get_raw_field("vod_year") or "",
                "vod_content": f"【详情】: {get_raw_field('vod_content')}\n📊 本库内影片: {db_total}条\n📍 存储路径: {actual_path}",
                "vod_play_from": "$$$".join(final_from_list) if final_from_list else "无线路",
                "vod_play_url": "$$$".join(final_url_list) if final_url_list else "无链接"
            }
            if len(self._query_cache) > 30: self._query_cache.clear()
            self._query_cache[mid_full] = vod
            return {"list": [vod]}
        except: return {"list": [{"vod_name": "解析失败"}]}
        finally: conn.close()
                
    # ==================== 播放内容 ====================
    def playerContent(self, flag, id, vipFlags):
        playurl = id.split("|")[0]
        if hasattr(self, 'clean_vod_url'):
            playurl = self.clean_vod_url(playurl)

        headers = {
            "User-Agent": "Dalvik/2.1.0 (Linux; U; Android 9; MIbox PRO Build/PI)"
        }

        if playurl.strip().lower().endswith('.m3u8'):
            try:
                from urllib.parse import urlparse
                parsed = urlparse(playurl)
                referer = f"{parsed.scheme}://{parsed.netloc}/"
                headers["Referer"] = referer
            except:
                pass

        return {
            "parse": 0, 
            "url": playurl, 
            "header": headers
        }
        
    # ==================== 搜索 ====================
    def searchContent(self, key, quick, pg="1"):
        search_list = []
        limit = 30  
        for db_key, db_info in self.databases.items():
            if db_info.get("valid") == 0: continue
            conn = self._get_connection(db_info.get("path"))
            if not conn: continue
            try:
                auto_info = self._get_auto_mapping(conn)
                if not auto_info: continue
                table_name = auto_info["table_name"]
                mapping = auto_info["field_mapping"]
                
                title_field = mapping.get("vod_name")
                if not title_field: continue

                cursor = conn.cursor()
                sql = f"SELECT {mapping.get('vod_id') or 'rowid'}, {title_field}, {self._pic_expr(mapping)}, {mapping.get('vod_remarks') or chr(39)+chr(39)} FROM `{table_name}` WHERE `{title_field}` LIKE ? LIMIT {limit}"
                cursor.execute(sql, (f"%{key}%",))
                
                clean_db_name = db_info.get('name', db_key).replace(".db", "").replace(".DB", "")
                for row in cursor.fetchall():
                    search_list.append({
                        "vod_id": f"{db_key}#ID#{row[0]}", "vod_name": f"[{clean_db_name}] {row[1]}", 
                        "vod_pic": self._normalize_pic(row[2], db_info.get("path")), "vod_remarks": str(row[3])
                    })
            except: pass
            finally: conn.close()
        return {"list": search_list, "page": pg}