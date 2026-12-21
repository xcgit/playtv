# -*- coding: utf-8 -*-
"""
投影仪软件管理助手 (Projector Assistant)
=========================================
一台设备（Android 投影仪 / 电视盒子 / 树莓派 / PC）运行本脚本，
手机连同一 WiFi 后用浏览器扫码或输入地址即可：
  · 上传 / 下载 / 管理文件（APK、文档、图片、视频…）
  · 一键把 APK 安装到投影仪
  · 查看 / 卸载已安装应用
  · 复制访问地址、扫码分享、查看存储占用

依赖：pip install fastapi uvicorn
可选：pip install "qrcode[pil]"   （装了才有二维码，没装自动降级为纯文字）
运行：python projector_assistant.py
访问：手机浏览器打开 http://<设备IP>:8899
"""

import os
import io
import sys
import time
import base64
import socket
import shutil
import mimetypes
import subprocess
from pathlib import Path

from fastapi import FastAPI, UploadFile, File, HTTPException, Request
from fastapi.responses import HTMLResponse, FileResponse, JSONResponse
import uvicorn

# ----------------------------- 配置 -----------------------------
BASE_DIR = Path(__file__).resolve().parent
UPLOAD_DIR = BASE_DIR / "uploads"
UPLOAD_DIR.mkdir(parents=True, exist_ok=True)

PORT = int(os.environ.get("PROJECTOR_PORT", "8899"))
DEVICE_NAME = os.environ.get("PROJECTOR_NAME", "客厅投影仪")

# ----------------------------- 可选二维码 -----------------------------
try:
    import qrcode as _qrcode

    def make_qr(text):
        img = _qrcode.make(text, box_size=6, border=2)
        buf = io.BytesIO()
        img.save(buf, format="PNG")
        return "data:image/png;base64," + base64.b64encode(buf.getvalue()).decode()
except Exception:
    def make_qr(text):
        return None


# ----------------------------- 工具函数 -----------------------------
def is_android():
    return ("ANDROID_ROOT" in os.environ) or Path("/system/bin/pm").exists()


def safe_name(name):
    """防止路径穿越，只取文件名部分。"""
    name = (name or "unnamed").replace("\\", "/")
    return Path(name).name or "unnamed"


def get_lan_ip():
    """获取本机局域网 IP（用于生成手机可访问地址）。"""
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        try:
            return socket.gethostbyname(socket.gethostname())
        except Exception:
            return "127.0.0.1"


def human_size(n):
    n = float(n)
    for unit in ["B", "KB", "MB", "GB", "TB"]:
        if n < 1024 or unit == "TB":
            return f"{n:.0f}{unit}" if unit == "B" else f"{n:.1f}{unit}"
        n /= 1024


def fmt_time(ts):
    return time.strftime("%m-%d %H:%M", time.localtime(ts))


def disk_info():
    t, u, f = shutil.disk_usage(str(UPLOAD_DIR))
    return {"total": human_size(t), "used": human_size(u), "free": human_size(f)}


def run_cmd(cmd, timeout=180):
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        return r.returncode == 0, ((r.stdout or "") + (r.stderr or "")).strip()
    except Exception as e:
        return False, str(e)


def file_icon(name):
    e = (name.rsplit(".", 1)[-1] if "." in name else "").lower()
    if e == "apk":
        return "📦"
    if e in ("mp4", "mkv", "avi", "mov", "webm", "flv"):
        return "🎬"
    if e in ("jpg", "jpeg", "png", "gif", "webp", "bmp"):
        return "🖼️"
    if e in ("mp3", "wav", "flac", "aac", "m4a"):
        return "🎵"
    if e == "pdf":
        return "📕"
    if e in ("doc", "docx"):
        return "📘"
    if e in ("xls", "xlsx", "csv"):
        return "📗"
    if e in ("zip", "rar", "7z", "tar", "gz"):
        return "🗜️"
    if e in ("txt", "md", "log", "json"):
        return "📄"
    return "📎"


# ----------------------------- FastAPI -----------------------------
app = FastAPI(title="投影仪软件管理助手")


@app.get("/api/info")
def api_info(request: Request):
    ip = get_lan_ip()
    url = f"http://{ip}:{PORT}"
    return {
        "device": DEVICE_NAME,
        "ip": ip,
        "port": PORT,
        "url": url,
        "qrcode": make_qr(url),
        "android": is_android(),
        "platform": "Android" if is_android() else sys.platform,
        "storage": disk_info(),
    }


@app.post("/api/upload")
async def api_upload(file: UploadFile = File(...)):
    name = safe_name(file.filename)
    target = UPLOAD_DIR / name
    if target.exists():
        stem, suf = (target.stem, target.suffix)
        name = f"{stem}_{int(time.time())}{suf}"
        target = UPLOAD_DIR / name
    written = 0
    with open(target, "wb") as f:
        while True:
            chunk = await file.read(1024 * 1024)
            if not chunk:
                break
            f.write(chunk)
            written += len(chunk)
    await file.close()
    return {"ok": True, "name": name, "size": written}


@app.get("/api/files")
def api_files():
    items = []
    for p in UPLOAD_DIR.iterdir():
        if not p.is_file():
            continue
        st = p.stat()
        items.append(
            {
                "name": p.name,
                "size": human_size(st.st_size),
                "mtime": fmt_time(st.st_mtime),
                "_ts": st.st_mtime,
                "is_apk": p.suffix.lower() == ".apk",
                "icon": file_icon(p.name),
            }
        )
    items.sort(key=lambda x: x["_ts"], reverse=True)
    for it in items:
        it.pop("_ts", None)
    return items


@app.get("/api/download/{name}")
def api_download(name: str):
    p = UPLOAD_DIR / safe_name(name)
    if not p.is_file():
        raise HTTPException(404, "文件不存在")
    media = mimetypes.guess_type(p.name)[0] or "application/octet-stream"
    return FileResponse(str(p), filename=p.name, media_type=media)


@app.delete("/api/files/{name}")
def api_delete(name: str):
    p = UPLOAD_DIR / safe_name(name)
    if not p.is_file():
        raise HTTPException(404, "文件不存在")
    p.unlink()
    return {"ok": True}


@app.post("/api/install/{name}")
def api_install(name: str):
    p = UPLOAD_DIR / safe_name(name)
    if not p.is_file():
        raise HTTPException(404, "文件不存在")
    if p.suffix.lower() != ".apk":
        raise HTTPException(400, "仅支持安装 APK 文件")
    if not is_android():
        return {
            "ok": False,
            "msg": "当前环境不是 Android 投影仪，无法直接安装 APK。文件已上传，可在投影仪文件管理器中打开安装。",
        }
    ok, out = run_cmd(["pm", "install", "-r", str(p)])
    return {"ok": ok, "msg": out[-1500:] if out else ("安装成功" if ok else "安装失败")}


@app.get("/api/apps")
def api_apps():
    if not is_android():
        return []
    ok, out = run_cmd(["pm", "list", "packages", "-3"])
    pkgs = []
    for line in out.splitlines():
        if line.startswith("package:"):
            pkg = line.split(":", 1)[1].strip()
            if pkg:
                pkgs.append(pkg)
    return [{"package": p} for p in sorted(pkgs)]


@app.post("/api/uninstall/{pkg:path}")
def api_uninstall(pkg: str):
    if not is_android():
        return {"ok": False, "msg": "当前环境不是 Android，无法卸载应用"}
    ok, out = run_cmd(["pm", "uninstall", pkg])
    return {"ok": ok, "msg": out[-1000:] if out else ("卸载成功" if ok else "卸载失败")}


# ----------------------------- 手机端界面 -----------------------------
HTML = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no, viewport-fit=cover">
<meta name="theme-color" content="#4F46E5">
<title>投影仪助手</title>
<style>
:root{
  --primary:#4F46E5; --primary2:#7C3AED; --bg:#F4F5FA; --card:#FFFFFF;
  --text:#1F2430; --muted:#8B93A7; --line:#E9ECF3; --ok:#10B981;
  --danger:#EF4444; --shadow:0 2px 10px rgba(31,36,48,.06);
}
*{box-sizing:border-box;margin:0;padding:0;-webkit-tap-highlight-color:transparent}
body{font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC","Microsoft YaHei",sans-serif;background:var(--bg);color:var(--text);font-size:15px;line-height:1.5}
.app{max-width:640px;margin:0 auto;min-height:100vh;padding-bottom:76px}
.hdr{background:linear-gradient(135deg,#4F46E5,#7C3AED);color:#fff;padding:22px 18px 28px;border-radius:0 0 26px 26px;box-shadow:0 8px 26px rgba(79,70,229,.28)}
.hdr-top{display:flex;justify-content:space-between;align-items:center}
.hdr h1{font-size:22px;font-weight:800;letter-spacing:.5px}
.hdr p{font-size:13px;opacity:.85;margin-top:3px}
.hdr-icon{font-size:38px;filter:drop-shadow(0 2px 4px rgba(0,0,0,.2))}
.addr-card{margin-top:18px;background:rgba(255,255,255,.16);border:1px solid rgba(255,255,255,.28);border-radius:16px;padding:14px;display:flex;align-items:center;gap:12px;flex-wrap:wrap}
.addr-left{flex:1;min-width:140px}
.addr-label{font-size:12px;opacity:.85}
.addr-url{font-size:15px;font-weight:800;margin-top:2px;word-break:break-all;letter-spacing:.2px}
.btn-copy{background:#fff;color:var(--primary);border:none;border-radius:10px;padding:8px 11px;font-weight:700;font-size:12px;cursor:pointer;white-space:nowrap}
.btn-copy:active{transform:scale(.95)}
.qr-wrap{width:68px;height:68px;background:#fff;border-radius:10px;padding:4px;display:flex;align-items:center;justify-content:center;flex:none}
.qr-wrap:empty{display:none}
.qr-wrap img{width:100%;height:100%;image-rendering:pixelated}
.tab-page{display:none;animation:fade .2s ease}
.tab-page.active{display:block}
@keyframes fade{from{opacity:0;transform:translateY(4px)}to{opacity:1;transform:none}}
.upload-zone{background:var(--card);border:2px dashed #C7D2FE;border-radius:18px;padding:30px 18px;text-align:center;margin:18px 16px;cursor:pointer;transition:.15s}
.upload-zone:active{transform:scale(.98);background:#EEF2FF}
.upload-icon{font-size:44px}
.upload-title{font-weight:800;font-size:17px;margin-top:6px}
.upload-sub{font-size:12px;color:var(--muted);margin-top:5px}
.up-item{background:var(--card);border-radius:12px;padding:12px;margin:0 16px 10px;box-shadow:var(--shadow)}
.up-row{display:flex;justify-content:space-between;font-size:13px;margin-bottom:7px;gap:8px}
.up-name{font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:1}
.up-pct{color:var(--primary);font-weight:800;white-space:nowrap}
.up-bar{height:6px;background:var(--line);border-radius:4px;overflow:hidden}
.up-fill{height:100%;width:0;background:linear-gradient(90deg,#4F46E5,#7C3AED);transition:width .15s}
.quick-stats{display:flex;gap:10px;margin:14px 16px}
.stat{flex:1;background:var(--card);border-radius:12px;padding:12px 8px;text-align:center;box-shadow:var(--shadow)}
.stat-v{font-size:16px;font-weight:800;color:var(--primary)}
.stat-l{font-size:11px;color:var(--muted);margin-top:3px}
.section-head{display:flex;justify-content:space-between;align-items:center;padding:18px 16px 8px}
.section-head h2{font-size:17px;font-weight:800}
.section-head button{border:none;background:#fff;border-radius:9px;padding:6px 12px;font-size:13px;color:var(--primary);box-shadow:var(--shadow);cursor:pointer;font-weight:600}
.file-card{background:var(--card);border-radius:14px;padding:12px;margin:0 16px 10px;display:flex;align-items:center;gap:10px;box-shadow:var(--shadow)}
.file-icon{font-size:28px;width:38px;text-align:center;flex:none}
.file-main{flex:1;min-width:0}
.file-name{font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.file-meta{font-size:12px;color:var(--muted);margin-top:3px}
.file-ops{display:flex;flex-direction:column;gap:5px;flex:none}
.op{font-size:12px;padding:5px 10px;border:1px solid var(--line);background:#fff;border-radius:8px;cursor:pointer;color:var(--text);font-weight:600;min-width:52px}
.op.install{background:var(--primary);color:#fff;border-color:var(--primary)}
.op.danger{color:var(--danger);border-color:#FECACA}
.op:active{transform:scale(.94)}
.app-card{background:var(--card);border-radius:14px;padding:14px 16px;margin:0 16px 10px;display:flex;align-items:center;gap:12px;box-shadow:var(--shadow)}
.app-ic{font-size:24px;flex:none}
.app-pkg{flex:1;min-width:0;font-size:13px;word-break:break-all;color:#4B5563}
.empty{text-align:center;color:var(--muted);padding:46px 16px;font-size:14px}
.info-card,.help-card{background:var(--card);border-radius:14px;padding:16px;margin:12px 16px;box-shadow:var(--shadow)}
.info-card h3,.help-card h3{font-size:15px;font-weight:800;margin-bottom:10px}
.info-row{display:flex;justify-content:space-between;font-size:13px;padding:7px 0;border-bottom:1px solid var(--line)}
.info-row:last-child{border-bottom:none}
.info-row span:last-child{color:var(--muted);font-weight:600}
.help-card ol{padding-left:20px;font-size:13px;color:#4B5563}
.help-card li{margin-bottom:9px}
.help-card code{background:#F3F4F6;padding:2px 6px;border-radius:4px;font-size:12px;word-break:break-all;color:#4F46E5}
.tabbar{position:fixed;bottom:0;left:0;right:0;max-width:640px;margin:0 auto;background:#fff;border-top:1px solid var(--line);display:flex;height:66px;z-index:50;box-shadow:0 -2px 14px rgba(0,0,0,.05);padding-bottom:env(safe-area-inset-bottom)}
.tab{flex:1;border:none;background:none;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:2px;font-size:11px;color:var(--muted);cursor:pointer}
.tab span{font-size:21px;line-height:1}
.tab.active{color:var(--primary);font-weight:800}
#toast{position:fixed;bottom:84px;left:50%;transform:translateX(-50%) translateY(20px);background:rgba(31,36,48,.94);color:#fff;padding:11px 18px;border-radius:11px;font-size:14px;max-width:88%;text-align:center;opacity:0;pointer-events:none;transition:.25s;z-index:100;line-height:1.5}
#toast.show{opacity:1;transform:translateX(-50%) translateY(0)}
</style>
</head>
<body>
<div class="app">
  <header class="hdr">
    <div class="hdr-top">
      <div><h1>投影仪助手</h1><p id="deviceName">投影仪</p></div>
      <div class="hdr-icon">📽️</div>
    </div>
    <div class="addr-card">
      <div class="addr-left">
        <div class="addr-label">手机访问地址（同一 WiFi）</div>
        <div class="addr-url" id="addrUrl">正在获取…</div>
      </div>
      <button class="btn-copy" id="btnCopy">复制</button>
      <div class="qr-wrap" id="qrWrap"></div>
    </div>
  </header>

  <main>
    <!-- 首页 -->
    <section id="tab-home" class="tab-page active">
      <div class="upload-zone" id="uploadZone">
        <div class="upload-icon">📤</div>
        <div class="upload-title">点击选择文件</div>
        <div class="upload-sub">APK / 文档 / 图片 / 视频，可多选 · 上传后可一键安装</div>
      </div>
      <input type="file" id="fileInput" multiple hidden>
      <div id="uploadList"></div>
      <div class="quick-stats" id="quickStats"></div>
    </section>

    <!-- 文件 -->
    <section id="tab-files" class="tab-page">
      <div class="section-head"><h2>文件管理</h2><button data-act="refresh-files">🔄 刷新</button></div>
      <div id="fileList"><div class="empty">加载中…</div></div>
    </section>

    <!-- 应用 -->
    <section id="tab-apps" class="tab-page">
      <div class="section-head"><h2>应用管理</h2><button data-act="refresh-apps">🔄 刷新</button></div>
      <div id="appList"><div class="empty">加载中…</div></div>
    </section>

    <!-- 我的 -->
    <section id="tab-me" class="tab-page">
      <div class="info-card">
        <h3>设备信息</h3>
        <div id="infoRows"></div>
      </div>
      <div class="help-card">
        <h3>使用说明</h3>
        <ol>
          <li>手机与投影仪连接<strong>同一个 WiFi</strong>。</li>
          <li>手机浏览器打开上方地址（或扫码）。</li>
          <li>在首页点「选择文件」上传 APK 或任意文件。</li>
          <li>到「文件管理」找到 APK，点<strong>安装</strong>，在投影仪上确认即可。</li>
          <li>「应用管理」可查看 / 卸载已安装应用（需 Android 环境）。</li>
        </ol>
      </div>
      <div class="help-card">
        <h3>部署说明（在投影仪上执行一次）</h3>
        <ol>
          <li>Android 投影仪：安装 <code>Termux</code>，执行 <code>pkg install python</code> 与 <code>pip install fastapi uvicorn</code>。</li>
          <li>把本脚本拷入设备，运行 <code>python projector_assistant.py</code>。</li>
          <li>PC / 树莓派 / NAS：同样 <code>pip install fastapi uvicorn</code> 后运行脚本。</li>
          <li>可选装二维码依赖 <code>pip install "qrcode[pil]"</code>，不装则只显示文字地址。</li>
          <li>修改端口：<code>PROJECTOR_PORT=9000 python projector_assistant.py</code>。</li>
        </ol>
      </div>
    </section>
  </main>

  <nav class="tabbar">
    <button class="tab active" data-tab="home"><span>🏠</span>首页</button>
    <button class="tab" data-tab="files"><span>📁</span>文件</button>
    <button class="tab" data-tab="apps"><span>📦</span>应用</button>
    <button class="tab" data-tab="me"><span>👤</span>我的</button>
  </nav>
</div>
<div id="toast"></div>

<script>
const S = { info:null, files:[], apps:[] };
const $ = id => document.getElementById(id);

function esc(s){ return String(s).replace(/[&<>"']/g, c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c])); }
function toast(msg){ const t=$('toast'); t.textContent=msg; t.className='show'; clearTimeout(t._t); t._t=setTimeout(()=>t.className='',3200); }

async function api(method,url,body){
  const opt={method,headers:{}};
  if(body!==undefined){ opt.headers['Content-Type']='application/json'; opt.body=JSON.stringify(body); }
  const resp=await fetch(url,opt);
  let data;
  try{ data=await resp.json(); }catch(e){ data={}; }
  if(!resp.ok) throw new Error(data.detail||data.msg||'请求失败');
  return data;
}

async function init(){
  try{
    S.info = await api('GET','/api/info');
    $('deviceName').textContent = S.info.device;
    $('addrUrl').textContent = S.info.url;
    if(S.info.qrcode) $('qrWrap').innerHTML = '<img src="'+S.info.qrcode+'" alt="扫码访问">';
    const st=S.info.storage;
    $('infoRows').innerHTML =
      '<div class="info-row"><span>设备名称</span><span>'+esc(S.info.device)+'</span></div>'+
      '<div class="info-row"><span>系统平台</span><span>'+esc(S.info.platform)+'</span></div>'+
      '<div class="info-row"><span>局域网 IP</span><span>'+esc(S.info.ip)+'</span></div>'+
      '<div class="info-row"><span>服务端口</span><span>'+S.info.port+'</span></div>'+
      '<div class="info-row"><span>可用空间</span><span>'+esc(st.free)+' / '+esc(st.total)+'</span></div>';
    $('quickStats').innerHTML =
      '<div class="stat"><div class="stat-v">'+esc(st.free)+'</div><div class="stat-l">可用空间</div></div>'+
      '<div class="stat"><div class="stat-v" id="statFiles">0</div><div class="stat-l">文件数</div></div>'+
      '<div class="stat"><div class="stat-v" id="statApps">0</div><div class="stat-l">应用数</div></div>';
    api('GET','/api/apps').then(a=>{ S.apps=a; if($('statApps')) $('statApps').textContent=a.length; }).catch(()=>{});
  }catch(e){ toast('获取设备信息失败：'+e.message); }
  loadFiles();
}

async function loadFiles(){
  try{
    S.files = await api('GET','/api/files');
    if($('statFiles')) $('statFiles').textContent=S.files.length;
    renderFiles();
  }catch(e){ $('fileList').innerHTML='<div class="empty">加载失败：'+esc(e.message)+'</div>'; }
}

function renderFiles(){
  const box=$('fileList');
  if(!S.files.length){ box.innerHTML='<div class="empty">📂 暂无文件，去首页上传吧</div>'; return; }
  box.innerHTML = S.files.map(f=>{
    const ops = (f.is_apk?'<button class="op install" data-act="install" data-name="'+esc(f.name)+'">安装</button>':'')+
      '<button class="op" data-act="download" data-name="'+esc(f.name)+'">下载</button>'+
      '<button class="op danger" data-act="delete" data-name="'+esc(f.name)+'">删除</button>';
    return '<div class="file-card"><div class="file-icon">'+f.icon+'</div>'+
      '<div class="file-main"><div class="file-name" title="'+esc(f.name)+'">'+esc(f.name)+'</div>'+
      '<div class="file-meta">'+esc(f.size)+' · '+esc(f.mtime)+'</div></div>'+
      '<div class="file-ops">'+ops+'</div></div>';
  }).join('');
}

async function loadApps(){
  const box=$('appList');
  box.innerHTML='<div class="empty">加载中…</div>';
  try{
    S.apps = await api('GET','/api/apps');
    if(!S.apps.length){
      box.innerHTML = S.info && !S.info.android
        ? '<div class="empty">当前非 Android 环境，无法读取应用列表。<br>在 Android 投影仪上运行即可管理应用。</div>'
        : '<div class="empty">📦 未读取到第三方应用</div>';
      return;
    }
    box.innerHTML = S.apps.map(a=>
      '<div class="app-card"><div class="app-ic">📱</div><div class="app-pkg">'+esc(a.package)+'</div>'+
      '<button class="op danger" data-act="uninstall" data-name="'+esc(a.package)+'">卸载</button></div>'
    ).join('');
  }catch(e){ box.innerHTML='<div class="empty">加载失败：'+esc(e.message)+'</div>'; }
}

function switchTab(tab){
  document.querySelectorAll('.tab').forEach(b=>b.classList.toggle('active', b.dataset.tab===tab));
  document.querySelectorAll('.tab-page').forEach(p=>p.classList.toggle('active', p.id==='tab-'+tab));
  if(tab==='files') loadFiles();
  if(tab==='apps') loadApps();
  window.scrollTo(0,0);
}

document.querySelectorAll('.tab').forEach(b=> b.addEventListener('click',()=>switchTab(b.dataset.tab)));

$('uploadZone').addEventListener('click',()=>$('fileInput').click());
$('fileInput').addEventListener('change',e=>{ uploadFiles(e.target.files); e.target.value=''; });

function uploadFiles(files){
  Array.from(files).forEach((file,idx)=>{
    const id='up_'+Date.now()+'_'+idx;
    const box=document.createElement('div');
    box.className='up-item'; box.id=id;
    box.innerHTML='<div class="up-row"><span class="up-name">'+esc(file.name)+'</span><span class="up-pct" id="'+id+'_pct">0%</span></div>'+
      '<div class="up-bar"><div class="up-fill" id="'+id+'_fill"></div></div>';
    $('uploadList').prepend(box);

    const fd=new FormData(); fd.append('file',file);
    const xhr=new XMLHttpRequest();
    xhr.open('POST','/api/upload');
    xhr.upload.onprogress=ev=>{
      if(ev.lengthComputable){
        const p=Math.round(ev.loaded/ev.total*100);
        $(id+'_pct').textContent=p+'%';
        $(id+'_fill').style.width=p+'%';
      }
    };
    xhr.onload=()=>{
      if(xhr.status===200){
        $(id+'_pct').textContent='✅ 完成';
        $(id+'_fill').style.background='var(--ok)';
        loadFiles();
        toast(file.name+' 上传成功'+(file.name.toLowerCase().endsWith('.apk')?' → 去「文件」点安装':''));
      }else{
        $(id+'_pct').textContent='❌ 失败';
        toast('上传失败：'+file.name);
      }
    };
    xhr.onerror=()=>{ $(id+'_pct').textContent='❌ 失败'; toast('网络错误：'+file.name); };
    xhr.send(fd);
  });
}

document.addEventListener('click',async e=>{
  const b=e.target.closest('[data-act]');
  if(!b) return;
  const act=b.dataset.act, name=b.dataset.name;
  try{
    if(act==='refresh-files'){ loadFiles(); }
    else if(act==='refresh-apps'){ loadApps(); }
    else if(act==='download'){ location.href='/api/download/'+encodeURIComponent(name); }
    else if(act==='delete'){
      if(!confirm('确定删除「'+name+'」？')) return;
      await api('DELETE','/api/files/'+encodeURIComponent(name));
      toast('已删除'); loadFiles();
    }
    else if(act==='install'){
      toast('正在安装 '+name+' …');
      const r=await api('POST','/api/install/'+encodeURIComponent(name));
      if(r.ok){ toast('✅ 安装成功'); }
      else{ toast('安装未完成：'+(r.msg||'未知错误')); }
    }
    else if(act==='uninstall'){
      if(!confirm('确定卸载 '+name+'？')) return;
      const r=await api('POST','/api/uninstall/'+encodeURIComponent(name));
      toast(r.ok?'✅ 已卸载':'卸载失败：'+(r.msg||''));
      if(r.ok) loadApps();
    }
  }catch(err){ toast('操作失败：'+err.message); }
});

$('btnCopy').addEventListener('click',()=>{
  const url=S.info?S.info.url:'';
  const done=()=>toast('地址已复制：'+url);
  if(navigator.clipboard){ navigator.clipboard.writeText(url).then(done).catch(()=>fallback()); }
  else fallback();
  function fallback(){
    const ta=document.createElement('textarea'); ta.value=url; document.body.appendChild(ta);
    ta.select(); try{document.execCommand('copy');}catch(e){}; ta.remove(); done();
  }
});

init();
</script>
</body>
</html>"""


@app.get("/", response_class=HTMLResponse)
def index():
    return HTML


# ----------------------------- 启动 -----------------------------
if __name__ == "__main__":
    ip = get_lan_ip()
    line = "=" * 56
    print(line)
    print("  投影仪软件管理助手 已启动")
    print(f"  本机地址 : http://{ip}:{PORT}")
    print(f"  上传目录 : {UPLOAD_DIR}")
    print(f"  平台     : {'Android' if is_android() else sys.platform}")
    print("  手机连接同一 WiFi 后访问上面的地址即可")
    print(line)
    uvicorn.run(app, host="0.0.0.0", port=PORT, log_level="warning")
