"""扫码登录 B 站，把新 Cookie 直接写回仓库 Secrets。

在 GitHub Actions 里跑（不在本机跑），所以不会碰你浏览器里的登录态。
流程：
  1. 申请登录二维码 -> 提交到 bili-qr 分支，方便直接看图
  2. 轮询扫码状态，最多等 WAIT_MIN 分钟
  3. 扫码确认后拿到 SESSDATA / bili_jct / DedeUserID / refresh_token
  4. 用 libsodium sealed box 加密，PUT 到仓库 Secrets
"""

import base64
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.parse
import urllib.request

import qrcode
from nacl.public import PublicKey, SealedBox

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")

API = "https://api.github.com"
REPO = os.environ["GH_REPO"]
TOK = os.environ["GH_PAT"].strip()
WAIT_MIN = int(os.environ.get("WAIT_MIN") or "5")

GEN = "https://passport.bilibili.com/x/passport-login/web/qrcode/generate"
POLL = "https://passport.bilibili.com/x/passport-login/web/qrcode/poll"


def http(url, data=None, method="GET", headers=None):
    h = {"User-Agent": UA, "Referer": "https://www.bilibili.com/"}
    h.update(headers or {})
    body = None
    if data is not None:
        body = json.dumps(data).encode()
        h.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=body, method=method, headers=h)
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read().decode("utf-8"))


def gh(path, data=None, method="GET"):
    return http(API + path, data, method, {
        "Authorization": "Bearer " + TOK,
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
    })


def qr_blocks(text):
    """把二维码画成 Unicode 半块字符，直接贴在日志/摘要里就能扫。

    不依赖任何外部图床或分支推送，所以 PAT 只有 Secrets 权限也能用。
    """
    q = qrcode.QRCode(border=2, error_correction=qrcode.constants.ERROR_CORRECT_M)
    q.add_data(text)
    q.make(fit=True)
    m = q.get_matrix()
    lines = []
    for y in range(0, len(m), 2):
        top = m[y]
        bottom = m[y + 1] if y + 1 < len(m) else [False] * len(top)
        row = []
        for x in range(len(top)):
            t, b = top[x], bottom[x]
            row.append("\u2588" if t and b else "\u2580" if t else "\u2584" if b else " ")
        lines.append("".join(row))
    return lines


def publish_qr(png_path, ticket):
    """把二维码单独推一个 bili-qr 分支，返回能直接在网页里显示的 raw 链接。

    用临时目录 + 独立仓库，不碰当前 checkout。
    """
    raw = f"https://raw.githubusercontent.com/{REPO}/bili-qr/qr.png?t={ticket[:8]}"
    tmp = os.path.join(os.environ.get("RUNNER_TEMP", "/tmp"), "qrpkg")
    try:
        os.makedirs(tmp, exist_ok=True)
        subprocess.run(["git", "init", "-q", tmp], check=True)
        shutil.copy(png_path, os.path.join(tmp, "qr.png"))
        subprocess.run(["git", "-C", tmp, "add", "qr.png"], check=True)
        subprocess.run(["git", "-C", tmp, "-c", "user.name=github-actions[bot]",
                        "-c", "user.email=41898282+github-actions[bot]@users.noreply.github.com",
                        "commit", "-q", "-m", f"qr {ticket[:8]}"], check=True)
        remote = f"https://x-access-token:{TOK}@github.com/{REPO}.git"
        subprocess.run(["git", "-C", tmp, "push", "-q", "-f", remote, "HEAD:bili-qr"],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        print(f"二维码图片已推到 bili-qr 分支：{raw}", flush=True)
        return raw
    except Exception as e:
        print("::warning::二维码图片推送失败（不影响下面的文字二维码）:", e, flush=True)
        return None


def put_secret(name, value):
    pk = gh(f"/repos/{REPO}/actions/secrets/public-key")
    sealed = SealedBox(PublicKey(base64.b64decode(pk["key"]))).encrypt(value.encode())
    gh(f"/repos/{REPO}/actions/secrets/{name}",
       {"encrypted_value": base64.b64encode(sealed).decode(), "key_id": pk["key_id"]},
       "PUT")
    print(f"  ✅ {name} 已写入（长度 {len(value)}）")


def main():
    g = http(GEN)
    if g.get("code") != 0:
        print("::error::申请二维码失败:", g)
        return 1
    url = g["data"]["url"]
    ticket = g["data"]["qrcode_key"]

    qrcode.make(url).save("qr.png")
    raw = publish_qr("qr.png", ticket)
    blocks = qr_blocks(url)

    summary = open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8")
    summary.write("## 用 B 站 App 扫码登录\n\n")
    if raw:
        summary.write(f'<img src="{raw}" width="320" alt="二维码">\n\n')
        summary.write(f"图片打不开就用这个链接：{raw}\n\n")
    summary.write(f"有效期约 {WAIT_MIN} 分钟，扫完在手机上点「确认登录」。\n\n")
    summary.write("---\n\n<details><summary>文字版二维码（图片打不开时用）</summary>\n\n```\n")
    summary.write("\n".join(blocks))
    summary.write("\n```\n\n</details>\n\n")
    summary.write(f"实在都不行，手机浏览器直接打开：{url}\n")
    summary.flush()

    print("## 用 B 站 App 扫码登录", flush=True)
    if raw:
        print(f"二维码图片：{raw}", flush=True)
    for line in blocks:
        print(line, flush=True)
    print(f"\n有效期约 {WAIT_MIN} 分钟，扫完请在手机上点「确认登录」。\n", flush=True)

    deadline = time.time() + WAIT_MIN * 60
    last = None
    while time.time() < deadline:
        p = http(f"{POLL}?qrcode_key={ticket}")
        code = p.get("data", {}).get("code")
        if code == 0:
            break
        msg = {86101: "等待扫码…", 86090: "已扫码，等待手机上确认…",
               86038: "二维码已过期"}.get(code, str(p))
        if msg != last:
            print(msg, flush=True)
            last = msg
        if code == 86038:
            print("::error::二维码过期了，重新跑一次这个工作流即可", flush=True)
            return 1
        time.sleep(3)
    else:
        print("::error::等待超时，重新跑一次这个工作流即可", flush=True)
        return 1

    data = p["data"]
    # 注意：这里不能 unquote。浏览器复制出来、以及 B 站 Set-Cookie 给的 SESSDATA
    # 都是 percent-encoded 的（值里带 %2C），解码后反而和别处不一致。
    q = {}
    for part in urllib.parse.urlparse(data["url"]).query.split("&"):
        if "=" in part:
            k, v = part.split("=", 1)
            q[k] = v
    sess = q.get("SESSDATA", "")
    jct = q.get("bili_jct", "")
    dede = q.get("DedeUserID", "")
    refresh = data.get("refresh_token", "")
    if not (sess and jct and dede):
        print("::error::扫码成功但没拿到 Cookie:", data, flush=True)
        return 1

    print("\n登录成功，写入 Secrets：", flush=True)
    put_secret("SESSDATA", sess)
    put_secret("BILI_JCT", jct)
    put_secret("DEDEUSERID", dede)
    if refresh:
        put_secret("BILI_REFRESH_TOKEN", refresh)

    print("\n✅ 完成。这次是 CI 自己的登录会话，跟你浏览器互不干扰。", flush=True)
    print("⚠️ 之后别再在同一个浏览器里登录这个账号，否则浏览器会把 CI 这份顶掉。",
          flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
