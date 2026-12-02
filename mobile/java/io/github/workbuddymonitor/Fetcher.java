package io.github.workbuddymonitor;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class Fetcher {

    private static final String TAG = "wbmon";

    public interface Cb {
        void onResult(Snapshot s, String err);
    }

    public static void fetch(final Context c, final Cb cb) {
        new Thread(new Runnable() {
            public void run() {
                final Snapshot[] out = new Snapshot[1];
                final String[] err = new String[1];
                StringBuilder log = new StringBuilder();

                List<String> bases = Store.candidates(c);
                boolean ok = false;
                String ch = "";
                for (int i = 0; i < bases.size(); i++) {
                    String base = bases.get(i);
                    if (tryOne(c, base, out, err)) { ok = true; ch = shortName(base); break; }
                    if (log.length() > 0) log.append("\n");
                    log.append("· ").append(shortName(base)).append("：").append(err[0]);
                }

                // MQTT 会合点：人在外面也无需知道电脑地址。电脑开着时这里应拿到实时快照（含今日消耗）。
                if (!ok) {
                    if (tryMqtt(c, out, err)) {
                        ok = true;
                        ch = "云端会合点";
                    } else {
                        if (log.length() > 0) log.append("\n");
                        log.append("· 云端会合点：").append(err[0]);
                    }
                }

                // MQTT 若只拿到过期残留报文（电脑刚恢复、retained 还没换新），再试一遍局域网：
                // 电脑已回到同一 Wi-Fi 时，这一下就能切回「已连接」。
                if (ok && out[0] != null && !out[0].online) {
                    for (int i = 0; i < bases.size(); i++) {
                        String base = bases.get(i);
                        if (tryOne(c, base, out, err)) { ok = true; ch = shortName(base); break; }
                    }
                }

                if (!ok) {
                    // 全部通道失败 → 回退到上次成功缓存。
                    // 注意：这里返回的是"过期快照"，调用方必须按过期数据处理
                    //（界面/小组件会显式标注数据年龄），绝不能当成实时值展示。
                    String cached = Store.cache(c);
                    if (cached != null && cached.length() > 0) {
                        Snapshot s = Snapshot.fromCache(cached);
                        if (s != null) {
                            s.online = false;
                            out[0] = s;
                        }
                    }
                    err[0] = log.toString();
                } else {
                    report(c, ch);
                }

                // Grok 是另一条数据线：即使电脑整机关机、上面四路全断，
                // 只要云端 worker 活着就直接从它的只读端点取两号额度。
                // 取不到就保留快照里原有的 grok 段（含 AP01 最后缓存），绝不写全 0。
                if (out[0] != null) fetchGrokCloud(out[0]);

                // WorkBuddy 积分余额：bridge/MQTT/缓存全断时也能从云端只读端点取到。
                // 取不到就保留原样（可能是上次成功快照），绝不写全 0、不清空。
                if (out[0] == null) { out[0] = new Snapshot(); out[0].online = false; }
                fetchWorkBuddyCloud(c, out[0]);

                if (cb != null) cb.onResult(out[0], ok ? null : err[0]);
            }
        }).start();
    }

    /** 云端直读两个 Grok 号的周额度；失败静默，保留快照里已有的 grok 段。 */
    private static void fetchGrokCloud(Snapshot s) {
        if (Store.GROK_CLOUD_URL == null || Store.GROK_CLOUD_URL.length() == 0) return;
        HttpURLConnection con = null;
        try {
            URL u = new URL(Store.GROK_CLOUD_URL);
            con = (HttpURLConnection) u.openConnection();
            con.setConnectTimeout(6000);
            con.setReadTimeout(8000);
            con.setRequestMethod("GET");
            con.setRequestProperty("Accept", "application/json");
            if (con.getResponseCode() != 200) return;
            BufferedReader r = new BufferedReader(new InputStreamReader(con.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            org.json.JSONObject o = new org.json.JSONObject(sb.toString());
            if (!o.optBoolean("ok", false)) return;
            Snapshot.Grok g = Snapshot.Grok.from(o);
            if (g == null || g.accounts.isEmpty()) return;
            g.source = "cloud-direct";
            s.grok = g;
        } catch (Throwable ignore) {
            // 云端不可达时保持原样：snapshot 里可能已有 bridge 转来的 AP01 缓存
        } finally {
            if (con != null) con.disconnect();
        }
    }

    /** 云端直读 WorkBuddy 两号积分；失败静默保留已有数据，不归零、不清空。 */
    private static void fetchWorkBuddyCloud(Context c, Snapshot s) {
        if (Store.WB_CLOUD_URL == null || Store.WB_CLOUD_URL.length() == 0) return;
        // 电脑在线时一切照旧：不要用云端积分覆盖本机完整快照（含今日消耗等）。
        if (s != null && s.online) return;
        HttpURLConnection con = null;
        try {
            URL u = new URL(Store.WB_CLOUD_URL);
            con = (HttpURLConnection) u.openConnection();
            con.setConnectTimeout(6000);
            con.setReadTimeout(8000);
            con.setRequestMethod("GET");
            con.setRequestProperty("Accept", "application/json");
            if (con.getResponseCode() != 200) return;
            BufferedReader r = new BufferedReader(new InputStreamReader(con.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            JSONObject o = new JSONObject(sb.toString());
            if (!o.optBoolean("ok", false)) return;
            JSONArray aa = o.optJSONArray("accounts");
            if (aa == null || aa.length() == 0) return;
            List<Snapshot.Account> list = new ArrayList<Snapshot.Account>();
            double total = 0;
            for (int i = 0; i < aa.length(); i++) {
                JSONObject x = aa.getJSONObject(i);
                if (!"live".equals(x.optString("status", ""))) continue;
                Snapshot.Account a = new Snapshot.Account();
                a.id = x.optString("id", "");
                a.name = x.optString("name", "");
                a.balance = x.optDouble("balance", 0);
                a.cycleSize = x.optDouble("cycleSize", 0);
                a.cycleUsed = x.optDouble("cycleUsed", 0);
                a.cycleEnd = x.optString("cycleEnd", "");
                a.packages = x.optInt("packages", 0);
                list.add(a);
                total += a.balance;
            }
            if (list.isEmpty()) return;
            s.accounts = list;
            s.totalBalance = total;
            s.activeCount = list.size();
            s.accountCount = list.size();
            s.cloudOnline = true;
            s.cloudTs = System.currentTimeMillis();
            s.online = false;                    // 云端成功不等于电脑在线
            // 不改 s.ts：那是电脑快照时间，改了会把离线状态伪装成“刚刚已连接”。
            Store.setCache(c, s.toJson());       // 小组件 onUpdate 走本地缓存，也要拿到
        } catch (Throwable ignore) {
            // 云端不可达：保留 bridge / MQTT / 上次缓存里的 accounts
        } finally {
            if (con != null) con.disconnect();
        }
    }

    private static String shortName(String base) {
        if (base.contains("trycloudflare.com")) return "公网通道";
        if (base.contains("192.168.") || base.contains("10.") || base.contains("172.")) return "局域网";
        return base;
    }

    /**
     * 向电脑端上报"我装的是哪个版本、走哪条通道、什么时候拉的"。
     *
     * 为什么要这一步：电脑端无法反问手机装了哪个 APK，导致"以为升级了其实没升"
     * 只能靠人反复确认。上报后电脑端 /status 直接能看到手机版本与最后在线时间，
     * 排障从"猜"变成"看"。节流 5 分钟，失败静默，不影响主流程。
     */
    private static void report(Context c, String channel) {
        try {
            long now = System.currentTimeMillis();
            if (now - Store.lastReport(c) < 300_000L) return;
            Store.setLastReport(c, now);
            String payload = "{\"ver\":\"" + Store.appVer(c) + "\",\"ts\":" + now
                    + ",\"ch\":\"" + channel + "\"}";
            Mqtt.publish(Store.MQTT_HOST, Store.MQTT_PORT, Store.MQTT_TOPIC_APP, payload);
        } catch (Throwable ignore) {
        }
    }

    /** MQTT 会合点通道：取电脑推上来的最新快照。拿到即成功，用时间戳判断是否实时 */
    private static boolean tryMqtt(Context c, Snapshot[] out, String[] err) {
        try {
            // 公共 broker 的 retained 消息并非始终可靠；电脑每 15 秒主动发布一次，
            // 监听窗口必须覆盖完整周期，否则外网刷新会随机错过下一帧。
            // 旧 retained 过期时，在窗口内继续等电脑恢复后新推的一帧，而不是把旧报文当最终结果立刻返回。
            String payload = Mqtt.pullPreferFresh(Store.MQTT_HOST, Store.MQTT_PORT, Store.MQTT_TOPIC,
                    20000, Store.PC_OFFLINE_MS);
            if (payload == null || payload.length() == 0) {
                err[0] = "无数据（电脑可能关机）";
                return false;
            }
            Snapshot s = Snapshot.fromJson(payload);
            if (s == null) { err[0] = "解析失败"; return false; }
            long age = System.currentTimeMillis() - s.ts;
            // 以快照自身时间判断电脑是否还在推：超过 2 分钟没成功就离线，不被残留报文骗。
            s.online = age >= 0 && age < Store.PC_OFFLINE_MS;
            out[0] = s;
            Store.setCache(c, payload);
            if (s.online) Store.setLastOk(c, System.currentTimeMillis());
            return true;
        } catch (Exception e) {
            err[0] = e.getClass().getSimpleName();
            return false;
        }
    }

    /** 尝试单个地址，成功返回 true */
    private static boolean tryOne(Context c, String base, Snapshot[] out, String[] err) {
        HttpURLConnection con = null;
        boolean isLan = base.startsWith("http://192.168.") || base.startsWith("http://10.")
                || base.startsWith("http://172.");
        try {
            URL u = new URL(base + "/snapshot");
            con = (HttpURLConnection) u.openConnection();
            con.setConnectTimeout(isLan ? 2500 : 8000);
            con.setReadTimeout(isLan ? 3500 : 9000);
            con.setRequestMethod("GET");
            con.setRequestProperty("Accept", "application/json");
            // 自报版本：电脑端据此判断手机装的是不是最新版（排障关键）
            con.setRequestProperty("X-Wbmon-Ver", Store.appVer(c));
            String tk = Store.token(c);
            if (tk != null && tk.length() > 0)
                con.setRequestProperty("Authorization", "Bearer " + tk);

            int code = con.getResponseCode();
            if (code != 200) {
                err[0] = "HTTP " + code;
                return false;
            }
            InputStream is = con.getInputStream();
            StringBuilder sb = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            String json = sb.toString();
            Snapshot s = Snapshot.fromJson(json);
            if (s == null) { err[0] = "数据解析失败"; return false; }
            s.online = true;
            out[0] = s;
            Store.setCache(c, json);
            Store.setLastOk(c, System.currentTimeMillis());
            return true;
        } catch (UnknownHostException e) {
            err[0] = "找不到主机";
        } catch (ConnectException e) {
            err[0] = "连接被拒";
        } catch (SocketTimeoutException e) {
            err[0] = "超时";
        } catch (javax.net.ssl.SSLException e) {
            err[0] = "SSL 错误";
        } catch (Exception e) {
            err[0] = e.getClass().getSimpleName();
            Log.w(TAG, "fetch failed: " + base, e);
        } finally {
            if (con != null) con.disconnect();
        }
        return false;
    }

    public static String post(String urlStr, String body, String token) throws Exception {
        HttpURLConnection con = null;
        try {
            URL u = new URL(urlStr);
            con = (HttpURLConnection) u.openConnection();
            con.setConnectTimeout(5000);
            con.setReadTimeout(8000);
            con.setRequestMethod("POST");
            con.setDoOutput(true);
            con.setRequestProperty("Content-Type", "application/json");
            if (token != null && token.length() > 0)
                con.setRequestProperty("Authorization", "Bearer " + token);
            OutputStream os = con.getOutputStream();
            os.write(body.getBytes(StandardCharsets.UTF_8));
            os.close();
            int code = con.getResponseCode();
            InputStream is = code == 200 ? con.getInputStream() : con.getErrorStream();
            if (is == null) return "HTTP " + code;
            BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = r.readLine()) != null) sb.append(l);
            r.close();
            return sb.toString();
        } finally {
            if (con != null) con.disconnect();
        }
    }
}
