package io.github.workbuddymonitor;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.RemoteViews;

import java.util.List;

public class WbWidget extends AppWidgetProvider {

    static final String ACTION_CLICK = "io.github.workbuddymonitor.CLICK";

    // 纯透明小组件的浅色文字板（与 colors.xml 的 w* 色一致）：
    // 白/浅灰文字 + 深色光晕（布局里 shadowColor），深浅壁纸都可读。
    // 注意：render() 每次刷新都会 setTextColor 覆盖 XML 静态色，两边必须同步改。
    private static final int C_MINT = 0xFF34D399;    // 亮薄荷（余额/进度/已签）
    private static final int C_PURPLE = 0xFFC4B5FD;  // 亮紫（运行中标记）
    private static final int C_WARN = 0xFFFBBF24;    // 亮琥珀（未签/临期）
    private static final int C_TEXT = 0xFFFFFFFF;    // 主文字（纯白）
    private static final int C_DIM = 0xFFC7D0DC;     // 次要文字（浅灰）
    private static final int C_FAINT = 0xFF9AA6B8;   // 弱化文字（中浅灰）
    private static final int C_DS = 0xFFB9C6FF;      // DeepSeek 那一行的蓝紫（与 WorkBuddy 的青蓝区分）
    private static final int C_GROK = 0xFF8FD4FF;    // Grok 那一行的亮蓝（与余额薄荷、DeepSeek 蓝紫区分）
    private static final int C_TITLE = 0xFFFFC48A;   // 淡橙小标题：米色/深蓝壁纸上都清楚

    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        // 任何意外都不应阻断系统把小组件添加到桌面（部分 OEM 桌面在 onUpdate 抛异常时会直接报「无法添加微件」）
        try {
            Store.migrate(c);
            for (int id : ids) render(c, m, id, readCache(c));
        } catch (Throwable t) {
            android.util.Log.w("wbmon", "widget onUpdate skipped: " + t, t);
        }
        // 关键修复：把刷新链的"启动"放在这里。
        // 此前只有 开机/覆盖安装/打开 App 才会 Scheduler.schedule()，
        // 于是"桌面上新拖一个小组件、又不重启不打开 App"时，30 秒刷新链从未启动，
        // 小组件会一直停在添加那一刻的快照上（表现为"明明在跑却显示无任务"）。
        try {
            Scheduler.schedule(c);
        } catch (Throwable t) {
            android.util.Log.w("wbmon", "widget schedule skipped: " + t, t);
        }
        refresh(c);
    }

    public void onEnabled(Context c) {
        try {
            Store.migrate(c);
            Scheduler.schedule(c);
        } catch (Throwable ignore) {
        }
        refresh(c);
    }

    public void onAppWidgetOptionsChanged(Context c, AppWidgetManager m, int id, Bundle b) {
        render(c, m, id, readCache(c));
    }

    public void onReceive(Context c, Intent i) {
        super.onReceive(c, i);
        if (i != null && ACTION_CLICK.equals(i.getAction())) {
            Intent launch = new Intent(c, MainActivity.class);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            c.startActivity(launch);
        }
    }

    static Snapshot readCache(Context c) {
        String s = Store.cache(c);
        if (s == null || s.length() == 0) return null;
        return Snapshot.fromCache(s);
    }

    public static void pushAll(final Context c) {
        refresh(c);
    }

    static void refresh(final Context c) {
        new Thread(new Runnable() {
            public void run() {
                try {
                    Fetcher.fetch(c, new Fetcher.Cb() {
                        public void onResult(Snapshot s, String err) {
                            try {
                                AppWidgetManager m = AppWidgetManager.getInstance(c);
                                int[] ids = m.getAppWidgetIds(new ComponentName(c, WbWidget.class));
                                for (int id : ids) render(c, m, id, s);
                            } catch (Throwable t) {
                                android.util.Log.w("wbmon", "widget push failed: " + t, t);
                            }
                        }
                    });
                } catch (Throwable t) {
                    android.util.Log.w("wbmon", "widget refresh failed: " + t, t);
                }
            }
        }).start();
    }

    /** 渲染兜底：任何一帧渲染失败都不能中断整条刷新链，否则小组件会永久停更。 */
    static void render(Context c, AppWidgetManager m, int id, Snapshot s) {
        try {
            renderInner(c, m, id, s);
        } catch (Throwable t) {
            android.util.Log.w("wbmon", "widget render failed: " + t, t);
        }
    }

    static void renderInner(Context c, AppWidgetManager m, int id, Snapshot s) {
        Bundle opt = m.getAppWidgetOptions(id);
        int w = 0, h = 0;
        if (opt != null) {
            w = opt.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0);
            h = opt.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0);
        }
        boolean big = (w >= 220 || h >= 110);
        RemoteViews rv = new RemoteViews(c.getPackageName(), big ? R.layout.widget_medium2 : R.layout.widget_small2);

        if (s == null) {
            rv.setTextViewText(R.id.wBalance, "合计 —");
            rv.setTextColor(R.id.wBalance, C_TITLE);
            rv.setTextViewText(R.id.wWbName1, "—");
            rv.setTextViewText(R.id.wWbBal1, "—");
            rv.setTextViewText(R.id.wWbName2, "—");
            rv.setTextViewText(R.id.wWbBal2, "—");
            rv.setTextViewText(R.id.wUpdated, "--:--");
            rv.setTextViewText(R.id.wRunning, "");
            rv.setTextViewText(R.id.wBalanceHint, "未连接数据源");
            rv.setTextColor(R.id.wBalanceHint, C_WARN);
            rv.setTextViewText(R.id.wMonth, "打开 App 自动连接");
            rv.setTextColor(R.id.wMonth, C_DIM);
            rv.setTextViewText(R.id.wTaskDot, "\u00b7");
            rv.setTextColor(R.id.wTaskDot, C_DIM);
            rv.setTextViewText(R.id.wTaskLine, "暂无任务状态");
            rv.setTextColor(R.id.wTaskLine, C_DIM);
            rv.setTextViewText(R.id.wTaskPct, "");
            if (big) rv.setTextViewText(R.id.wTask2, "");
        } else {
            // 电脑不在且云端也没有可用数据才算过期。云端在线时仍显示余额，不能被电脑快照旧 ts 误判。
            boolean pcOnline = s.online;
            boolean cloudOnly = s.cloudOnline && !pcOnline;
            boolean stale = !pcOnline && !s.cloudOnline;
            String ver = "v" + Store.appVer(c);
            rv.setInt(R.id.vDotLive, "setBackgroundResource",
                    cloudOnly ? R.drawable.dot_cloud
                    : (stale ? R.drawable.dot_off : R.drawable.dot_live));

            // WorkBuddy 余额按账号逐行：名字左、积分右，动态生成；离线显示「—」不归零。
            setWbAccountRows(rv, s, stale);
            rv.setTextViewText(R.id.wBalance, "合计 " + (stale ? "—" : MainActivity.fmtNum(s.totalBalance)));
            rv.setTextColor(R.id.wBalance, stale ? C_WARN : C_TITLE);

            // 运行中任务数：常显（空闲时显示"无运行任务"），过期时留空避免误导
            if (stale) {
                rv.setTextViewText(R.id.wRunning, "");
            } else if (s.running > 0) {
                rv.setTextViewText(R.id.wRunning, "\u25b6 " + s.running + " 运行中");
                rv.setTextColor(R.id.wRunning, C_PURPLE);
            } else {
                rv.setTextViewText(R.id.wRunning, "无运行任务");
                rv.setTextColor(R.id.wRunning, C_FAINT);
            }

            rv.setTextViewText(R.id.wBalanceHint,
                    s.activeCount + " 账号 · 已签 " + s.signedCount + "/" + s.activeCount);
            rv.setTextColor(R.id.wBalanceHint,
                    stale ? C_FAINT : (s.signedCount >= s.activeCount ? C_MINT : C_WARN));

            // 今日/本月消耗：数据过期时明确告知过期，而不是继续显示一个有零有整的旧数字
            if (stale) {
                rv.setTextViewText(R.id.wMonth,
                        "\u26a0 最后更新 " + MainActivity.fmtAgo(s.ageMs()) + " · 点我刷新");
                rv.setTextColor(R.id.wMonth, C_WARN);
            } else if (cloudOnly) {
                rv.setTextViewText(R.id.wMonth, "云端数据 · " + MainActivity.fmtAgo(
                        System.currentTimeMillis() - (s.cloudTs > 0 ? s.cloudTs : s.ts)));
                rv.setTextColor(R.id.wMonth, C_TITLE);
            } else {
                rv.setTextViewText(R.id.wMonth, "今日 " + MainActivity.fmtNum(s.totalUsedToday)
                        + " · 本月 -" + MainActivity.fmtNum(s.usedMonth));
                rv.setTextColor(R.id.wMonth, s.totalUsedToday > 0 ? C_TEXT : C_DIM);
            }

            long stamp = cloudOnly && s.cloudTs > 0 ? s.cloudTs : s.ts;
            rv.setTextViewText(R.id.wUpdated, ver + " · " + MainActivity.fmtTime(stamp));
            rv.setTextColor(R.id.wUpdated, stale ? C_WARN : C_DIM);

            // ---- 当前执行任务 ----
            List<Snapshot.Task> act = s.activeTasks();
            if (stale) {
                rv.setTextViewText(R.id.wTaskDot, "\u26a0");
                rv.setTextColor(R.id.wTaskDot, C_WARN);
                rv.setTextViewText(R.id.wTaskLine, "任务状态未知（数据未刷新）");
                rv.setTextColor(R.id.wTaskLine, C_WARN);
                rv.setTextViewText(R.id.wTaskPct, "");
                if (big) {
                    rv.setTextViewText(R.id.wTask2, "打开 App 或点一下这里即可刷新");
                    rv.setTextColor(R.id.wTask2, C_DIM);
                }
            } else if (act.size() > 0) {
                Snapshot.Task t = act.get(0);
                boolean running = "running".equals(t.state);
                rv.setTextViewText(R.id.wTaskDot, running ? "\u25b6" : "\u23f8");
                rv.setTextColor(R.id.wTaskDot, running ? C_MINT : C_WARN);
                rv.setTextViewText(R.id.wTaskLine, t.title.length() > 0 ? t.title : "(无标题任务)");
                rv.setTextColor(R.id.wTaskLine, C_TEXT);
                String pct = (t.progress > 0 ? t.progress : 5) + "%";
                rv.setTextViewText(R.id.wTaskPct, t.cost > 0 ? (pct + " · -" + MainActivity.fmtNum(t.cost)) : pct);
                rv.setTextColor(R.id.wTaskPct, running ? C_MINT : C_WARN);
                if (big) {
                    String sub = (running ? "运行中" : "等待输入") + " · " + t.meta;
                    if (act.size() > 1) sub += " · 另有 " + (act.size() - 1) + " 个";
                    rv.setTextViewText(R.id.wTask2, sub);
                    rv.setTextColor(R.id.wTask2, C_DIM);
                }
            } else {
                rv.setTextViewText(R.id.wTaskDot, "\u00b7");
                rv.setTextColor(R.id.wTaskDot, C_DIM);
                rv.setTextViewText(R.id.wTaskLine, "空闲 · 无执行中的任务");
                rv.setTextColor(R.id.wTaskLine, C_DIM);
                rv.setTextViewText(R.id.wTaskPct, "");
                if (big) {
                    int done = 0;
                    for (Snapshot.Task t : s.tasks) if ("done".equals(t.state)) done++;
                    String last = s.lastDoneTitle();
                    rv.setTextViewText(R.id.wTask2,
                            last.length() > 0 ? ("最近：" + last) : (done > 0 ? ("今日已完成 " + done + " 个任务") : ""));
                    rv.setTextColor(R.id.wTask2, C_DIM);
                }
            }

            // 中尺寸原来最下面的账号/健康度三行在 4×2 格子里一直被裁成半行残字，
            // 已随重排版从布局移除，让位给完整的 Grok 块（App 内这三项仍完整保留）。
        }

        // ---- DeepSeek 余额：在原有内容下面加的一行 ----
        setDeepSeekLine(c, rv);
        // ---- Grok 本周：独立一块（标题 + 两号各一行），与 DeepSeek 同为"另一本账" ----
        setGrokBlock(rv, s, big);

        // 次要行必须 GONE（只清空文字仍会占满一行高度），否则 Grok 块会被裁成残字。
        // 这些信息在 App 内仍完整可见；每次 render 都是全新 RemoteViews，不会残留状态。
        int[] secondary = {R.id.wTaskDot, R.id.wTaskLine, R.id.wTaskPct, R.id.wRunning,
                R.id.wTask2, R.id.wMonth, R.id.wBalanceHint};
        for (int id2 : secondary) rv.setViewVisibility(id2, View.GONE);

        Intent click = new Intent(c, WbWidget.class);
        click.setAction(ACTION_CLICK);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(c, id + 7, click, flags);
        rv.setOnClickPendingIntent(R.id.widgetRoot, pi);

        m.updateAppWidget(id, rv);
    }

    /**
     * DeepSeek 余额行（小组件底部那一行）。
     *
     * 数据来自手机直连的 DeepSeek 官方接口，与上面的 WorkBuddy 积分是两本账。
     * 这里只读本地缓存，不联网；采样由 DeepSeek 自己的闹钟节拍负责，采完会回调
     * {@link #renderAllFromCache} 立刻把这一行刷新出来。
     */
    private static void setDeepSeekLine(Context c, RemoteViews rv) {
        try {
            io.github.workbuddymonitor.ds.Stats st = io.github.workbuddymonitor.ds.DsRefreshTask.cached(c);
            io.github.workbuddymonitor.ds.DsPrefs p = new io.github.workbuddymonitor.ds.DsPrefs(c);
            if (!st.hasKey) {
                rv.setTextViewText(R.id.wDeepSeek, "DeepSeek 未配置 API Key");
                rv.setTextColor(R.id.wDeepSeek, C_TITLE);
            } else if (!st.hasData) {
                rv.setTextViewText(R.id.wDeepSeek, "DeepSeek 等待首次采样");
                rv.setTextColor(R.id.wDeepSeek, C_WARN);
            } else {
                boolean stale = io.github.workbuddymonitor.ds.DsWidgets.isStale(c, st, p);
                String sym = st.currencySymbol();
                if (stale) {
                    // 过期数据绝不冒充实时值
                    rv.setTextViewText(R.id.wDeepSeek, "DeepSeek " + sym + fmt2(st.current)
                            + " · " + MainActivity.fmtAgo(System.currentTimeMillis() - st.lastTs));
                    rv.setTextColor(R.id.wDeepSeek, C_WARN);
                } else {
                    rv.setTextViewText(R.id.wDeepSeek, "DeepSeek " + sym + fmt2(st.current)
                            + " · 今日 −" + sym + fmt2(st.todaySpend));
                    rv.setTextColor(R.id.wDeepSeek, C_TITLE);
                }
            }
        } catch (Throwable t) {
            // 记日志：这一行要是没渲染出来，必须能从 logcat 看出是"取数失败"还是"控件找不到"
            android.util.Log.w("wbmon", "ds widget line failed: " + t, t);
            try {
                rv.setTextViewText(R.id.wDeepSeek, "");
            } catch (Throwable ignored) {
            }
        }
    }

    /** WorkBuddy 两账号余额：名字左、积分右，按 s.accounts 动态生成；离线「—」不归零。 */
    private static void setWbAccountRows(RemoteViews rv, Snapshot s, boolean stale) {
        int[] names = {R.id.wWbName1, R.id.wWbName2};
        int[] bals = {R.id.wWbBal1, R.id.wWbBal2};
        List<Snapshot.Account> accs = (s == null) ? null : s.accounts;
        for (int i = 0; i < 2; i++) {
            String nm = "—", bal = "—";
            int balColor = C_FAINT;
            try {
                if (accs != null && i < accs.size()) {
                    Snapshot.Account a = accs.get(i);
                    nm = a.name.length() > 0 ? a.name : "—";
                    if (!stale && (a.error == null || a.error.length() == 0)) {
                        bal = MainActivity.fmtNum(a.balance);
                        balColor = C_MINT;
                    }
                }
            } catch (Throwable ignore) {
            }
            rv.setTextViewText(names[i], nm);
            rv.setTextColor(names[i], C_TEXT);
            rv.setTextViewText(bals[i], bal);
            rv.setTextColor(bals[i], balColor);
        }
    }

    /**
     * Grok 本周块：标题 + 两行，名字左对齐、百分比右对齐加粗、重置时间小一号灰字。
     * 账号从 grok.accounts 遍历生成（不写死）；无数据/过期显示「—」，不归零。
     */
    private static void setGrokBlock(RemoteViews rv, Snapshot s, boolean big) {
        int[] names = {R.id.wGrokName1, R.id.wGrokName2};
        int[] resets = {R.id.wGrokReset1, R.id.wGrokReset2};
        int[] pcts = {R.id.wGrokPct1, R.id.wGrokPct2};
        List<Snapshot.GrokAccount> gs = (s == null || s.grok == null) ? null : s.grok.accounts;
        for (int i = 0; i < 2; i++) {
            String name = "—", reset = "", pct = "—";
            int pctColor = C_FAINT;
            try {
                if (gs != null && i < gs.size()) {
                    Snapshot.GrokAccount g = gs.get(i);
                    name = g.name.length() > 0 ? g.name : "—";
                    if (g.live() && !g.possibly_stale) {
                        // 一律显示剩余：剩余 = 100 - 已用；低于 20% 用暖色提示。
                        double remain = Math.round((100.0 - g.used_percent) * 10) / 10.0;
                        if (remain < 0) remain = 0;
                        if (remain > 100) remain = 100;
                        pct = String.format(java.util.Locale.CHINA, "%.1f%%", remain);
                        pctColor = remain < 10 ? 0xFFFF8A9B : (remain < 20 ? 0xFFFFC46B : C_GROK);
                        reset = grokReset(g.resets_at, big);
                    } else if (g.live()) {
                        pctColor = C_WARN;
                        reset = "数据过期";
                    }
                }
            } catch (Throwable ignore) {
            }
            rv.setTextViewText(names[i], name);
            rv.setTextColor(names[i], gs != null && i < gs.size() ? C_TEXT : C_FAINT);
            rv.setTextViewText(resets[i], reset);
            rv.setTextColor(resets[i], C_FAINT);
            rv.setTextViewText(pcts[i], pct);
            rv.setTextColor(pcts[i], pctColor);
        }
    }

    /** 重置时间转北京时间；小尺寸只给时分，中尺寸给 月-日 时:分（全部来自数据）。 */
    private static String grokReset(String iso, boolean big) {
        try {
            java.time.OffsetDateTime t = java.time.OffsetDateTime.parse(iso)
                    .withOffsetSameInstant(java.time.ZoneOffset.ofHours(8));
            String pattern = big ? "MM-dd HH:mm" : "HH:mm";
            return t.format(java.time.format.DateTimeFormatter.ofPattern(pattern));
        } catch (Exception e) {
            return "—";
        }
    }

    private static String fmt2(double v) {
        return String.format(java.util.Locale.CHINA, "%.2f", v);
    }

    /** 只重绘、不联网。DeepSeek 采样成功后用它把小组件底部那一行立刻刷新。 */
    public static void renderAllFromCache(Context c) {
        try {
            Store.migrate(c);
            AppWidgetManager m = AppWidgetManager.getInstance(c);
            int[] ids = m.getAppWidgetIds(new ComponentName(c, WbWidget.class));
            Snapshot s = readCache(c);
            for (int id : ids) render(c, m, id, s);
        } catch (Throwable t) {
            android.util.Log.w("wbmon", "widget cache render failed: " + t, t);
        }
    }

    /** 与小组件共享的健康度算法（避免依赖 Activity） */
    static int healthOf(Snapshot s) {
        if (s.activeCount <= 0) return -1;
        int water = -1;
        boolean expired = false;
        for (Snapshot.Account a : s.accounts) {
            if (a.disabled) continue;
            if (a.error != null && a.error.length() > 0) continue;
            int p = a.cycleRemainPct();
            if (p >= 0 && (water < 0 || p < water)) water = p;
            if (a.expired) expired = true;
        }
        if (water < 0) water = 70;
        double signRate = s.signedCount * 100.0 / s.activeCount;
        double cred = expired ? 45 : 100;
        int v = (int) Math.round(water * 0.4 + signRate * 0.3 + cred * 0.3);
        return v < 0 ? 0 : (v > 100 ? 100 : v);
    }

    static String accLine(Snapshot.Account a) {
        String mark = a.signedToday ? "\u2713" : "\u2717";
        String name = a.name.length() > 8 ? a.name.substring(0, 8) : a.name;
        String tail = a.cycleRemainPct() >= 0 ? (" · 剩 " + a.cycleRemainPct() + "%") : "";
        return mark + " " + name + "  " + MainActivity.fmtNum(a.balance) + tail;
    }
}
