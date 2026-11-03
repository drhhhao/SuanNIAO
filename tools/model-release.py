"""本地识别模型的「模型包」：只在换模型时跑一次，平时发版不用管。

  python tools/model-release.py build     打包：下 sherpa-onnx 发布的原始模型、核对指纹，取要用的四个文件打成一个 zip，
                                         算好大小、SHA-256、Gitee 上拆成的几份，写进 android/app/src/main/assets/voice-model.json
  python tools/model-release.py publish   发布：zip 传到 GitHub 的发布页（标签 model-<名字>，标成「预发布」，不会顶掉
                                         正常版本的 latest），拆开的几份传到 Gitee 的模型仓库（GITEE_REPO），再不带令牌下载回来核对

App 里选「本地识别」或勾了「同时下载本地模型」时，蒜鸟按 voice-model.json 先从 Gitee 下（国内快）、不行再从 GitHub 下，
核对 SHA-256 后解压到手机存储的 models/<名字>/。换模型：改下面的 SOURCE / NAME / FILES，build、publish、发一版 App。

模型放在单独的 Gitee 仓库：Gitee 的 releases/download/latest/ 指最新建的发行版，蒜鸟检查更新靠它；
放在 SuanNIAO 仓库里，建模型发行版的那一刻起检查更新就会读错，发版脚本删旧发行版时也会把它删掉。
GitHub 上「预发布」不算 latest，放在 SuanNIAO 仓库里没事（release.yml 找上一版时也跳过预发布）。

令牌、gh 的要求和 tools/gitee-upload.py 一样。
"""
import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.request
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SPEC = os.path.join(ROOT, "android", "app", "src", "main", "assets", "voice-model.json")
GH_REPO = "drhhhao/SuanNIAO"
GITEE_REPO = "drhhhao_0/SuanNIAO-models"
TOKEN_FILE = r"E:\Documents\蒜鸟发版密钥\gitee-token.txt"
GH = shutil.which("gh") or r"C:\Program Files\GitHub CLI\gh.exe"

NAME = "x-asr-480ms"
SOURCE = dict(
    url="https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
        "sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05.tar.bz2",
    sha256="fa5f63d618e5a01526e275a358bb7772e403f84808a4769fba52cffd8160bf74",
)
FILES = ["encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt"]
# Gitee 单个附件最多 100 MB
CHUNK = 90 * 1024 * 1024


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def build():
    local = os.path.join(ROOT, "models", NAME)
    blobs = {}
    if len(sys.argv) > 2 and sys.argv[2] == "--local":
        # 本机 models/ 下已经有（以前从 SOURCE 解出来的）：直接用，省得再下一百多 MB
        for f in FILES:
            blobs[f] = open(os.path.join(local, f), "rb").read()
        print(f"用的是本机的 {local}")
    else:
        print(f"下载 {SOURCE['url']} …")
        raw = urllib.request.urlopen(SOURCE["url"], timeout=600).read()
        if sha256(raw) != SOURCE["sha256"]:
            sys.exit("原始模型的指纹对不上")
        with tarfile.open(fileobj=io.BytesIO(raw), mode="r:bz2") as t:
            for m in t.getmembers():
                base = m.name.rsplit("/", 1)[-1]
                if m.isfile() and base in FILES:
                    blobs[base] = t.extractfile(m).read()
    if sorted(blobs) != sorted(FILES):
        sys.exit(f"模型文件不全：{sorted(blobs)}")
    # 固定时间戳和顺序：同样的模型打出来的 zip 一字节不差
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for f in FILES:
            info = zipfile.ZipInfo(f, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o644 << 16
            z.writestr(info, blobs[f])
    data = out.getvalue()
    file = f"{NAME}.zip"
    dist = os.path.join(ROOT, "models", "dist")
    os.makedirs(dist, exist_ok=True)
    open(os.path.join(dist, file), "wb").write(data)
    parts = [dict(file=f"{file}.{i + 1}", size=min(CHUNK, len(data) - start)) for i, start in enumerate(range(0, len(data), CHUNK))]
    spec = dict(
        name=NAME,
        size=sum(len(b) for b in blobs.values()),
        file=file,
        zipSize=len(data),
        sha256=sha256(data),
        github=f"https://github.com/{GH_REPO}/releases/download/model-{NAME}/",
        gitee=f"https://gitee.com/{GITEE_REPO}/releases/download/{NAME}/",
        parts=parts,
        source=SOURCE,
    )
    with open(SPEC, "w", encoding="utf-8", newline="\n") as f:
        json.dump(spec, f, ensure_ascii=False, indent=2)
        f.write("\n")
    print(f"打好了 models/dist/{file}：{len(data)} 字节（解开 {spec['size']} 字节），拆成 {len(parts)} 份；写进了 {SPEC}")


def gitee_api(token, method, path, form=None):
    url = f"https://gitee.com/api/v5/repos/{GITEE_REPO}{path}"
    data = None
    if method == "GET":
        url += "?" + urllib.parse.urlencode(dict(form or {}, access_token=token))
    else:
        data = urllib.parse.urlencode(dict(form or {}, access_token=token)).encode()
    req = urllib.request.Request(url, data=data, method=method)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            body = r.read()
            return json.loads(body) if body else {}
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise SystemExit(f"Gitee {method} {path}：{e.code} {e.read()[:300]!r}")


def publish():
    spec = json.load(open(SPEC, encoding="utf-8"))
    dist = os.path.join(ROOT, "models", "dist")
    data = open(os.path.join(dist, spec["file"]), "rb").read()
    if len(data) != spec["zipSize"] or sha256(data) != spec["sha256"]:
        sys.exit("models/dist 里的 zip 和 voice-model.json 对不上：先 build")
    tag = f"model-{spec['name']}"
    # GitHub：预发布（不顶掉 latest），整个 zip 一个文件
    have = subprocess.run([GH, "release", "view", tag, "--repo", GH_REPO], capture_output=True).returncode == 0
    if not have:
        notes = (f"蒜鸟手机端「本地识别」用的语音模型（{spec['name']}，来自 sherpa-onnx）。"
                 "蒜鸟会在 App 里自己下载、核对、装好，不用手动下。")
        subprocess.run([GH, "release", "create", tag, "--repo", GH_REPO, "--prerelease", "--title", f"语音模型 {spec['name']}",
                        "--notes", notes, os.path.join(dist, spec["file"])], check=True)
    else:
        subprocess.run([GH, "release", "upload", tag, "--repo", GH_REPO, "--clobber", os.path.join(dist, spec["file"])], check=True)
    print(f"GitHub：{spec['github']}{spec['file']}")

    token = os.environ.get("GITEE_TOKEN") or (open(TOKEN_FILE, encoding="utf-8").read().strip() if os.path.exists(TOKEN_FILE) else "")
    if not token:
        sys.exit(f"没有 Gitee 令牌：放到 {TOKEN_FILE}，或者设环境变量 GITEE_TOKEN")
    release = gitee_api(token, "GET", f"/releases/tags/{spec['name']}")
    if not release:
        release = gitee_api(token, "POST", "/releases", {
            "tag_name": spec["name"], "name": f"语音模型 {spec['name']}", "target_commitish": "master", "prerelease": "false",
            "body": "蒜鸟手机端「本地识别」用的语音模型，拆成了几份；蒜鸟会自己下载、拼好、核对。"})
    work = tempfile.mkdtemp(prefix="suanniao-model-")
    have = {a.get("name"): a.get("size") for a in gitee_api(token, "GET", f"/releases/{release['id']}/attach_files") or []}
    offset = 0
    for p in spec["parts"]:
        chunk = data[offset:offset + p["size"]]
        offset += p["size"]
        if have.get(p["file"]) == len(chunk):
            print(f"已经有 {p['file']}，不再传")
            continue
        path = os.path.join(work, p["file"])
        open(path, "wb").write(chunk)
        for attempt in range(3):
            r = subprocess.run(["curl", "-sS", "--fail-with-body", "-X", "POST", "-F", f"access_token={token}", "-F", f"file=@{path}",
                                f"https://gitee.com/api/v5/repos/{GITEE_REPO}/releases/{release['id']}/attach_files"],
                               capture_output=True, text=True)
            if r.returncode == 0:
                print(f"传好了 {p['file']}")
                break
            print(f"传 {p['file']} 没成，再试：{r.stdout[:200]}")
            time.sleep(10)
        else:
            sys.exit(f"{p['file']} 传不上去")
    shutil.rmtree(work, ignore_errors=True)
    # 像手机一样不带令牌下载回来，拼好核对
    got = b"".join(urllib.request.urlopen(spec["gitee"] + p["file"], timeout=600).read() for p in spec["parts"])
    if sha256(got) != spec["sha256"]:
        sys.exit("从 Gitee 下回来的和传上去的不一样")
    print(f"Gitee：读回来对得上 {spec['gitee']}")


if __name__ == "__main__":
    import urllib.parse  # noqa: E402
    import urllib.error  # noqa: E402
    {"build": build, "publish": publish}.get(sys.argv[1] if len(sys.argv) > 1 else "", lambda: sys.exit(__doc__))()
