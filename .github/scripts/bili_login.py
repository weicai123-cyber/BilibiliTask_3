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
PUSH_TOK = (os.environ.get("PUSH_PAT") or "").strip() or TOK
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


def publish_qr(png_path, ticket):
    """把二维码提交到 bili-qr 分支，返回可以直接看的 raw 链接。"""
    url = f"https://raw.githubusercontent.com/{REPO}/bili-qr/qr.png"
    try:
        subprocess.run(["git", "config", "user.name", "github-actions[bot]"], check=True)
        subprocess.run(["git", "config", "user.email",
                        "41898282+github-actions[bot]@users.noreply.github.com"], check=True)
        subprocess.run(["git", "checkout", "--orphan", "bili-qr"], check=True)
        subprocess.run(["git", "rm", "-rf", "--cached", "."], check=False,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        subprocess.run(["git", "add", "-f", png_path], check=True)
        subprocess.run(["git", "commit", "-m", f"qr {ticket}"], check=True)
        remote = f"https://x-access-token:{PUSH_TOK}@github.com/{REPO}.git"
        subprocess.run(["git", "push", "-f", remote, "HEAD:bili-qr"], check=True)
    except Exception as e:  # 推不上去也不影响后面扫码
        print("::warning::二维码分支推送失败:", e)
    return url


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

    img = qrcode.make(url)
    img.save("qr.png")
    raw = publish_qr("qr.png", ticket)

    print("## 用 B 站 App 扫码登录")
    print(f"![二维码]({raw})")
    print(f"\n二维码直链：{raw}")
    print(f"有效期约 {WAIT_MIN} 分钟，扫完请在手机上点「确认登录」。\n")
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as f:
        f.write("## 用 B 站 App 扫码登录\n\n")
        f.write(f"![二维码]({raw})\n\n")
        f.write(f"二维码直链：{raw}\n\n")
        f.write("扫完在手机上点「确认登录」，本页面会自动继续。\n")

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
            print(msg)
            last = msg
        if code == 86038:
            print("::error::二维码过期了，重新跑一次这个工作流即可")
            return 1
        time.sleep(3)
    else:
        print("::error::等待超时，重新跑一次这个工作流即可")
        return 1

    data = p["data"]
    q = urllib.parse.parse_qs(urllib.parse.urlparse(data["url"]).query)
    sess = q.get("SESSDATA", [""])[0]
    jct = q.get("bili_jct", [""])[0]
    dede = q.get("DedeUserID", [""])[0]
    refresh = data.get("refresh_token", "")
    if not (sess and jct and dede):
        print("::error::扫码成功但没拿到 Cookie:", data)
        return 1

    print("\n登录成功，写入 Secrets：")
    put_secret("SESSDATA", sess)
    put_secret("BILI_JCT", jct)
    put_secret("DEDEUSERID", dede)
    if refresh:
        put_secret("BILI_REFRESH_TOKEN", refresh)

    print("\n✅ 完成。这次是 CI 自己的登录会话，跟你浏览器互不干扰。")
    print("⚠️ 注意：之后别再在同一个浏览器里登录这个 B 站账号，"
          "否则浏览器会轮换 Cookie，把 CI 这份顶掉。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
