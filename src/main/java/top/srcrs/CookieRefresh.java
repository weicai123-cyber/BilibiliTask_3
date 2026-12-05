package top.srcrs;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用 refresh_token（浏览器 localStorage 里的 {@code ac_time_value}）自动续期 Cookie。
 * <p>
 * 为什么需要它：B 站 Web 端在你打开网页时会调用 {@code passport-login/web/cookie/refresh}
 * 轮换 Cookie，一旦轮换，旧的 SESSDATA 立刻作废，CI 里那份就废了。所以要么让浏览器
 * 别轮换（删掉 ac_time_value），要么把轮换权交给 CI——这里实现后者。
 * <p>
 * 流程（社区逆向结果）：
 * <ol>
 *   <li>GET cookie/info 判断是否需要刷新，顺带拿到毫秒时间戳；</li>
 *   <li>用 RSA-OAEP(SHA-256) 加密 {@code refresh_<ts>} 得到 correspondPath；</li>
 *   <li>GET www.bilibili.com/correspond/1/&lt;path&gt; 抓出 refresh_csrf；</li>
 *   <li>POST cookie/refresh 换出新的 SESSDATA / bili_jct / DedeUserID 和新 refresh_token；</li>
 *   <li>把新 Cookie 写回 Secrets（通过 gh CLI），成功后再 POST confirm/refresh 作废旧 Cookie。</li>
 * </ol>
 * 顺序很关键：先落盘再确认，写 Secrets 失败就中止，旧 Cookie 仍然有效，不会把自己锁死。
 * <p>
 * 环境变量：
 * <ul>
 *   <li>BILI_JCT / SESSDATA / DEDEUSERID —— 当前 Cookie</li>
 *   <li>BILI_REFRESH_TOKEN —— ac_time_value，没有就只做检查不刷新</li>
 *   <li>GH_PAT —— 能写 Actions Secrets 的 PAT，缺失则不刷新（避免轮换后存不回去）</li>
 *   <li>GH_REPO —— owner/repo，Actions 里用 {@code ${{ github.repository }} }</li>
 * </ul>
 *
 * @author srcrs
 * @Time 2026-12-05
 */
public final class CookieRefresh {

    private CookieRefresh() {
    }

    /** cookie/info：判断是否需要刷新 */
    private static final String COOKIE_INFO =
            "https://passport.bilibili.com/x/passport-login/web/cookie/info";
    /** 取 refresh_csrf 的页面 */
    private static final String CORRESPOND = "https://www.bilibili.com/correspond/1/";
    /** 刷新 Cookie */
    private static final String COOKIE_REFRESH =
            "https://passport.bilibili.com/x/passport-login/web/cookie/refresh";
    /** 确认更新，会让旧 Cookie 失效 */
    private static final String CONFIRM_REFRESH =
            "https://passport.bilibili.com/x/passport-login/web/confirm/refresh";

    /** correspondPath 用的 RSA 公钥，抓自 B 站 web 端 wasm */
    private static final String PUBLIC_KEY = "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDLgd2OAkcGVtoE3ThUREbio0Eg"
            + "Uc/prcajMKXvkCKFCWhJYJcLkcM2DKKcSeFpD/j6Boy538YXnR6VhcuUJOhH2x71"
            + "nzPjfdTcqMz7djHum0qSZA0AyCBDABUqCrfNgCiJ00Ra7GmRj+YCK1NJEuewlb40"
            + "JNrRuoEUXpabUzGB8QIDAQAB";

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final String ENV_FILE = "build/cookie-refresh.env";

    /** 已解压的响应，替代 HttpResponse&lt;String&gt;（后者不会自动解压） */
    private record RawResponse(int statusCode, HttpHeaders headers, String body) {
    }

    private static final HttpClient CLIENT = HttpClient.newBuilder()
                                                     .connectTimeout(Duration.ofSeconds(15))
                                                     .followRedirects(HttpClient.Redirect.NORMAL)
                                                     .build();

    public static void main(String... args) {
        String biliJct = env("BILI_JCT");
        String sessData = env("SESSDATA");
        String dedeUserId = env("DEDEUSERID");
        String refreshToken = env("BILI_REFRESH_TOKEN");
        String ghPat = env("GH_PAT");
        String ghRepo = env("GH_REPO");

        if (blank(biliJct) || blank(sessData) || blank(dedeUserId)) {
            log("💔缺少 BILI_JCT / SESSDATA / DEDEUSERID，跳过续期");
            System.exit(2);
        }
        if (blank(refreshToken)) {
            log("⚠️未配置 BILI_REFRESH_TOKEN（ac_time_value），跳过自动续期。"
                    + "这份 Cookie 会在浏览器轮换后失效，建议按 README 配好。");
            writeEnv(biliJct, sessData, dedeUserId, refreshToken);
            System.exit(0);
        }
        if (blank(ghPat) || blank(ghRepo)) {
            log("⚠️未配置 GH_PAT / GH_REPO，跳过自动续期（否则轮换后存不回 Secrets，会把账号锁死）。");
            writeEnv(biliJct, sessData, dedeUserId, refreshToken);
            System.exit(0);
        }

        String cookie = "SESSDATA=" + sessData + "; bili_jct=" + biliJct + "; DedeUserID=" + dedeUserId;

        try {
            JSONObject info = getJson(COOKIE_INFO + "?csrf=" + url(biliJct), cookie, "https://www.bilibili.com/");
            if (info == null) {
                log("💔cookie/info 请求失败，跳过续期");
                writeEnv(biliJct, sessData, dedeUserId, refreshToken);
                System.exit(3);
            }
            int code = info.getIntValue("code");
            if (code == -101) {
                log("💔Cookie 已失效（-101），无法自动续期，请重新从浏览器复制");
                System.exit(2);
            }
            if (code != 0) {
                log("💔cookie/info 返回异常: " + code + " - " + info.getString("message"));
                writeEnv(biliJct, sessData, dedeUserId, refreshToken);
                System.exit(3);
            }

            JSONObject data = info.getJSONObject("data");
            boolean needRefresh = data != null && data.getBooleanValue("refresh");
            long ts = data == null ? System.currentTimeMillis() : data.getLongValue("timestamp");
            if (!needRefresh) {
                log("✅当前 Cookie 不需要刷新");
                writeEnv(biliJct, sessData, dedeUserId, refreshToken);
                System.exit(0);
            }

            String correspondPath = correspondPath(ts);
            String refreshCsrf = fetchRefreshCsrf(correspondPath, cookie);
            if (blank(refreshCsrf)) {
                log("💔没能从 correspond 页面拿到 refresh_csrf，跳过续期");
                writeEnv(biliJct, sessData, dedeUserId, refreshToken);
                System.exit(3);
            }

            RawResponse refreshResp = postForm(COOKIE_REFRESH,
                    Map.of("csrf", biliJct,
                            "refresh_csrf", refreshCsrf,
                            "source", "main_web",
                            "refresh_token", refreshToken),
                    cookie, "https://www.bilibili.com/");
            JSONObject refreshed = JSON.parseObject(refreshResp.body());
            if (refreshed == null || refreshed.getIntValue("code") != 0) {
                log("💔刷新失败: " + (refreshed == null ? refreshResp.body() : refreshed.toJSONString()));
                writeEnv(biliJct, sessData, dedeUserId, refreshToken);
                System.exit(3);
            }

            Map<String, String> newCookies = parseSetCookie(refreshResp);
            String newSess = newCookies.getOrDefault("SESSDATA", sessData);
            String newJct = newCookies.getOrDefault("bili_jct", biliJct);
            String newDede = newCookies.getOrDefault("DedeUserID", dedeUserId);
            JSONObject newData = refreshed.getJSONObject("data");
            String newToken = newData == null ? "" : newData.getString("refresh_token");
            if (blank(newToken)) {
                newToken = refreshToken;
            }

            // 先写回 Secrets，成功后再确认；任何一步失败都不确认，旧 Cookie 继续有效
            if (!persist(ghRepo, ghPat, newJct, newSess, newDede, newToken)) {
                log("💔写回 Secrets 失败，已中止确认步骤，旧 Cookie 仍然有效。请检查 GH_PAT 是否有 secrets 写权限。");
                writeEnv(newJct, newSess, newDede, refreshToken);
                System.exit(4);
            }

            String confirmBody = postForm(CONFIRM_REFRESH,
                    Map.of("csrf", newJct, "refresh_token", refreshToken),
                    "SESSDATA=" + newSess + "; bili_jct=" + newJct + "; DedeUserID=" + newDede,
                    "https://www.bilibili.com/").body();
            JSONObject confirm = confirmBody == null ? null : JSON.parseObject(confirmBody);
            if (confirm == null || confirm.getIntValue("code") != 0) {
                log("⚠️确认更新失败（旧 Cookie 未作废，不影响使用）: "
                        + (confirm == null ? "无响应" : confirm.toJSONString()));
            }

            log("✅Cookie 已自动续期，新 SESSDATA 长度 " + newSess.length() + "，已写回 Secrets");
            writeEnv(newJct, newSess, newDede, newToken);
            System.exit(0);
        } catch (Exception e) {
            log("💔续期过程异常: " + e);
            writeEnv(biliJct, sessData, dedeUserId, refreshToken);
            System.exit(3);
        }
    }

    /** 生成 correspondPath：RSA-OAEP(SHA-256) 加密 refresh_&lt;ts&gt;，小写 hex */
    private static String correspondPath(long ts) throws Exception {
        PublicKey key = KeyFactory.getInstance("RSA").generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(PUBLIC_KEY)));
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new OAEPParameterSpec(
                "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        byte[] encrypted = cipher.doFinal(("refresh_" + ts).getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(encrypted.length * 2);
        for (byte b : encrypted) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16))
              .append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /** 从 correspond 页面里抠出 refresh_csrf */
    private static String fetchRefreshCsrf(String path, String cookie) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(CORRESPOND + path))
                                         .timeout(Duration.ofSeconds(20))
                                         .header("User-Agent", UA)
                                         .header("Referer", "https://www.bilibili.com/")
                                         .header("Cookie", cookie)
                                         .GET()
                                         .build();
        HttpResponse<byte[]> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
        String html = decode(response);
        Matcher m = Pattern.compile("id=\"1-name\"[^>]*>\\s*([0-9a-zA-Z]+)\\s*<").matcher(html);
        return m.find() ? m.group(1) : "";
    }

    /**
     * 按 content-encoding 解压响应体再转成 UTF-8 字符串。
     * <p>
     * {@code BodyHandlers.ofString()} 不会自动解压：B 站好几个接口（尤其 correspond 页面）
     * 不管请求头里的 Accept-Encoding 写什么，都强制返回 gzip，直接解码只会得到乱码。
     */
    private static String decode(HttpResponse<byte[]> response) throws Exception {
        byte[] raw = response.body();
        String encoding = response.headers().firstValue("content-encoding").orElse("").toLowerCase();
        if (raw.length == 0) {
            return "";
        }
        if (encoding.contains("gzip")) {
            try (var in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(raw))) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        if (encoding.contains("deflate")) {
            try (var in = new java.util.zip.InflaterInputStream(new java.io.ByteArrayInputStream(raw))) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        // 有些网关压缩了却忘了写 content-encoding，按 gzip 魔数兜底
        if (raw.length > 2 && (raw[0] & 0xFF) == 0x1F && (raw[1] & 0xFF) == 0x8B) {
            try (var in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(raw))) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        return new String(raw, StandardCharsets.UTF_8);
    }

    /** 调 gh 把新值写回仓库 Secrets */
    private static boolean persist(String repo, String pat, String jct, String sess, String dede, String token) {
        Map<String, String> values = Map.of(
                "BILI_JCT", jct,
                "SESSDATA", sess,
                "DEDEUSERID", dede,
                "BILI_REFRESH_TOKEN", token);
        for (Map.Entry<String, String> entry : values.entrySet()) {
            try {
                ProcessBuilder pb = new ProcessBuilder("gh", "secret", "set", entry.getKey(),
                        "--repo", repo);
                pb.environment().put("GH_TOKEN", pat);
                pb.redirectErrorStream(true);
                Process process = pb.start();
                // 走 stdin，避免密钥出现在进程参数里
                try (var stdin = process.getOutputStream()) {
                    stdin.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                }
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                if (process.waitFor() != 0) {
                    log("💔写入 " + entry.getKey() + " 失败: " + output);
                    return false;
                }
            } catch (Exception e) {
                log("💔调用 gh 失败: " + e.getMessage());
                return false;
            }
        }
        return true;
    }

    private static JSONObject getJson(String url, String cookie, String referer) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                                             .timeout(Duration.ofSeconds(20))
                                             .header("User-Agent", UA)
                                             .header("Referer", referer)
                                             .header("Cookie", cookie)
                                             .GET()
                                             .build();
            return JSON.parseObject(decode(CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray())));
        } catch (Exception e) {
            log("⚠️请求失败 " + url + " : " + e.getMessage());
            return null;
        }
    }

    private static RawResponse postForm(String url, Map<String, String> form,
                                                 String cookie, String referer) throws Exception {
        List<String> pairs = new ArrayList<>();
        for (Map.Entry<String, String> entry : form.entrySet()) {
            pairs.add(url(entry.getKey()) + "=" + url(entry.getValue()));
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                                         .timeout(Duration.ofSeconds(20))
                                         .header("User-Agent", UA)
                                         .header("Referer", referer)
                                         .header("Origin", "https://www.bilibili.com")
                                         .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                                         .header("Cookie", cookie)
                                         .POST(HttpRequest.BodyPublishers.ofString(String.join("&", pairs)))
                                         .build();
        HttpResponse<byte[]> raw = CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
        return new RawResponse(raw.statusCode(), raw.headers(), decode(raw));
    }

    private static Map<String, String> parseSetCookie(RawResponse response) {
        Map<String, String> cookies = new java.util.HashMap<>();
        for (String header : response.headers().allValues("set-cookie")) {
            int semicolon = header.indexOf(';');
            String pair = semicolon < 0 ? header : header.substring(0, semicolon);
            int eq = pair.indexOf('=');
            if (eq > 0) {
                cookies.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
            }
        }
        return cookies;
    }

    private static void writeEnv(String jct, String sess, String dede, String token) {
        // 只落到文件，由 workflow 里的执行步骤 source 进来。
        // 不写 GITHUB_ENV：那个会进入后续所有步骤的环境变量，容易被打日志带出来。
        String content = "BILI_JCT='" + shellQuote(jct) + "'\n"
                + "SESSDATA='" + shellQuote(sess) + "'\n"
                + "DEDEUSERID='" + shellQuote(dede) + "'\n"
                + "BILI_REFRESH_TOKEN='" + shellQuote(token) + "'\n";
        try {
            Path path = Path.of(ENV_FILE);
            Files.createDirectories(path.getParent());
            Files.writeString(path, content, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log("⚠️写 " + ENV_FILE + " 失败: " + e.getMessage());
        }
    }

    /** 值里万一有单引号，转成 shell 里安全的写法，避免 source 时截断 */
    private static String shellQuote(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("'", "'\\''");
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null ? "" : value.trim();
    }

    private static String url(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static boolean blank(String value) {
        return value == null || value.isEmpty();
    }

    private static void log(String message) {
        System.out.println(message);
    }
}
