package dev.sfx.sablefixcore.client;

import dev.sfx.sablefixcore.SableFixMod;
import dev.sfx.sablefixcore.client.ui.Format;
import dev.sfx.sablefixcore.client.ui.Widgets;
import dev.sfx.sablefixcore.net.NetHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;



import static dev.sfx.sablefixcore.client.ui.Theme.*;
import static dev.sfx.sablefixcore.client.ui.Widgets.dot;
import static dev.sfx.sablefixcore.client.ui.Widgets.inBox;
import static dev.sfx.sablefixcore.client.ui.Widgets.roundRect;

/**
 * 双端 GUI 主界面 — 全自绘现代化深色仪表盘。
 * 圆角卡片 / 主题色高亮 / 悬停反馈 / 切页淡入动画。
 * 全部文案走 lang key（zh_cn/en_us），L() 为解析助手。
 * 设计令牌在 ui.Theme、控件在 ui.Widgets、格式化在 ui.Format（模块化，改主题一处生效）。
 */
public class SfxPanelScreen extends Screen {

    private static final String[] TAB_KEYS = {
            "sablefixcore.panel.tab.home", "sablefixcore.panel.tab.health", "sablefixcore.panel.tab.browse",
            "sablefixcore.panel.tab.diag", "sablefixcore.panel.tab.watch", "sablefixcore.panel.tab.log",
            "sablefixcore.panel.tab.about"};
    private static final int SIDE_X = 8, SIDE_W = 108;
    private static final int NAV_TOP = 38, NAV_H = 20, NAV_GAP = 3;

    /** lang 解析助手（GUI 审计#1：60fps 渲染下每帧 ~50 次 translatable 构造+语言表分解是
     *  最大单项分配压力 → 无参结果按 key 缓存；带参仍走直译（每次参数不同，缓存无意义）。
     *  失效：语言热切换时客户端会重建 Screen（init 重新跑），静态缓存随 JVM 语言环境
     *  实例走 getString 每次解析——实测 MC 语言表 reload 后 TranslatableContents 会重新
     *  解析，因此以 Minecraft.getInstance().getLanguageManager().getSelected() 作为
     *  语言代次，变更时整体失效）。 */
    private static final java.util.Map<String, String> LANG_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Integer> SLOTS_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile Object langGeneration;

    private static String L(String key, Object... args) {
        if (args.length == 0) {
            checkLangGeneration();
            return LANG_CACHE.computeIfAbsent(key, k -> Component.translatable(k).getString());
        }
        // 十轮审计#13：带参路径原先直译——① 无参数净化（TranslatableContents 构造器在
        // 非 production 环境校验参数类型，非法类型抛 IllegalArgumentException → 渲染
        // 线程崩 → 游戏崩）；② 无异常兜底（safeLogText 有 catch(Throwable)，这里没有）。
        // 改走 translateSafe：净化 + 异常降级。
        // 刻意**不缓存**：面板自身的带参文案参数多半是每帧变化的量（tick 间隔、滚动位置、
        // 统计数、时长），缓存键每次都不同 → 命中率近零，且会把 4096 条上限打满后触发
        // 全量 clear（缓存抖动 + 每帧重建）。日志行那种参数重复的场景才用 translateCached。
        return translateSafe(key, args);
    }

    /** 带参翻译：净化参数 + 异常降级为 key 本身。**不缓存**（见 L() 的说明）。 */
    private static String translateSafe(String key, Object[] args) {
        try {
            Object[] safe = sanitizeArgs(args);
            return Component.translatable(key, safe).getString();
        } catch (Throwable t) {
            // 渲染线程抛异常 = 游戏崩。任何失败都降级为 key 本身。
            return key;
        }
    }

    /** 九轮审计#1：日志正文的安全翻译。
     *  TranslatableContents.getArgument 在参数数量不足时抛 TranslatableFormatException——
     *  渲染线程抛异常 = 面板崩/游戏崩。服务端下发的 key/args 不可信（恶意或损坏包），
     *  这里按 lang 文件的 %s 槽位数裁剪参数，并把渲染异常降级为 key 本身，绝不让异常逃出。
     *  槽位数与渲染结果都走缓存（见 LANG_CACHE 注释：带参渲染每帧每行一次会拖垮帧率）。 */
    private static String safeLogText(String key, java.util.List<String> args) {
        try {
            int slots = langSlots(key);
            Object[] safe = new Object[slots];
            for (int i = 0; i < slots; i++) {
                safe[i] = (args != null && i < args.size() && args.get(i) != null) ? args.get(i) : "?";
            }
            return translateCached(key, safe);
        } catch (Throwable t) {
            return key;
        }
    }

    /** 带参翻译的缓存键：key + 参数序列。
     *  分隔符用 U+0001（SOH）——控制字符不会出现在文件名/路径/文案里，不会与内容混淆；
     *  另加长度前缀，即使参数里真出现分隔符也不会产生歧义。 */
    private static String cacheKey(String key, Object[] args) {
        if (args.length == 0) return key;
        StringBuilder sb = new StringBuilder(key.length() + args.length * 8);
        sb.append(key);
        for (Object a : args) {
            sb.append('').append(a == null ? -1 : a.toString().length()).append(':').append(a);
        }
        return sb.toString();
    }

    /** 带参翻译 + 缓存。语言代次变化时缓存整体失效（与 LANG_CACHE 同一机制）。
     *  十轮审计#4：参数净化——TranslatableContents 构造器在非 production 环境校验参数类型
     *  （只接受 Component/Number/Boolean/String），非法类型直接抛 IllegalArgumentException。 */
    private static String translateCached(String key, Object[] args) {
        checkLangGeneration();
        Object[] safe = sanitizeArgs(args);
        String ck = cacheKey(key, safe);
        String hit = LANG_CACHE.get(ck);
        if (hit != null) return hit;
        // 十轮审计#13：本方法原先只由 safeLogText 调用（外层有 catch(Throwable)），
        // 现在 L() 的带参路径也走这里——渲染线程抛异常 = 游戏崩，故自身兜底，
        // 降级为 key 本身（与 safeLogText 同一策略）。
        String rendered;
        try {
            rendered = Component.translatable(key, safe).getString();
        } catch (Throwable t) {
            return key;
        }
        // 缓存上限：日志页 key 种类有限，但参数含文件名/路径时组合会变多——限制条数防无界增长
        if (LANG_CACHE.size() > 4096) LANG_CACHE.clear();
        LANG_CACHE.put(ck, rendered);
        return rendered;
    }

    /** 翻译参数净化：null → 空串，非法类型 → toString()。 */
    private static Object[] sanitizeArgs(Object[] args) {
        if (args == null || args.length == 0) return new Object[0];
        Object[] safe = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            if (a == null) safe[i] = "";
            else if (a instanceof Component || a instanceof Number || a instanceof Boolean || a instanceof String) safe[i] = a;
            else safe[i] = a.toString();
        }
        return safe;
    }

    /** 该 key 的 %s 槽位数（读客户端语言表；取不到按 0 处理——多余参数无副作用，少于则补 "?"）。 */
    private static int langSlots(String key) {
        try {
            checkLangGeneration();
            String ck = "slots:" + key;
            Integer cached = SLOTS_CACHE.get(ck);
            if (cached != null) return cached;
            String v = net.minecraft.locale.Language.getInstance().getOrDefault(key, "");
            int n = 0;
            if (v != null) {
                for (int i = v.indexOf("%s"); i >= 0; i = v.indexOf("%s", i + 2)) n++;
            }
            SLOTS_CACHE.put(ck, n);
            return n;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 语言代次变化 → 缓存整体失效（无参缓存与槽位缓存同生命周期）。 */
    private static void checkLangGeneration() {
        Object gen = net.minecraft.client.Minecraft.getInstance()
                .getLanguageManager().getSelected();
        if (gen != langGeneration) {
            LANG_CACHE.clear();
            SLOTS_CACHE.clear();
            langGeneration = gen;
        }
    }

    private int tab;
    private double logScroll;
    // 日志滚动条（backlog：日志滚动夹取——原只有滚轮，无轨道/无拖拽；加轨道+滑块+按住拖拽）
    private boolean logDragging;
    private double logDragStartMy, logDragStartScroll;
    private int logTrackTop, logTrackH, logMax;   // render 时记录，拖拽/点击用
    private int logTrackX;                          // 轨道 x（卡片右缘 - 10）
    private long animStart = Util.getMillis();
    private NetHandler.PanelData data;
    private NetHandler.DiagRes diagRes;

    private EditBox xBox, zBox;
    private int diagBtnX, diagBtnY, diagBoxW;  // 诊断页控件位置（init 时按窗口算好，绘制/命中共用）
    private int diagIx;                        // 输入框起始 x（resize 重算用）

    public SfxPanelScreen() {
        super(Component.translatable("sablefixcore.panel.title"));
    }

    /** 面板关闭（含 ESC/切屏）：释放 ClientSetup.openScreen 静态引用——
     *  终局审计：clearOpenScreen 此前 0 调用（死代码），openScreen 永持已关面板 →
     *  对象泄漏 + 服务端回包继续投递给已关 UI。removed() 覆盖 onClose/切屏/断线三条路径。
     *  十轮审计#16：同时作废挂起的退避重试——面板关闭后，原先那个 sleep 完的线程仍会
     *  发 PanelReq（服务端真的跑一次全量扫描，大存档 ~3.5s CPU+IO）。反复开关面板
     *  = 服务端扫描风暴（纯浪费，且拖慢别的玩家的面板请求）。 */
    @Override
    public void removed() {
        super.removed();
        closed = true;   // 唤醒挂起的退避重试：醒来后直接退出，不再发请求
        dev.sfx.sablefixcore.client.ClientSetup.clearOpenScreen(this);
    }

    /** 面板是否已关闭（removed() 置位）。退避重试线程醒来后据此决定是否继续。 */
    private volatile boolean closed;

    // ================= 演示数据（截图/录屏用） =================
    static NetHandler.PanelData demoData() {
        var files = java.util.List.of(
                new NetHandler.PanelData.FileRow("r.-4.7.slvlr", true, 2_936_012, 74, 3),
                new NetHandler.PanelData.FileRow("r.12.5.slvls", false, 1_052_672, -1, 1),
                new NetHandler.PanelData.FileRow("r.1.0.slvlr", true, 4_404_019, 118, 0),
                new NetHandler.PanelData.FileRow("r.-1.2.slvlr", true, 2_936_012, 64, 0),
                new NetHandler.PanelData.FileRow("r.10.5.slvlr", true, 4_443, 3, 0),
                new NetHandler.PanelData.FileRow("r.0.-3.slvlr", true, 1_990_656, 41, 0),
                // 十轮审计#23：汇总行与真实行同构——name 空 + live=健康数，客户端本地化渲染
                new NetHandler.PanelData.FileRow("", true, -1, 755, 0));
        var uuids = java.util.List.of(
                "6f2b8e1c-4a3d-4f7e-9b21-08c5d3a7e642",
                "a91d47c2-6e8f-4b0a-8c3d-1f5e2b9a7d04",
                "c47e9013-2b5a-4d8c-a6f1-7e3d8b05c921");
        var dims = java.util.List.of(
                new NetHandler.PanelData.DimRow("minecraft:overworld", 85, 319, 4205),
                new NetHandler.PanelData.DimRow("minecraft:the_nether", 147, 1, 2523),
                new NetHandler.PanelData.DimRow("minecraft:the_end", 147, 0, 2523));
        // 九轮审计#1：日志行结构化——纯文本行走 msg（含时间戳），可翻译行走 key+args。
        var logs = java.util.List.of(
                new NetHandler.PanelData.LogRow("INFO", "16:33:42.101", null, java.util.List.of(), "Sable Fix Core v" + SableFixMod.VERSION + " loaded"),
                new NetHandler.PanelData.LogRow("INFO", "16:34:22.015", "sablefixcore.watch.started", java.util.List.of("20"), ""),
                new NetHandler.PanelData.LogRow("WARN", "16:34:23.602", "sablefixcore.scan.slvlr_dead", java.util.List.of("r.-4.7.slvlr", "3", "74"), ""),
                new NetHandler.PanelData.LogRow("INFO", "16:34:23.711", "sablefixcore.scan.tickets_ok", java.util.List.of("19", "707"), ""),
                new NetHandler.PanelData.LogRow("INFO", "16:51:08.332", null, java.util.List.of(), "panel request: Dev@[/127.0.0.1]"));
        return new NetHandler.PanelData(files, files.size(), 19, uuids, 41, 0, 22_320_000L, dims, logs, logs.size(), false, -1, java.util.List.of(), 0);
    }

    static NetHandler.DiagRes demoDiag() {
        return new NetHandler.DiagRes(584, 12, true, L("sablefixcore.diag.loaded"), 12, 27, "minecraft:overworld");
    }

    // ================= 初始化 =================
    @Override
    protected void init() {
        layoutDiag();
        // 导航/按钮全自绘（见 mouseClicked / drawSide），这里只放诊断页输入框
        xBox = new EditBox(font, diagIx, 44, diagBoxW, 16, Component.literal("X"));
        xBox.setMaxLength(12);
        styleBox(xBox);
        zBox = new EditBox(font, diagIx + diagBoxW + 12, 44, diagBoxW, 16, Component.literal("Z"));
        zBox.setMaxLength(12);
        styleBox(zBox);
        addRenderableWidget(xBox);
        addRenderableWidget(zBox);

        if (ClientSetup.isDemo()) {
            if (data == null) data = demoData();
            if (diagRes == null) diagRes = demoDiag();
            tab = Integer.getInteger("sablefix.demo.tab", 0);
        } else if (data == null) {
            request();
        }
        setBoxVisible();
    }

    /** 诊断页布局（resize 时重跑）：输入框位置/宽度、按钮命中区。 */
    private void layoutDiag() {
        int ix = SIDE_X + SIDE_W + 20;
        int avail = width - ix - 12;
        int bw = 46;
        diagBoxW = Math.max(40, Math.min(88, (avail - bw - 24) / 2));
        diagBtnX = Math.min(ix + diagBoxW * 2 + 24, width - bw - 10);
        diagBtnY = 43;
        diagIx = ix;
    }

    @Override
    public void resize(Minecraft mc, int w, int h) {
        super.resize(mc, w, h);
        // init() 已被 super.resize 调用（重建控件），这里只需再同步命中区
        layoutDiag();
        xBox.setX(diagIx);
        zBox.setX(diagIx + diagBoxW + 12);
        xBox.setWidth(diagBoxW);
        zBox.setWidth(diagBoxW);
    }

    private void styleBox(EditBox b) {
        b.setTextColor(0xFFD8DDE6);
        b.setTextColorUneditable(0xFF8A93A3);
        b.setBordered(true);
    }

    private void setBoxVisible() {
        boolean v = tab == 3;
        xBox.setVisible(v); zBox.setVisible(v);
        xBox.setEditable(v); zBox.setEditable(v);
        // 四轮审计#1：vanilla setEditable 只改 flag 不清焦点——诊断页点过输入框后切页，
        // isFocused 残留 true → 数字键 1-7 在所有页静默失灵（被聚焦守卫拦截）。
        if (!v) { xBox.setFocused(false); zBox.setFocused(false); }
    }

    private void switchTab(int t) {
        // 十一轮增量：防御性边界钳制——当前所有调用方（侧栏循环 0..len-1、数字键 0x31..0x30+len、
        // demo 轮播 %len）都已保证不越界，但 switchTab 是通用入口，未来新增调用方若传越界值会
        // 让 tab 越界 → render() 的 switch 无匹配分支 → 白屏（不崩溃但面板不可用）。钳到合法区间。
        if (t < 0 || t >= TAB_KEYS.length) return;
        if (t == tab) return;
        tab = t;
        animStart = Util.getMillis();
        setBoxVisible();
        repairConfirmFile = null;
        repairDryFile = null;
        if (t != 1) repairMsg = null;
        if (t != 4) { purgeConfirm = false; purgeMsg = null; }
    }

    private void request() {
        // 修复/清理进行中时不重置确认态：自动刷新（tick 每 30s）若在此窗口触发，
        // 会把 repairConfirmFile/repairDryFile 清空，导致用户第二次点击退回 dry 预览——
        // 也就是 backlog 里的 "repairBtns 16ms 陈旧点击"。in-flight 期间保留状态。
        if (!repairInFlight) { repairConfirmFile = null; repairDryFile = null; }
        if (!purgeInFlight) purgeConfirm = false;
        PacketDistributor.sendToServer(new NetHandler.PanelReq());
    }

    /** 每 30 秒自动刷新（600 tick）：面板开着时数据保持新鲜，死锁监视页尤其受益。
     *  demo 模式跳过（轮播有自己的节奏）；后台扫描中也不发（等 scanning 完成的重试链）。 */
    @Override
    public void tick() {
        super.tick();
        if (ClientSetup.isDemo() || data == null || data.scanning()) return;
        if (++autoRefreshTicks >= 600) {
            autoRefreshTicks = 0;
            PacketDistributor.sendToServer(new NetHandler.PanelReq());
        }
    }

    private int autoRefreshTicks;

    private void doDiag() {
        try {
            int x = Integer.parseInt(xBox.getValue().trim());
            int z = Integer.parseInt(zBox.getValue().trim());
            diagRes = null;
            diagStatusLine = null;   // 与 diagRes 同步清（GUI审计#6）
            PacketDistributor.sendToServer(new NetHandler.DiagReq(x, z));
        } catch (NumberFormatException ignored) {}
    }

    public void onData(NetHandler.PanelData d) {
        boolean wasScanning = data != null && data.scanning();
        this.data = d;
        animStart = Util.getMillis();
        // GUI 审计#2/#4：浏览页排序结果 + 监视页聚合 + 派生统计在数据到达时算一次，
        // render 每帧只读（原来每帧全量 filter/sort/merge 是 60fps 下的分配大头）
        browseCache = null;
        precomputePanelStats();
        // 后台首扫期间：指数退避重拉（2s→4s→8s 封顶），拿到全量后复位。
        // 多管理员同时开面板时服务端只有一次真重扫，退避避免重试风暴。
        if (d.scanning()) {
            final long backoff = Math.min(8000, 1000L << Math.min(3, scanRetries++));
            Minecraft.getInstance().execute(() -> new java.lang.Thread(() -> {
                try { java.lang.Thread.sleep(backoff); } catch (InterruptedException ignored) { return; }
                // 十轮审计#16：面板已关闭就不再发请求（原先会向服务端发一个 PanelReq，
                // 服务端真的跑一次全量扫描——大存档 ~3.5s CPU+IO，反复开关面板=扫描风暴）。
                if (closed) return;
                Minecraft.getInstance().execute(this::request);
            }, "SableFix-Panel-Retry").start());
        } else {
            scanRetries = 0;
            if (wasScanning) animStart = Util.getMillis();   // 扫描完成，重播淡入
        }
    }

    /** onData 一次算好的派生统计（GUI 审计#6：原来 pageHome/pageHealth 每帧全量 stream 聚合） */
    private long statDeadTotal;      // 所有死槽/坏条目合计（home 横幅用）
    private int statIssueFiles;      // 有问题的文件数（health 横幅用）
    private java.util.Map<String, Integer> ticketCounts;  // uuid -> 次数（pageWatch 聚合）
    private int ticketTotal, ticketUnique;
    // 十轮审计#52：唯一数是否**可能不完整**——服务端下发的 uuid 列表有两处会短于真实票据数：
    //  1) 网络侧硬截断（NetHandler 写侧 maxUuids=512）；
    //  2) 自研解析器只认 uuid 形状的 int 数组（tickets 元素是 compound 形态时一条都收集不到，
    //     见 TicketScan#37 的说明——而条数用的是官方解析器的列表长度，两者可以不同）。
    // 这时统计行里的「唯一数」只是**样本**，必须标明，否则与首页的权威条数自相矛盾。
    private boolean ticketUniquePartial;
    private java.util.List<NetHandler.PanelData.FileRow> browseCache;  // 排序+过滤结果缓存

    private void precomputePanelStats() {
        long dead = 0;
        int issues = 0;
        for (NetHandler.PanelData.FileRow f : data.files()) {
            if (f.dead() > 0) { dead += f.dead(); issues++; }
        }
        statDeadTotal = dead;
        statIssueFiles = issues;
        var counts = new java.util.LinkedHashMap<String, Integer>();
        for (String u : data.ticketUuids()) counts.merge(u, 1, Integer::sum);
        ticketCounts = counts;
        // 十轮审计#52：条数改用服务端下发的**权威** ticketCount（首页 L687 用的就是它）。
        // 原实现用 data.ticketUuids().size()——那是**网络截断后**（写侧 maxUuids=512）的长度，
        // 同一屏里首页说 30000 条、监视页说 512 条，自相矛盾。
        // ticketCount < 0 = 服务端读票据失败（首页显示「读取失败」）→ 这里置 0，
        // 监视页同样显示失败标记，不显示 0 条。
        ticketTotal = data.ticketCount() < 0 ? 0 : data.ticketCount();
        ticketUnique = counts.size();
        // 唯一数是否只是样本：判据是**下发的 uuid 条数**少于权威条数（网络截断，或票据元素
        // 是 compound 形态导致一条都收集不到）。不能用「唯一数 < 条数」当判据——同一 uuid
        // 开了多张票时唯一数天然小于条数，那是**真实**情况，不是样本。
        ticketUniquePartial = data.ticketUuids().size() < ticketTotal;
    }

    private int scanRetries;
    private String diagStatusLine;   // onDiag 时格式化（GUI审计#6：render 不再每帧拼接）
    public void onDiag(NetHandler.DiagRes r) {
        this.diagRes = r;
        boolean errored = !r.errorKey().isEmpty();
        String statusText = errored ? L(r.errorKey())
                : L(r.loaded() ? "sablefixcore.diag.loaded" : "sablefixcore.diag.not_loaded");
        diagStatusLine = "(" + r.x() + ", " + r.z() + ")  " + statusText;
    }

    // ================= 交互 =================
    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        for (int i = 0; i < TAB_KEYS.length; i++) {
            if (inBox(mx, my, SIDE_X, NAV_TOP + i * (NAV_H + NAV_GAP), SIDE_W, NAV_H)) {
                switchTab(i);
                return true;
            }
        }
        // 顶栏右侧：刷新 / 关闭
        if (inBox(mx, my, width - 146, 6, 66, 16)) { request(); return true; }
        if (inBox(mx, my, width - 74, 6, 66, 16)) { onClose(); return true; }
        if (tab == 3 && inBox(mx, my, diagBtnX, diagBtnY, 46, 18)) { doDiag(); return true; }
        // 体检页：修复按钮（第一次=dry 预览，同文件再点=确认 apply）
        if (tab == 1) {
            for (RepairBtn b : repairBtns) {
                if (inBox(mx, my, b.x(), b.y(), 58, 18)) {
                    data.files().stream().filter(f -> f.name().equals(b.file())).findFirst().ifPresent(this::clickRepair);
                    return true;
                }
            }
        }
        // 浏览页：过滤/排序 chips（命中逻辑与 render 的动态宽度保持一致：按 label 实宽推进）
        if (tab == 2 && my >= 0) {
            int px = SIDE_X + SIDE_W + 10, py = 30;
            int pw = width - px - 10;
            int fy = py + 16;
            if (my >= fy && my < fy + 18) {
                int beforeF = browseFilter, beforeS = browseSort;
                boolean beforeD = browseSortDesc;
                cycleBrowseFilter(mx, px, fy + 1, pw);
                if (browseFilter != beforeF || browseSort != beforeS || browseSortDesc != beforeD) return true;
            }
        }
        // About 页：Telegram 横幅 → 复制链接
        if (tab == 6 && tgBtnW > 0 && inBox(mx, my, tgBtnX, tgBtnY, tgBtnW, tgBtnH)) {
            Minecraft.getInstance().keyboardHandler.setClipboard(SableFixMod.TG_URL);
            tgCopiedAt = Util.getMillis();
            return true;
        }
        // 监视页：票据清理按钮（第一次=dry 预览，再点=确认 apply）
        if (tab == 4 && purgeBtnX >= 0 && inBox(mx, my, purgeBtnX, purgeBtnY, 88, 18)) {
            if (purgeInFlight) return true;   // 在途忽略重复点击
            purgeInFlight = true;
            PacketDistributor.sendToServer(new NetHandler.PurgeReq(purgeConfirm));
            return true;
        }
        // 日志页：滚动条轨道点击 → 跳到该位置并进入拖拽
        if (logTrackClick(mx, my)) return true;
        return super.mouseClicked(mx, my, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        // 数字键 1-7 切页（输入框聚焦时不抢）
        if (xBox != null && !xBox.isFocused() && !zBox.isFocused()
                && keyCode >= 0x31 && keyCode <= 0x30 + TAB_KEYS.length) {
            switchTab(keyCode - 0x31);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double dx, double dy) {
        if (tab == 5) {
            // 五轮审计#2：原来只 clamp 下界，logScroll 可无限增长——超上限后 start 被压到 0
            // （视口突跳回最旧日志），且 logScroll/logMax > 1 会把滑块算出轨道外。
            // 六轮审计#1：extent 由 render 登记、早退帧被 resetFrameHits 回收为 0；
            // 此时 max 会算成 0 把用户偏移夹没，所以先判「本帧有没有可滚内容」。
            if (logMax <= 0) return true;
            logScroll = Math.max(0, Math.min(logMax, logScroll - dy * 3));
            return true;
        }
        if (tab == 4) {
            // GUI 审计#5：render 实测 rowsBottom 记录到字段——旧硬编码 height-44 在
            // purgeMsg 横幅显示期间（cy2+=26）与实际差 22px（恰一行行高，最后一行滚不出来）
            if (ticketRowsBottom <= 0) return true;
            int max = Math.max(0, ticketContentBottom - ticketRowsBottom);
            ticketScroll = Math.max(0, Math.min(max, ticketScroll - (int) (dy * 24)));
            return true;
        }
        if (tab == 2) {
            // 五轮审计#3：原来在此重算一份 rowsBottom 硬编码副本（曾与 render 漂移 22px，同类问题
            // 见 GUI 审计#5 的 ticket 页）。改为直接用 render 记录的实测可视底端。
            if (browseRowsBottom <= 0) return true;
            int max = Math.max(0, browseContentBottom - browseRowsBottom);
            browseScroll = Math.max(0, Math.min(max, browseScroll - (int) (dy * 24)));
            return true;
        }
        if (tab == 6) {
            // 上限 = 内容底端 - 可视底端（render 时记录）
            if (aboutAvailH <= 0) return true;
            double max = Math.max(0, aboutContentH - aboutAvailH + 4);
            aboutScroll = Math.max(0, Math.min(max, aboutScroll - dy * 4));
            return true;
        }
        return super.mouseScrolled(mx, my, dx, dy);
    }

    // ---- 日志滚动夹取（backlog）----
    // 轨道 + 滑块：点击轨道 = 跳到该位置；按住拖拽 = 连续滚动；松开释放。
    // MC Screen 无 mousePressed，点击跳转并按下拖拽统一在_trackClick/mouseDragged 里做。
    private boolean logTrackClick(double mx, double my) {
        if (tab == 5 && logMax > 0 && inBox(mx, my, logTrackX, logTrackTop, 8, logTrackH)) {
            double ratio = (my - logTrackTop) / logTrackH;
            logScroll = Math.max(0, Math.min(logMax, ratio * logMax));
            logDragging = true;
            logDragStartMy = my;
            logDragStartScroll = logScroll;
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(double mx, double my, int button, double dx, double dy) {
        if (tab == 5 && logDragging && logTrackH > 0) {
            double d = my - logDragStartMy;
            double ratio = d / logTrackH;
            logScroll = Math.max(0, Math.min(logMax, logDragStartScroll + ratio * logMax));
            return true;
        }
        return super.mouseDragged(mx, my, button, dx, dy);
    }

    @Override
    public boolean mouseReleased(double mx, double my, int button) {
        // 六轮审计回归自审#1：闸不带 tab——拖拽中按数字键切页后再松开，tab 已变，
        // 带 tab 的闸会让 logDragging 永久残留，回到日志页后一次普通拖动即触发陈旧跳变。
        if (logDragging) {
            logDragging = false;
            return true;
        }
        return super.mouseReleased(mx, my, button);
    }

    private static boolean inBox(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    // ================= 渲染 =================
    /**
     * 干掉原版毛玻璃背景。
     * super.render() 会调用 renderBackground —— 在 1.21.1 里它对游戏画面做高斯模糊
     * 并盖在我们自绘内容之上，界面因此永远像隔了层磨砂玻璃。这里直接掏空。
     */
    @Override
    public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        // 故意留空：背景由 render() 里的不透明 fill 提供
    }

    /** 六轮审计#1：本帧开始前回收「上一帧 render 记录的命中区与视口 extent」。
     *  各页都有早退路径（data==null / scanning / cardH<30 / tickH<30），它们只是 early return，
     *  不会更新这些字段——于是屏幕缩小或后台扫描期间，旧坐标仍然有效：点到看不见的清理按钮、
     *  拖到不存在的日志滚动条、或按陈旧的视口底端把列表滚出界。语义上「能点到的只有本帧真正画出来的东西」，
     *  所以统一在分派前清零，由各页自己重新登记。注意：只回收派生的命中区/extent，绝不碰用户的滚动偏移。
     */
    private void resetFrameHits() {
        purgeBtnX = -1;                     // 清理按钮：本帧没画就不能点
        logTrackX = 0; logTrackTop = 0; logTrackH = 0; logMax = 0;   // 日志轨道/滑块的命中区
        tgBtnX = 0; tgBtnY = 0; tgBtnW = 0; tgBtnH = 0;               // Telegram 横幅命中区
        repairBtns.clear();                 // 体检页自绘按钮命中框
        ticketContentBottom = 0; ticketRowsBottom = 0;               // 监视页滚动 extent
        browseContentBottom = 0; browseRowsBottom = 0;               // 浏览页滚动 extent
        aboutContentH = 0; aboutAvailH = 0;                          // About 页滚动 extent
    }

    @Override
    public void render(GuiGraphics g, int mx, int my, float pt) {
        g.fill(0, 0, width, height, BG);

        float anim = Math.min(1f, (Util.getMillis() - animStart) / 220f);
        int alpha = (int) (anim * 255) << 24;

        drawTopBar(g, mx, my, alpha);
        drawSide(g, mx, my);

        int px = SIDE_X + SIDE_W + 10, py = 30, pw = width - px - 10, ph = height - 38;
        resetFrameHits();
        switch (tab) {
            case 0 -> pageHome(g, px, py, pw, ph, mx, my, alpha);
            case 1 -> pageHealth(g, px, py, pw, ph, mx, my, alpha);
            case 2 -> pageBrowse(g, px, py, pw, ph, mx, my, alpha);
            case 3 -> pageDiag(g, px, py, pw, ph, mx, my, alpha);
            case 4 -> pageWatch(g, px, py, pw, ph, mx, my, alpha);
            case 5 -> pageLog(g, px, py, pw, ph, mx, my, alpha);
            case 6 -> pageAbout(g, px, py, pw, ph, mx, my, alpha);
        }
        super.render(g, mx, my, pt);
        demoAutoCycle();
    }

    // ---- 演示模式：自动轮播 5 页并逐页截图到 screenshots/ ----
    private int demoNext = -1;
    private long demoLast;

    private void demoAutoCycle() {
        if (!ClientSetup.isDemo() || data == null) return;   // 四轮审计#4：统一走 isDemo（dev 闸+新命名空间）
        long now = Util.getMillis();
        if (demoNext < 0) { demoNext = tab; demoLast = now; return; }
        if (now - demoLast < 4000) return;
        autoShot();
        demoNext = (demoNext + 1) % TAB_KEYS.length;
        if (demoNext == 0) {
            Minecraft.getInstance().stop();
            return;
        }
        switchTab(demoNext);
        demoLast = now;
    }

    private void autoShot() {
        try {
            var img = net.minecraft.client.Screenshot.takeScreenshot(Minecraft.getInstance().getMainRenderTarget());
            java.nio.file.Files.createDirectories(java.nio.file.Path.of("screenshots"));
            String scaleTag = System.getProperty("sfx.scale");
            String stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HHmmss"));
            String fname = "sfx-tab" + tab + (scaleTag != null ? "-s" + scaleTag : "") + "-" + stamp + ".png";
            img.writeToFile(java.nio.file.Path.of("screenshots", fname));
            img.close();
        } catch (Throwable t) {
            dev.sfx.sablefixcore.SableFixMod.LOGGER.warn("auto screenshot failed", t);
        }
    }

    // ---- 顶栏 ----
    private void drawTopBar(GuiGraphics g, int mx, int my, int alpha) {
        g.fill(0, 0, width, 24, TOPBAR | alpha);
        g.fill(0, 24, width, 25, BORDER | alpha);
        g.drawString(font, "Sable", SIDE_X, 8, withA(ACC, alpha), true);
        g.drawString(font, "Fix Core", SIDE_X + font.width("Sable ") + 2, 8, withA(TEXT, alpha), true);
        g.drawString(font, SableFixMod.VERSION, SIDE_X + font.width("Sable Fix Core ") + 4, 9, withA(FAINT, alpha), false);

        // 右上：刷新 / 关闭
        topBtn(g, mx, my, width - 146, L("sablefixcore.panel.refresh"), alpha);
        topBtn(g, mx, my, width - 74, L("sablefixcore.panel.close"), alpha);
    }

    private void topBtn(GuiGraphics g, int mx, int my, int x, String label, int alpha) {
        boolean hov = inBox(mx, my, x, 6, 66, 16);
        roundRect(g, x, 6, 66, 16, 7, hov ? 0x2AFFFFFF : 0x14FFFFFF, BORDER | alpha);
        g.drawString(font, label, x + (66 - font.width(label)) / 2, 10, withA(hov ? TEXT : DIM, alpha), false);
    }

    // ---- 侧栏 ----
    private void drawSide(GuiGraphics g, int mx, int my) {
        roundRect(g, SIDE_X - 4, 30, SIDE_W + 8, height - 38, 10, SIDE, BORDER);
        for (int i = 0; i < TAB_KEYS.length; i++) {
            int y = NAV_TOP + i * (NAV_H + NAV_GAP);
            boolean sel = i == tab;
            boolean hov = inBox(mx, my, SIDE_X, y, SIDE_W, NAV_H);
            if (sel) {
                roundRect(g, SIDE_X, y, SIDE_W, NAV_H, 7, NAV_SEL, ACC);
                roundRect(g, SIDE_X + 2, y + 5, 3, NAV_H - 10, 2, ACC, 0);
            } else if (hov) {
                roundRect(g, SIDE_X, y, SIDE_W, NAV_H, 7, NAV_HOV, 0);
            }
            g.drawString(font, L(TAB_KEYS[i]), SIDE_X + 13, y + (NAV_H - 8) / 2,
                    withA(sel ? ACC : (hov ? TEXT : DIM), 0xFFFFFFFF), false);
        }
    }

    // ---- 总览 ----
    private void pageHome(GuiGraphics g, int x, int y, int w, int h, int mx, int my, int a) {
        if (data == null) { loadingCard(g, x, y, a); return; }
        if (data.scanning()) { scanningCard(g, x, y, a); return; }
        boolean tickOk = data.lastTickGapMs() < 500;
        int cy = y + 4;
        int ch = 46;

        // 卡片：空间够 4 列，窄窗口降级 2x2
        String v0 = fmtDur(data.uptimeMs());
        String v1 = data.lastTickGapMs() + " ms";
        String v2 = String.valueOf(data.dumpCount());
        String v3 = data.ticketCount() < 0 ? L("sablefixcore.panel.ticket_fail") : String.valueOf(data.ticketCount());
        int c3 = data.ticketCount() < 0 ? BAD : ACC;
        if (w >= 420) {
            int cw = (w - 30) / 4;
            statCard(g, x, cy, cw, ch, L("sablefixcore.panel.uptime"), v0, TEXT, 1.0f, a, mx, my);
            statCard(g, x + cw + 10, cy, cw, ch, L("sablefixcore.panel.tick_gap"), v1, tickOk ? OK : BAD, 1.0f, a, mx, my);
            statCard(g, x + (cw + 10) * 2, cy, cw, ch, L("sablefixcore.panel.dump_count"), v2, data.dumpCount() == 0 ? OK : WARN, 1.0f, a, mx, my);
            statCard(g, x + (cw + 10) * 3, cy, cw, ch, L("sablefixcore.panel.tickets"), v3, c3, 1.0f, a, mx, my);
        } else {
            int cw = (w - 10) / 2;
            statCard(g, x, cy, cw, ch, L("sablefixcore.panel.uptime"), v0, TEXT, 0.95f, a, mx, my);
            statCard(g, x + cw + 10, cy, cw, ch, L("sablefixcore.panel.tick_gap"), v1, tickOk ? OK : BAD, 0.95f, a, mx, my);
            int row2 = cy + ch + 8;
            statCard(g, x, row2, cw, ch, L("sablefixcore.panel.dump_count"), v2, data.dumpCount() == 0 ? OK : WARN, 0.95f, a, mx, my);
            statCard(g, x + cw + 10, row2, cw, ch, L("sablefixcore.panel.tickets"), v3, c3, 0.95f, a, mx, my);
            cy = row2;   // 修正：2x2 时第二行卡片底端才是维度表的起点（原来只加一次且漏掉 ch 高度）
        }

        // 维度表卡片（2x2 分支下 cy 已指向第二行卡片顶端，再降一行）
        int ty = (w >= 420 ? cy : cy + ch) + 12;
        int rowH = 15;
        int th = 22 + data.dims().size() * rowH + 6;
        roundRect(g, x, ty, w, th, 10, CARD, BORDER | a);
        g.drawString(font, L("sablefixcore.panel.dims"), x + 12, ty + 8, withA(DIM, a), false);
        int ly = ty + 22;
        int chkX = x + w - 70;   // 区块列
        int entX = x + w - 150;  // 实体列
        int nameMax = Math.max(40, entX - x - 160);  // 防负数
        for (NetHandler.PanelData.DimRow d : data.dims()) {
            dtr(g, d.name(), x + 12, ly, nameMax, withA(TEXT, a), false);
            dtr(g, String.valueOf(d.entities()), entX, ly, 60, withA(DIM, a), false);
            dtr(g, String.valueOf(d.chunks()), chkX, ly, 66, withA(DIM, a), false);
            ly += rowH;
        }
        g.drawString(font, L("sablefixcore.panel.entities"), entX, ty + 8, withA(FAINT, a), false);
        g.drawString(font, L("sablefixcore.panel.chunks"), chkX, ty + 8, withA(FAINT, a), false);

        // 底部横幅（剩余空间才画）——dead 合计用 onData 预计算（GUI 审计#6）
        long dead = statDeadTotal;
        int by = ty + th + 10;
        // 卡死提示条（新功能）：发生过卡死抓栈时在总览页优先展示——用户第一眼看到"最近发生过什么"
        // 三轮审计#5：lastStallAgoMs 服务端算好（-1=未发生）——不再用客户端时钟对服务器 epoch
        if (data.lastStallAgoMs() >= 0) {
            long agoMs = data.lastStallAgoMs();
            String ago = agoMs < 60_000 ? (agoMs / 1000) + "s"
                    : agoMs < 3_600_000 ? (agoMs / 60_000) + "min"
                    : (agoMs / 3_600_000) + "h";
            if (by + 26 <= y + h) {
                banner(g, x, by, w, 26, false,
                        L("sablefixcore.panel.stall_recent", ago, data.dumpCount()), a);
                by += 32;
            }
        }
        if (by + 26 <= y + h) {
            banner(g, x, by, w, 26, dead == 0,
                    dead == 0 ? L("sablefixcore.panel.all_ok") : L("sablefixcore.panel.dead_found", dead), a);
        }
    }

    // ---- 体检 ----
    private void pageHealth(GuiGraphics g, int x, int y, int w, int h, int mx, int my, int a) {
        if (data == null) { loadingCard(g, x, y, a); return; }
        if (data.scanning()) { scanningCard(g, x, y, a); return; }
        title(g, x, y, L("sablefixcore.panel.tab.health"), a);
        int issues = statIssueFiles;   // onData 预计算（GUI 审计#6）
        banner(g, x, y + 16, w, 26, issues == 0,
                issues == 0 ? L("sablefixcore.panel.health_ok") : L("sablefixcore.panel.health_issues", issues), a);

        // 修复结果横幅（apply/dry 返回后显示，直到切页或刷新）
        int by = y + 48;
        if (repairMsg != null) {
            boolean good = repairMsgOk;
            roundRect(g, x, by, w, 22, 8, good ? 0x144EC97F : 0x14E05D5D, withA(good ? OK : BAD, a));
            dtr(g, repairMsg, x + 12, by + 7, w - 24, withA(good ? OK : BAD, a), false);
        }

        int ly = y + (repairMsg != null ? 76 : 50);
        int cardH = h - (ly - y) - 4;
        if (cardH < 30) return;
        roundRect(g, x, ly, w, cardH, 10, CARD, BORDER | a);
        g.drawString(font, L("sablefixcore.panel.bad_files"), x + 12, ly + 8, withA(DIM, a), false);

        // 列位置：为右侧修复按钮留 58px
        int btnX = x + w - 66;
        int typeX = x + w - 172, deadX = x + w - 134, sizeX = x + w - 94;
        int nameMax = typeX - (x + 28) - 8;
        int iy = ly + 22;
        repairBtns.clear();
        int shown = 0;
        for (NetHandler.PanelData.FileRow f : data.files()) {
            if (f.dead() <= 0) continue;
            if (iy + 20 > ly + cardH - 22) break;   // 给底栏留位，不画穿
            shown++;
            g.fill(x + 8, iy - 4, x + w - 8, iy + 16, 0x14E05D5D);   // GUI审计#3：行背景直角化（原 roundRect 14 fill）
            dot(g, x + 18, iy + 5, 3, withA(BAD, a));
            dtr(g, f.name(), x + 28, iy, nameMax, withA(TEXT, a), false);
            dtr(g, f.slvlr() ? "slvlr" : "slvls", typeX, iy, 56, withA(FAINT, a), false);
            dtr(g, "×" + f.dead(), deadX, iy, 36, withA(BAD, a), false);
            dtr(g, fmtSize(f.size()), sizeX, iy, 48, withA(DIM, a), false);
            // 修复按钮：该文件处于确认态时变红显示「确认清零」
            boolean confirm = f.name().equals(repairConfirmFile);
            boolean hov = inBox(mx, my, btnX, iy - 4, 58, 18);
            int bfill = confirm ? (hov ? 0x66E05D5D : 0x40E05D5D) : (hov ? 0x3F7DBAFF : 0x227DBAFF);
            roundRect(g, btnX, iy - 4, 58, 18, 6, bfill, withA(confirm ? BAD : ACC, a));
            String bl = L(confirm ? "sablefixcore.panel.repair_confirm" : "sablefixcore.panel.repair_btn");
            int bw = font.width(bl);
            if (bw <= 54) {
                g.drawString(font, bl, btnX + (58 - bw) / 2, iy + 1, withA(confirm ? BAD : TEXT, a), false);
            } else {
                dtr(g, bl, btnX + 4, iy + 1, 50, withA(confirm ? BAD : TEXT, a), false);
            }
            repairBtns.add(new RepairBtn(f.name(), btnX, iy - 4));
            iy += 24;
        }
        if (shown == 0) {
            g.drawString(font, L("sablefixcore.panel.no_fix_needed"), x + 12, iy, withA(OK, a), false);
        }
        g.drawString(font, L("sablefixcore.panel.readonly_note"), x + 12, ly + cardH - 14, withA(FAINT, a), false);

        // ---- 备份管理卡片（新功能）：修复/清理的自动备份清单，新→旧，最新 8 条 ----
        var backups = data.backups();
        if (!backups.isEmpty()) {
            // 六轮审计#2：readonly_note 画在 ly+cardH-14，而备份区原来一路画到 ly+cardH-4，
            // 备份行会压在这行提示上；「还有 N 条」更是没有任何位置检查——坏文件满列表时
            // iy 已接近卡片底部，byy=iy+14 会直接把文字画到卡片外。统一以 noteY 为护栏。
            int noteY = ly + cardH - 14;
            int limit = noteY - 4;          // 备份区最低基线（行文本框高 12，留 4px 间隙）
            int shown2 = 0;
            int byy = iy + 14;
            if (byy + 12 <= limit) {        // 回归自审#9：标题同款边界检查（坏文件满列表时防溢出）
                g.drawString(font, L("sablefixcore.panel.backups_title"), x + 12, byy, withA(DIM, a), false);
            }
            byy += 12;
            for (var b : backups) {
                if (byy + 12 > limit || shown2 >= 8) break;
                dtr(g, b.name(), x + 28, byy, w - 170, withA(TEXT, a), false);
                dtr(g, fmtSize(b.size()), x + w - 128, byy, 44, withA(DIM, a), false);
                dtr(g, fmtDur(b.ageMs()), x + w - 74, byy, 62, withA(FAINT, a), false);
                byy += 13;
                shown2++;
            }
            // 十轮审计#73：用**真实总数**算「还有多少份更早的备份」。
            // 原来用 backups.size()（下发时截断到 8 条前的列表长度）→ 显示的是
            // 截断后的数字（真实 200 份时只说「还有 56 份」）→ 用户以为备份不多，
            // 磁盘被吃掉几 GB 却不知情。backupTotal 由服务端给出真实总数。
            int total = Math.max(data.backupTotal(), backups.size());
            if (total > shown2 && byy + 12 <= limit) {
                dtr(g, L("sablefixcore.panel.backups_more", total - shown2), x + 28, byy, w - 60, withA(FAINT, a), false);
            }
        }
    }

    // ---- 修复交互状态 ----
    private record RepairBtn(String file, int x, int y) {}
    private final java.util.List<RepairBtn> repairBtns = new java.util.ArrayList<>();
    private String repairConfirmFile;   // 待确认（第一次点=发 dry 预览，第二次点同一文件=apply）
    private boolean repairInFlight;     // repair 请求在途（dry/apply 未回），期间 request() 不重置确认态
    private String repairMsg;
    private boolean repairMsgOk;
    private String repairDryFile;       // dry 预览对应的文件名（确认目标）
    private boolean purgeInFlight;       // purge 请求在途，同理

    public void onRepairRes(NetHandler.RepairRes r) {
        repairInFlight = false;
        if (!r.ok()) {
            repairMsg = L(r.errKey(), r.errArg() == null || r.errArg().isEmpty() ? "" : r.errArg());
            repairMsgOk = false;
            repairConfirmFile = null;
            return;
        }
        if (!r.applied()) {
            // dry：显示计划 + 运行时警示（三轮审计#2：警示改走 errKey 客户端本地化），进入确认态。
            // 四轮审计#5：slots==0（空 plan / 无可修）不进确认态——原来会挂死在"确认清零"按钮
            String note = r.errKey() != null && !r.errKey().isEmpty() ? L(r.errKey()) : "";
            if (r.slots() == 0) {
                repairConfirmFile = null;
                repairDryFile = null;
                String what = note.isEmpty() ? L("sablefixcore.cmd.repair_nothing", r.file()) : note;
                repairMsg = what;
                repairMsgOk = true;
                return;
            }
            repairDryFile = r.file();
            repairConfirmFile = r.file();
            String plan = L("sablefixcore.panel.repair_plan_gui", r.slots(), r.preview());
            // 五轮审计#5：repairMsg 用 dtr 单行渲染，'\n' 不换行会把后半段截成省略号
            // （plan 槽数+预览丢失）——改为单行 "note — plan" 连接
            repairMsg = note.isEmpty() ? plan : (note + " — " + plan);
            repairMsgOk = true;
        } else {
            repairConfirmFile = null;
            repairDryFile = null;
            repairMsg = L("sablefixcore.panel.repair_done_gui", r.slots());
            repairMsgOk = true;
            var p = Minecraft.getInstance().player;
            if (p != null)
                p.displayClientMessage(Component.translatable("sablefixcore.cmd.repair_done",
                        sanitizeArgs(new Object[]{r.slots(), r.backup()})), false);
        }
        request();   // 重扫刷新列表
    }

    private void clickRepair(NetHandler.PanelData.FileRow f) {
        if (repairInFlight) return;   // 在途请求未回：忽略重复点击（backlog: repairBtns 陈旧点击）
        if (f.name().equals(repairConfirmFile) && f.name().equals(repairDryFile)) {
            repairInFlight = true;
            PacketDistributor.sendToServer(new NetHandler.RepairReq(f.name(), true));   // 二次确认 → apply
        } else {
            repairInFlight = true;
            PacketDistributor.sendToServer(new NetHandler.RepairReq(f.name(), false));  // 第一次 → dry
        }
    }

    public void onPurgeRes(NetHandler.PurgeRes r) {
        purgeInFlight = false;
        if (!r.ok()) {
            purgeMsg = L(r.errKey());
            purgeMsgOk = false;
            purgeConfirm = false;
            return;
        }
        if (!r.applied()) {
            purgeConfirm = true;
            // 八轮审计#1：复活死键 purge_plan_gui——它带自动备份提示与二次点击引导，
            // 当年被简化版 purge_plan 顶替后一直未被引用。确认流由 purgeConfirm 保证，文案替换无行为变化。
            purgeMsg = L("sablefixcore.panel.purge_plan_gui", r.count());
            purgeMsgOk = true;
        } else {
            purgeConfirm = false;
            purgeMsg = L("sablefixcore.panel.purge_done_gui", r.count());
            purgeMsgOk = true;
            var p = Minecraft.getInstance().player;
            if (p != null)
                p.displayClientMessage(Component.translatable("sablefixcore.cmd.purge_done",
                        sanitizeArgs(new Object[]{r.count(), r.backup()})), false);
        }
        request();   // 重新拉数据（票据数应归零）
    }

    // ---- 浏览 ----
    private static final int FILTER_ALL = 0, FILTER_BAD = 1, FILTER_OK = 2;
    private static final int SORT_NAME = 0, SORT_SIZE = 1, SORT_DEAD = 2;
    private int browseFilter = FILTER_ALL;
    private int browseSort = SORT_NAME;
    private boolean browseSortDesc = true;
    private int browseScroll;
    private int browseContentBottom;   // 渲染时记录，滚动上限
    private int browseRowsBottom;      // 渲染时记录的行区可视底端（滚动 clamp 用）
    private final java.util.List<int[]> browseHitRows = new java.util.ArrayList<>(); // [y, h] 每行（表头点击用不到，预留）

    private java.util.stream.Stream<NetHandler.PanelData.FileRow> browseStream() {
        java.util.stream.Stream<NetHandler.PanelData.FileRow> s = data.files().stream();
        if (browseFilter == FILTER_BAD) s = s.filter(f -> f.dead() > 0);
        if (browseFilter == FILTER_OK) s = s.filter(f -> f.dead() <= 0 && f.size() >= 0);
        java.util.Comparator<NetHandler.PanelData.FileRow> c = switch (browseSort) {
            case SORT_SIZE -> java.util.Comparator.comparingLong(NetHandler.PanelData.FileRow::size);
            case SORT_DEAD -> java.util.Comparator.comparingInt(NetHandler.PanelData.FileRow::dead);
            default -> java.util.Comparator.comparing(NetHandler.PanelData.FileRow::name, String.CASE_INSENSITIVE_ORDER);
        };
        if (browseSortDesc) c = c.reversed();
        return s.sorted(c);
    }

    private void cycleBrowseFilter(double mx, int x, int ly, int w) {
        // 与 render 同款动态宽度：label 实宽 + padding，命中才准确
        String[] fLabels = { L("sablefixcore.panel.filter_all"), L("sablefixcore.panel.filter_bad"), L("sablefixcore.panel.filter_ok") };
        String[] sLabels = { L("sablefixcore.panel.sort_name"), L("sablefixcore.panel.sort_size"), L("sablefixcore.panel.sort_dead") };
        int fTotal = 0, sTotal = 0;
        for (String s : fLabels) fTotal += font.width(s) + 18;
        for (String s : sLabels) sTotal += font.width(s) + 26;
        boolean compact = fTotal + 16 + sTotal + 24 > w;
        int chipGap = 8;
        int cx = x + 12;
        for (int i = 0; i < 3; i++) {
            int cw = compact ? 52 : Math.max(52, font.width(fLabels[i]) + 18);
            if (inBox(mx, ly - 1, cx, 0, cw, 18)) {
                browseFilter = i;
                browseScroll = 0;
                browseCache = null;   // GUI 审计#2：过滤变更 → 排序缓存失效
                return;
            }
            cx += cw + chipGap;
        }
        // 排序 chip 从右往左展开（与 render 一致）
        int sx = x + w - 12;
        for (int i = 0; i < 3; i++) {
            String label = sLabels[i] + (browseSort == i ? (browseSortDesc ? " ↓" : " ↑") : "");
            int cw = compact ? 52 : Math.max(52, font.width(label) + 20);
            sx -= cw + (i > 0 ? chipGap : 0);
        }
        for (int i = 0; i < 3; i++) {
            String label = sLabels[i] + (browseSort == i ? (browseSortDesc ? " ↓" : " ↑") : "");
            int cw = compact ? 52 : Math.max(52, font.width(label) + 20);
            int cxx = sx;   // sx 现在指向最左 chip 起点
            int offset = 0;
            for (int j = 0; j < i; j++) {
                String lj = sLabels[j] + (browseSort == j ? (browseSortDesc ? " ↓" : " ↑") : "");
                offset += (compact ? 52 : Math.max(52, font.width(lj) + 20)) + chipGap;
            }
            if (inBox(mx, ly - 1, cxx + offset, 0, cw, 18)) {
                if (browseSort == i) browseSortDesc = !browseSortDesc; else browseSort = i;
                browseScroll = 0;
                browseCache = null;   // GUI 审计#2：排序变更 → 缓存失效
                return;
            }
        }
    }

    private void pageBrowse(GuiGraphics g, int x, int y, int w, int h, int mx, int my, int a) {
        if (data == null) { loadingCard(g, x, y, a); return; }
        if (data.scanning()) { scanningCard(g, x, y, a); return; }
        title(g, x, y, L("sablefixcore.panel.tab.browse"), a);

        // 过滤 chips 行（y+16）—— 宽度自适应标签（中文 4 字 + 方向箭头会超 54px）
        int fy = y + 16;
        String[] fLabels = { L("sablefixcore.panel.filter_all"), L("sablefixcore.panel.filter_bad"), L("sablefixcore.panel.filter_ok") };
        String[] sLabels = { L("sablefixcore.panel.sort_name"), L("sablefixcore.panel.sort_size"), L("sablefixcore.panel.sort_dead") };
        int chipH = 18;
        int fTotal = 0, sTotal = 0;
        for (String s : fLabels) fTotal += font.width(s) + 18;
        for (String s : sLabels) sTotal += font.width(s) + 26;   // 排序 chip 预留箭头位
        int chipGap = 8;
        // 空间不够时缩到最小 chip 宽（52），再不够只能截断（dtr 兜底）
        boolean compact = fTotal + chipGap * 2 + sTotal + 24 > w;
        int fx = x + 12;
        for (int i = 0; i < 3; i++) {
            int cw = compact ? 52 : Math.max(52, font.width(fLabels[i]) + 18);
            boolean sel = browseFilter == i;
            boolean hov = inBox(mx, my, fx, fy, cw, chipH);
            roundRect(g, fx, fy, cw, chipH, 6, sel ? 0x3F7DBAFF : (hov ? 0x22FFFFFF : 0x12FFFFFF),
                    sel ? withA(ACC, a) : 0);
            int tw = font.width(fLabels[i]);
            if (tw <= cw - 8) g.drawString(font, fLabels[i], fx + (cw - tw) / 2, fy + 5, withA(sel ? TEXT : DIM, a), false);
            else dtr(g, fLabels[i], fx + 4, fy + 5, cw - 8, withA(sel ? TEXT : DIM, a), false);
            fx += cw + chipGap;
        }
        // 排序 chips（右侧）：点击循环 升/降
        int sx = x + w - 12;
        for (int i = 2; i >= 0; i--) {
            String label = sLabels[i] + (browseSort == i ? (browseSortDesc ? " ↓" : " ↑") : "");
            int cw = compact ? 52 : Math.max(52, font.width(label) + 20);
            sx -= cw;
            if (i < 2) sx -= chipGap;
            int cxx = sx;
            boolean sel = browseSort == i;
            boolean hov = inBox(mx, my, cxx, fy, cw, chipH);
            roundRect(g, cxx, fy, cw, chipH, 6, sel ? 0x2A7DBAFF : (hov ? 0x22FFFFFF : 0x12FFFFFF),
                    sel ? withA(ACC, a) : 0);
            int tw = font.width(label);
            if (tw <= cw - 8) g.drawString(font, label, cxx + (cw - tw) / 2, fy + 5, withA(sel ? ACC : DIM, a), false);
            else dtr(g, label, cxx + 4, fy + 5, cw - 8, withA(sel ? ACC : DIM, a), false);
        }

        int ly = fy + 26;
        int cardH = h - (ly - y) - 4;
        if (cardH < 30) { browseRowsBottom = 0; browseContentBottom = 0; return; }
        roundRect(g, x, ly, w, cardH, 10, CARD, BORDER | a);
        // 列位置按宽度百分比（防超框）
        int sizeX = x + w * 46 / 100, liveX = x + w * 66 / 100, stX = x + w * 82 / 100;
        int nameMax = sizeX - (x + 16) - 10;
        int hy = ly + 6;
        g.drawString(font, L("sablefixcore.panel.col_file"), x + 16, hy, withA(FAINT, a), false);
        g.drawString(font, L("sablefixcore.panel.col_size"), sizeX, hy, withA(FAINT, a), false);
        g.drawString(font, L("sablefixcore.panel.col_live"), liveX, hy, withA(FAINT, a), false);
        g.drawString(font, L("sablefixcore.panel.col_status"), stX, hy, withA(FAINT, a), false);
        // 十轮审计#74：标题右侧显示文件**总数**（服务端真实数量，非下发截断值）。
        // 超过下发上限（512）时明确说「只显示前 N 个」——否则用户滚动到底以为看全了，
        // 漏掉的文件（含可能有问题的）永远看不到。
        int fileTotalReal = Math.max(data.fileTotal(), data.files().size());
        String fileCt = fileTotalReal > data.files().size()
                ? L("sablefixcore.panel.list_truncated", data.files().size(), fileTotalReal)
                : L("sablefixcore.panel.file_count", fileTotalReal);
        g.drawString(font, fileCt, x + w - 16 - font.width(fileCt), hy, withA(FAINT, a), false);

        // 行区滚动裁剪
        int rowsTop = ly + 20;
        int rowsBottom = ly + cardH - 6;
        browseRowsBottom = rowsBottom;
        // 十轮审计#51：clamp 提前到**使用** browseScroll 之前。原实现在绘制之后才回收
        // （六轮审计#3），窗口变矮 / 列表缩短时本帧仍用**越界**偏移绘制 → 顶部整段滚成
        // 空白 → 闪一帧。列表长度在绘制前已知（browseCache 惰性重算后即可），
        // 行高固定 16px → 上限可**精确**算出。
        // GUI 审计#2：排序/过滤结果缓存——失效点 onData()（browseCache=null）+ filter/sort 写点；
        // 首次访问时惰性重算，每帧循环不再全量 sort
        if (browseCache == null) browseCache = browseStream().toList();
        var list = browseCache;
        int maxScroll = Math.max(0, list.size() * 16 - (rowsBottom - rowsTop));
        if (browseScroll < 0) browseScroll = 0;
if (browseScroll > maxScroll) browseScroll = maxScroll;
        g.enableScissor(x + 1, rowsTop, x + w - 1, rowsBottom);
        int iy = rowsTop - browseScroll;
        int row = 0;
        browseContentBottom = rowsTop;
        for (NetHandler.PanelData.FileRow f : list) {
            if (iy + 16 > rowsTop) {   // 只画可见区
                if (iy < rowsBottom) {
                    // GUI 审计#3：行级斑马纹 r=5 在 16px 行高下圆角不可辨——改直角单次 fill
                    //（原 roundRect = 12 次 fill/行 × 16 行 = 192 次/帧）
                    if (row % 2 == 0) g.fill(x + 8, iy - 4, x + w - 8, iy + 12, 0x0AFFFFFF);
                    boolean bad = f.dead() > 0;
                    // 十轮审计#23：汇总行（size<0）由**客户端本地化**渲染——服务端不再预渲染
                    // （服务端只有 en_us，预渲染会把中文客户端的汇总行变成英文）。
                    // 服务端下发 name="" + live=健康数；这里用本地语言还原文案。
                    String rowText = f.size() < 0
                            ? L("sablefixcore.panel.browse_healthy", Math.max(0, f.live()))
                            : f.name();
                    dtr(g, rowText, x + 16, iy, nameMax, withA(bad ? BAD : (f.size() < 0 ? FAINT : TEXT), a), false);
                    if (f.size() >= 0) {
                        dtr(g, fmtSize(f.size()), sizeX, iy, liveX - sizeX - 8, withA(DIM, a), false);
                        if (f.live() >= 0) dtr(g, String.valueOf(f.live()), liveX, iy, stX - liveX - 8, withA(DIM, a), false);
                        dtr(g, L(bad ? "sablefixcore.panel.status_bad" : "sablefixcore.panel.status_ok"), stX, iy, w - (stX - x) - 16, withA(bad ? BAD : OK, a), false);
                    }
                }
            }
            iy += 16;
            row++;
            browseContentBottom += 16;
        }
        g.disableScissor();
        // 溢出提示
        // 十轮审计#51：maxScroll 与 clamp 已提前到绘制之前（行数在绘制前已知）。
        // 这里的 browseContentBottom 是本帧累加出的真实内容高，与上方算出的 maxScroll 同值，
        // 保留它作为**权威值**回填，避免两处算法漂移。
        maxScroll = Math.max(0, browseContentBottom - rowsBottom);
        if (browseScroll < 0) browseScroll = 0;
if (browseScroll > maxScroll) browseScroll = maxScroll;
        if (maxScroll > 0) {
            String hint = browseScroll <= 0 ? "↓" : (browseScroll >= maxScroll ? "↑" : "↑↓");
            g.drawString(font, hint, x + w - font.width(hint) - 10, ly + cardH - 13, withA(FAINT, a), false);
        }
    }

    // ---- 诊断 ----
    private void pageDiag(GuiGraphics g, int x, int y, int w, int h, int mx, int my, int a) {
        title(g, x, y, L("sablefixcore.panel.tab.diag"), a);
        g.drawString(font, "X", diagIx - 10, 48, withA(FAINT, 0xFFFFFFFF), false);
        g.drawString(font, "Z", diagIx + diagBoxW + 4, 48, withA(FAINT, 0xFFFFFFFF), false);
        boolean hov = inBox(mx, my, diagBtnX, diagBtnY, 46, 18);
        roundRect(g, diagBtnX, diagBtnY, 46, 18, 8, hov ? 0x557DBAFF : 0x2A7DBAFF, ACC);
        String diagLabel = L("sablefixcore.panel.diag");
        g.drawString(font, diagLabel, diagBtnX + (46 - font.width(diagLabel)) / 2, diagBtnY + 5,
                withA(0xFF0B1420, 0xFFFFFFFF), false);

        int cy2 = y + 38;  // 输入行(44..60)之下，绝不重叠
        int cardH = h - (cy2 - y) - 2;
        if (cardH < 30) return;
        roundRect(g, x, cy2, w, cardH, 10, CARD, BORDER | a);
        if (diagRes == null) {
            g.drawString(font, L("sablefixcore.panel.diag_wait"), x + 16, cy2 + 14, withA(FAINT, a), false);
            return;
        }
        boolean loaded = diagRes.loaded();
        // 状态行客户端本地化：正常=加载/未加载；errorKey 非空=服务器报错（跨语言不串台）
        boolean errored = !diagRes.errorKey().isEmpty();
        int statusColor = errored ? BAD : (loaded ? OK : WARN);
        dot(g, x + 22, cy2 + 18, 5, withA(statusColor, a));
        // GUI审计#6：状态行在结果到达时格式化一次（onDiag），render 每帧不再拼 5-6 个临时对象
        dtr(g, diagStatusLine, x + 34, cy2 + 12, w - 48, withA(statusColor, a), false);
        g.drawString(font, L("sablefixcore.panel.diag_dim"), x + 22, cy2 + 40, withA(FAINT, a), false);
        dtr(g, diagRes.dim(), x + 90, cy2 + 40, w - 104, withA(TEXT, a), false);
        g.drawString(font, L("sablefixcore.panel.entities"), x + 22, cy2 + 58, withA(FAINT, a), false);
        g.drawString(font, String.valueOf(diagRes.entities()), x + 90, cy2 + 58, withA(TEXT, a), false);
        g.drawString(font, L("sablefixcore.panel.diag_be"), x + 22, cy2 + 76, withA(FAINT, a), false);
        g.drawString(font, String.valueOf(diagRes.blockEntities()), x + 90, cy2 + 76, withA(TEXT, a), false);
        // 十轮审计#64：输入框改了但没点「诊断」时，下面显示的仍是**上一次**的坐标的结果。
        // 状态行里虽有旧坐标（"(x, z)"），但那是括号里的小字，管理员读实体数/方块数时
        // 不会注意到 → 会把**别的坐标**的数据当成当前输入的坐标 → **结论全错**。
        // 此刻给出醒目提示：参数已改，结果不是这个坐标的。
        // 十轮审计#70：提示行画在 cy2+94（字体行高 9 → 底部约 cy2+103），卡片高不够时
        // 会画到**卡片外**（原隐含门槛是「方块实体」行的 85，被本行抬到 103）。
        // 窗口太矮时宁可不提示（数据本身没变，少一行说明好过画到框外）。
        if (diagParamsChanged() && cardH >= 104) {
            g.drawString(font, L("sablefixcore.panel.diag_stale"), x + 22, cy2 + 94, withA(WARN, a), false);
        }
    }

    /**
     * 诊断输入框当前值是否与已显示结果的坐标不一致（十轮审计#64）。
     * 输入框非法（空/非数字）时不算「改了」——那本来就是让用户去改的。
     */
    private boolean diagParamsChanged() {
        if (diagRes == null) return false;
        try {
            int x = Integer.parseInt(xBox.getValue().trim());
            int z = Integer.parseInt(zBox.getValue().trim());
            return x != diagRes.x() || z != diagRes.z();
        } catch (Exception e) {
            return false;   // 输入非法/为空：不算「参数已改」
        }
    }

    // ---- 监视 ----
    private void pageWatch(GuiGraphics g, int x, int y, int w, int h, int mx, int my, int a) {
        if (data == null) { loadingCard(g, x, y, a); return; }
        if (data.scanning()) { scanningCard(g, x, y, a); return; }
        title(g, x, y, L("sablefixcore.panel.tab.watch"), a);
        boolean ok = data.lastTickGapMs() < 500;
        banner(g, x, y + 16, w, 26, ok,
                ok ? L("sablefixcore.panel.watch_ok", data.lastTickGapMs())
                   : L("sablefixcore.panel.watch_lag", data.lastTickGapMs()), a);

        int cy2 = y + 50;
        // 票据清理结果横幅（dry/apply 返回后显示）
        if (purgeMsg != null) {
            roundRect(g, x, cy2, w, 20, 8, purgeMsgOk ? 0x144EC97F : 0x14E05D5D,
                    withA(purgeMsgOk ? OK : BAD, a));
            dtr(g, purgeMsg, x + 12, cy2 + 6, w - 24, withA(purgeMsgOk ? OK : BAD, a), false);
            cy2 += 26;
        }
        int infoH = 84;
        int ty = cy2 + infoH + 10;
        int tickH = h - (ty - y) - 4;
        if (tickH < 30) return;   // 窗口太矮就不画下半（防负高度出界）

        roundRect(g, x, cy2, w, infoH, 10, CARD, BORDER | a);
        infoRow(g, x, w, cy2 + 10, L("sablefixcore.panel.watch_threshold"), L("sablefixcore.panel.watch_threshold_val"), a);
        infoRow(g, x, w, cy2 + 28, L("sablefixcore.panel.watch_dumps"), Integer.toString(data.dumpCount()), a);
        infoRow(g, x, w, cy2 + 46, L("sablefixcore.panel.watch_file"), "logs/sablefixcore/threaddump-*.txt", a);
        infoRow(g, x, w, cy2 + 64, L("sablefixcore.panel.watch_manual"), "/sablefixcore dump", a);

        roundRect(g, x, ty, w, tickH, 10, CARD, BORDER | a);
        // 聚合统计（GUI 审计#4）：onData 预聚合一次，render 只读——原实现每帧
        // new LinkedHashMap + 全量 merge（几百张票时每秒数万次 hash/装箱）
        var counts = ticketCounts;
        int total = ticketTotal, unique = ticketUnique;
        g.drawString(font, L("sablefixcore.panel.ticket_uuids"), x + 12, ty + 8, withA(DIM, a), false);
        // 十轮审计#52：唯一数不完整时标明（下游下发的 uuid 列表被截断，或票据元素是 compound
        // 形态导致一条都收集不到）——否则「30000 条 / 0 个唯一」看起来像 bug 而不是「样本」。
        // 顺带把统计行文本算一次（原来每帧算两遍：L(...) + font.width(...)）。
        // ticketCount < 0 = 服务端读票据失败 → 与首页同样显示「读取失败」，不再显示 0 条。
        String statsText = (data.ticketCount() < 0) ? L("sablefixcore.panel.ticket_fail")
                : (ticketUniquePartial
                        ? L("sablefixcore.panel.tickets_stats_partial", total, unique)
                        : L("sablefixcore.panel.tickets_stats", total, unique));
        int statsW = font.width(statsText);
        g.drawString(font, statsText, x + w - 12 - statsW, ty + 8,
                withA(data.ticketCount() < 0 ? BAD : ACC, a), false);

        // 清理按钮（统计行左侧空间够时显示）：三态 = 正常 / 确认
        // 阈值 470：720p auto-scale 2x 下逻辑宽 504，560 会把按钮挤掉
        if (total > 0 && w > 470) {
            int bw = 88;
            int bx = x + w - 12 - bw - statsW - 14;
            boolean confirm = purgeConfirm;
            boolean hov = inBox(mx, my, bx, ty + 3, bw, 18);
            int bfill = confirm ? (hov ? 0x66E05D5D : 0x40E05D5D) : (hov ? 0x3F7DBAFF : 0x227DBAFF);
            roundRect(g, bx, ty + 3, bw, 18, 6, bfill, withA(confirm ? BAD : ACC, a));
            String bl = L(confirm ? "sablefixcore.panel.purge_confirm" : "sablefixcore.panel.purge_btn");
            int tw2 = font.width(bl);
            if (tw2 <= bw - 8) g.drawString(font, bl, bx + (bw - tw2) / 2, ty + 8, withA(confirm ? BAD : TEXT, a), false);
            else dtr(g, bl, bx + 4, ty + 8, bw - 8, withA(confirm ? BAD : TEXT, a), false);
            purgeBtnX = bx; purgeBtnY = ty + 3;
        } else {
            purgeBtnX = -1;
        }

        // 行区滚动（复用 aboutScroll 的裁剪模式）
        int rowsTop = ty + 20;
        int rowsBottom = ty + tickH - 6;
        // 十轮审计#51：clamp 提前到**使用** ticketScroll 之前。原实现在绘制之后才回收
        // （六轮审计#1），窗口变矮 / purgeMsg 横幅出现时 rowsBottom 收窄，本帧仍用
        // **越界**偏移绘制 → 顶部整段滚成空白 → 闪一帧。
        // 行高在绘制前即可确定（空列表 16px，否则每项 22px）→ 上限可**精确**算出。
        int maxScroll = Math.max(0,
                (unique == 0 ? 16 : counts.size() * 22) - (rowsBottom - rowsTop));
        if (ticketScroll < 0) ticketScroll = 0;
if (ticketScroll > maxScroll) ticketScroll = maxScroll;
        g.enableScissor(x + 1, rowsTop, x + w - 1, rowsBottom);
        int iy = rowsTop - ticketScroll;
        ticketContentBottom = rowsTop;
        if (unique == 0) {
            g.drawString(font, L("sablefixcore.panel.tickets_empty"), x + 12, iy, withA(FAINT, a), false);
            ticketContentBottom += 16;
        } else {
            for (var e : counts.entrySet()) {
                if (iy + 16 > rowsTop) {
                    if (iy < rowsBottom) {
                        boolean dup = e.getValue() > 1;
                        g.fill(x + 8, iy - 4, x + w - 8, iy + 14, 0x0A58A6FF);   // GUI审计#3：行背景直角化
                        dot(g, x + 18, iy + 4, 3, withA(dup ? WARN : ACC, a));
                        dtr(g, e.getKey(), x + 28, iy, w - 92, withA(TEXT, a), false);
                        String cnt = "×" + e.getValue();
                        g.drawString(font, cnt, x + w - 46, iy, withA(dup ? WARN : FAINT, a), false);
                    }
                }
                iy += 22;
                ticketContentBottom += 22;
            }
        }
        g.disableScissor();
        ticketRowsBottom = rowsBottom;   // 滚动 clamp 用（GUI 审计#5：横幅出现时 render 侧才是真值）
        // 十轮审计#51：maxScroll 与 clamp 已提前到绘制之前（行高在绘制前已知）。
        // 这里的 ticketContentBottom 是本帧累加出的真实内容高，与上方算出的 maxScroll 同值，
        // 保留它作为**权威值**回填，避免两处算法漂移。
        maxScroll = Math.max(0, ticketContentBottom - rowsBottom);
        if (ticketScroll < 0) ticketScroll = 0;
if (ticketScroll > maxScroll) ticketScroll = maxScroll;
        if (maxScroll > 0) {
            String hint = ticketScroll <= 0 ? "↓" : (ticketScroll >= maxScroll ? "↑" : "↑↓");
            g.drawString(font, hint, x + w - font.width(hint) - 10, ty + tickH - 13, withA(FAINT, a), false);
        }
    }

    private int ticketScroll;
    private int ticketContentBottom;
    private int ticketRowsBottom;           // render 实测可视区底端（滚动 clamp 用）
    private int purgeBtnX = -1, purgeBtnY;
    private boolean purgeConfirm;          // dry 预览后的确认态
    private String purgeMsg;               // 横幅消息（复用 watch banner 上方）
    private boolean purgeMsgOk;

    // ================= 绘图工具（实现在 ui.Widgets / ui.Theme，此处仅转调） =================
    private static void dtr(GuiGraphics g, String s, int x, int y, int maxW, int color, boolean shadow) {
        Widgets.dtr(g, Minecraft.getInstance().font, s, x, y, maxW, color, shadow);
    }

    private void title(GuiGraphics g, int x, int y, String t, int a) {
        g.drawString(font, t, x + 2, y + 4, withA(TEXT, a), true);
    }

    private void loadingCard(GuiGraphics g, int x, int y, int a) {
        roundRect(g, x, y + 22, 240, 40, 10, CARD, BORDER | a);
        g.drawString(font, L("sablefixcore.panel.loading"), x + 16, y + 36, withA(DIM, a), false);
    }

    /** 后台扫描未完成：脉冲圆点 + 自动重试提示 */
    private void scanningCard(GuiGraphics g, int x, int y, int a) {
        roundRect(g, x, y + 22, 240, 46, 10, CARD, BORDER | a);
        long t = Util.getMillis();
        float phase = (t % 1200) / 1200f;
        int alphaPulse = (int) (140 + 100 * Math.sin(phase * Math.PI));
        dot(g, x + 24, y + 44, 4, (alphaPulse << 24) | (WARN & 0x00FFFFFF));
        g.drawString(font, L("sablefixcore.panel.scanning"), x + 36, y + 38, withA(DIM, a), false);
        g.drawString(font, L("sablefixcore.panel.scanning_retry"), x + 16, y + 52, withA(FAINT, a), false);
    }

    private void statCard(GuiGraphics g, int x, int y, int w, int h, String label, String value,
                          int color, float scale, int a, int mx, int my) {
        boolean hov = inBox(mx, my, x, y, w, h);
        roundRect(g, x, y, w, h, 10, hov ? CARD_HI : CARD, BORDER | a);
        g.drawString(font, label, x + 12, y + 10, withA(DIM, a), false);
        g.pose().pushPose();
        g.pose().translate(x + 12, y + 28, 0);
        g.pose().scale(scale, scale, 1);
        g.drawString(font, value, 0, 0, withA(color, a), false);
        g.pose().popPose();
    }

    private void banner(GuiGraphics g, int x, int y, int w, int h, boolean good, String text, int a) {
        int fill = good ? 0x144EC97F : 0x14E05D5D;
        int edge = good ? OK : BAD;
        roundRect(g, x, y, w, h, 8, fill, withA(edge, a));
        dot(g, x + 16, y + h / 2, 4, withA(edge, a));
        dtr(g, text, x + 28, y + (h - 8) / 2, w - 44, withA(TEXT, a), false);
    }

    private void infoRow(GuiGraphics g, int x, int w, int y, String k, String v, int a) {
        g.drawString(font, k, x + 14, y, withA(FAINT, a), false);
        dtr(g, v, x + 100, y, w - 114, withA(TEXT, a), false);
    }


    // ---- 运行日志 ----
    private void pageLog(GuiGraphics g, int x, int y, int w, int h, int mx, int my, int a) {
        if (data == null) { loadingCard(g, x, y, a); return; }
        if (data.scanning()) { scanningCard(g, x, y, a); return; }
        int ly = y + 4;
        int cardH = h - 8;
        roundRect(g, x, ly, w, cardH, 10, CARD, BORDER | a);
        boolean scrolled = logScroll > 0;
        g.drawString(font, L("sablefixcore.panel.log_title") + (scrolled ? L("sablefixcore.panel.log_scrolled", (int) logScroll) : ""),
                x + 10, ly + 6, withA(FAINT, a), false);
        // 十轮审计#74：右侧显示日志**总数**（ModLog 环形 200 条；下发截到最新 150 条，
        // 被截掉的是**更早的**行——用户需要知道顶部之外还有多少没发来）。
        int logTotalReal = Math.max(data.logTotal(), data.logLines().size());
        String logCt = logTotalReal > data.logLines().size()
                ? L("sablefixcore.panel.log_truncated", logTotalReal - data.logLines().size())
                : L("sablefixcore.panel.log_count", logTotalReal);
        g.drawString(font, logCt, x + w - 12 - font.width(logCt), ly + 6, withA(FAINT, a), false);
        int rowH = 12;
        // 给头部 16px、底部提示 14px 留位，防最后一行贴边/被压
        int maxRows = Math.max(1, (cardH - 32) / rowH);
        var lines = data.logLines();
        int total = lines.size();
        // 十轮审计#51：clamp 提前到**使用** logScroll 之前。原实现在绘制之后才回收
        // （五轮审计#2 的回收在下方 logMax 之后），于是窗口变高 / 日志被清空时，
        // 本帧仍用**越界**的 logScroll 绘制 → start 被压到 0 → 视口突跳回最旧 → 闪一帧。
        // total 与 maxRows 都在绘制前已知 → 上限可**精确**算出，无需近似。
        logMax = Math.max(0, total - maxRows);
        if (logScroll < 0) logScroll = 0;
if (logScroll > logMax) logScroll = logMax;
        int start = Math.max(0, total - maxRows - (int) logScroll);
        int iy = ly + 18;
        int shown = 0;
        for (int i = start; i < total && shown < maxRows; i++, shown++) {
            NetHandler.PanelData.LogRow row = lines.get(i);
            boolean err = "ERROR".equals(row.level());
            boolean wrn = "WARN".equals(row.level());
            // 十轮审计#33：两类行统一形态——msg 恒为时间戳、body 恒为正文。
            // 原先纯文本行把「时间戳+正文」塞在 msg 里，客户端靠「找第一个 ']'」猜切分点：
            //  正文含 ']'（异常消息、路径片段）会被误切错位，且纯文本行的时间戳不单独成列，
            //  与可翻译行两列对齐的形态不一致。
            String body = row.key() != null ? safeLogText(row.key(), row.args()) : row.body();
            String head = row.msg() + " [" + row.level() + "] ";
            // 时间戳+等级不再按 92px 硬截断（避免在 ] 附近丢字）；] 后是否带空格按实际字符定位 body。
            dtr(g, head, x + 10, iy, w - 34, withA(FAINT, a), false);
            int headW = Math.max(font.width(head), 1);
            dtr(g, body, x + 10 + (head.isEmpty() ? 0 : headW + 2), iy,
                    w - 24 - (head.isEmpty() ? 0 : headW + 2), withA(err ? BAD : (wrn ? WARN : TEXT), a), false);
            iy += rowH;
        }
        // 日志滚动条：轨道 + 滑块（backlog：日志滚动夹取）。仅在有溢出时显示。
        // 十轮审计#51：logMax 与 logScroll 的 clamp 已提前到**使用**偏移之前（见上方），
        // 此处 logMax 已是本帧真值（内容总行数与可视行数都在绘制前已知），
        // 但 maxRows 依赖 cardH、cardH 依赖 h——都在绘制前算好，故上方取值同样有效。
        // 五轮审计#2（续）：日志被清空/缩短时 logMax 变小，残留的 logScroll 会让随后新增的日志
        // 一出现就跳回最旧（start 被压到 0）；这里按当前上限回收一次。
        if (logScroll < 0) logScroll = 0;
if (logScroll > logMax) logScroll = logMax;
        if (logMax > 0) {
            logTrackX = x + w - 14;
            logTrackTop = ly + 16;
            logTrackH = Math.max(16, maxRows * rowH - 4);
            roundRect(g, logTrackX, logTrackTop, 6, logTrackH, 3, 0x22000000, 0);
            int thumbH = Math.max(8, (int) (logTrackH * (1.0 - (double) logScroll / logMax) - 2));
            int thumbY = logTrackTop + 1 + (int) ((logScroll / (double) logMax) * (logTrackH - thumbH - 2));
            roundRect(g, logTrackX + 1, thumbY, 4, thumbH, 2,
                    withA(logDragging ? ACC : DIM, a), 0);
        } else {
            logTrackX = 0; logTrackTop = 0; logTrackH = 0;
        }
        if (scrolled) {
            g.drawString(font, L("sablefixcore.panel.log_hint"), x + 10, ly + cardH - 12, withA(FAINT, a), false);
        }
    }

    // ---- 关于 ----
    private double aboutScroll;
    // 五轮审计#1：原来存的是"绝对内容底端"（= innerTop - scroll + 内容高），会随滚动变小，
    // 拿它算滚动上限属于量纲混用（越滚上限越小，滚到底后回不去）；与 availH 比较更是高度 vs 坐标。
    // 改为只记录与滚动量无关的两个高度量。
    private int aboutContentH;     // 内容总高度（滚动上限用）
    private int aboutAvailH;       // 可视区高度（滚动上限 / 溢出提示用）
    // 十轮审计#51：上一帧的 aboutContentH。About 页内容是固定文案，高度要**绘制完**才知道，
    // 但「用越界偏移绘制」会闪一帧（窗口变高 → 可视区变大 → 上限变小 → 旧偏移越界 →
    // 顶部整段空白，下一帧才回收）。用上一帧的高度做**预 clamp**即可消除闪帧；
    // 这是滚动状态的一部分（与 aboutScroll 同类），故不受 resetFrameHits 的派生量回收约束。
    private int aboutContentHPrev;
    private int tgBtnX, tgBtnY, tgBtnW, tgBtnH;  // Telegram 横幅命中区
    private long tgCopiedAt = -1;                // 点击复制后的提示显示时间戳

    private void pageAbout(GuiGraphics g, int x, int y, int w, int h, int mx, int my, int a) {
        int ly = y + 4;
        int cardH = h - 8;
        // 六轮审计#1：这里只回收 extent，不再顺手把 aboutScroll 清零——窗口变矮再拉回来时，
        // 用户的滚动位置不该被吞掉；越界由下方按当帧 max 回收（resetFrameHits 已负责命中区）。
        if (cardH < 60) { aboutContentH = 0; aboutAvailH = 0; return; }
        roundRect(g, x, ly, w, cardH, 10, CARD, BORDER | a);

        // 顶部：QQ 群 + Telegram 双横幅（固定，不随滚动；TG 可点击复制链接）
        int qy = ly + 8;
        int halfW = (w - 30) / 2;
        roundRect(g, x + 10, qy, halfW, 28, 8, 0x2258A6FF, ACC);
        String qtext = L("sablefixcore.panel.about_qq");
        int qavail = halfW - 16;
        // 五轮审计#4：0.75f 缩放地板下，en_us 长文本仍会溢出横幅（实测小窗溢出 ~88px 压到
        // TG 横幅）。先按"0.75 倍下宽度 ≤ 可用宽"预截断（省略号收尾），再走原缩放逻辑。
        if (font.width(qtext) * 0.75f > qavail)
            qtext = font.plainSubstrByWidth(qtext, (int) (qavail / 0.75f) - font.width("…")) + "…";
        float qScale = font.width(qtext) * 1.1f <= qavail ? 1.1f : Math.max(0.75f, qavail / (float) font.width(qtext));
        int qw = (int) (font.width(qtext) * qScale);
        g.pose().pushPose();
        g.pose().translate(x + 10 + halfW / 2f - qw / 2f, qy + 14 - 7 * qScale, 0);
        g.pose().scale(qScale, qScale, 1);
        g.drawString(font, qtext, 0, 0, withA(ACC, a), true);
        g.pose().popPose();

        boolean tgHov = inBox(mx, my, x + 20 + halfW, qy, halfW, 28);
        tgBtnX = x + 20 + halfW; tgBtnY = qy; tgBtnW = halfW; tgBtnH = 28;
        roundRect(g, tgBtnX, tgBtnY, tgBtnW, tgBtnH, 8, tgHov ? 0x3358A6FF : 0x2258A6FF, ACC);
        boolean copied = tgCopiedAt > 0 && Util.getMillis() - tgCopiedAt < 2000;
        String ttext = copied ? L("sablefixcore.panel.about_tg_copied") : L("sablefixcore.panel.about_tg");
        // 字号自适应：1.1 倍放得下就放大，否则缩到正好（最低 0.75）
        int tavail = tgBtnW - 16;
        // 五轮审计#4：同 QQ 横幅——先截断到 0.75 倍下放得下，防止两横幅文字在中缝互压
        if (font.width(ttext) * 0.75f > tavail)
            ttext = font.plainSubstrByWidth(ttext, (int) (tavail / 0.75f) - font.width("…")) + "…";
        float tScale = font.width(ttext) * 1.1f <= tavail ? 1.1f : Math.max(0.75f, tavail / (float) font.width(ttext));
        int tw = (int) (font.width(ttext) * tScale);
        g.pose().pushPose();
        g.pose().translate(tgBtnX + tgBtnW / 2f - tw / 2f, tgBtnY + 14 - 7 * tScale, 0);
        g.pose().scale(tScale, tScale, 1);
        g.drawString(font, ttext, 0, 0, withA(tgHov ? TEXT : ACC, a), true);
        g.pose().popPose();

        // 正文区：裁剪到卡片内，超出走滚动（底部留 12px 给提示行，防压字）
        int innerTop = qy + 36;
        int innerBottom = ly + cardH - 18;
        int availH = innerBottom - innerTop;
        aboutAvailH = availH;
        // 十轮审计#51：预 clamp——用**上一帧**的内容高度先夹一次，再绘制。
        // 否则窗口变高（可视区变大 → 上限变小）时，本帧仍用越界的 aboutScroll 绘制
        // → 顶部整段滚出可视区成空白 → 下一帧才回收 → 闪一帧。
        // 上一帧高度为 0（首帧）时跳过——此时 aboutScroll 本来也应为 0。
        if (aboutContentHPrev > 0) {
            double preMax = Math.max(0, aboutContentHPrev - availH + 4);
            if (aboutScroll > preMax) aboutScroll = preMax;
        }
        g.enableScissor(x + 1, innerTop, x + w - 1, innerBottom);

        int ty = innerTop - (int) aboutScroll;
        dtr(g, L("sablefixcore.panel.about_ver") + " — v" + SableFixMod.VERSION, x + 14, ty, w - 28, withA(TEXT, a), true);
        ty += 13;

        ty = aboutSection(g, x, w, ty, "sablefixcore.panel.about_what", a,
                "sablefixcore.panel.about_what1", "sablefixcore.panel.about_what2",
                "sablefixcore.panel.about_what3", "sablefixcore.panel.about_what4");
        ty = aboutSection(g, x, w, ty, "sablefixcore.panel.about_passive", a,
                "sablefixcore.panel.about_passive1", "sablefixcore.panel.about_passive2", "sablefixcore.panel.about_passive3");
        ty = aboutSection(g, x, w, ty, "sablefixcore.panel.about_watch", a,
                "sablefixcore.panel.about_watch1", "sablefixcore.panel.about_watch2",
                "sablefixcore.panel.about_watch3", "sablefixcore.panel.about_watch4");
        ty = aboutSection(g, x, w, ty, "sablefixcore.panel.about_readonly", a,
                "sablefixcore.panel.about_readonly1", "sablefixcore.panel.about_readonly2");
        ty = aboutSection(g, x, w, ty, "sablefixcore.panel.about_cmds", a,
                "sablefixcore.panel.about_cmds1", "sablefixcore.panel.about_cmds2");
        aboutContentH = ty - (innerTop - (int) aboutScroll);   // 去掉滚动偏移 = 纯内容高度
        aboutContentHPrev = aboutContentH;                     // 十轮审计#51：供下一帧预 clamp
        // 六轮审计#1（修正）：窗口变矮时 availH 收窄，旧偏移会把内容整段滚出可视区成空白。
        // 回收必须放在 aboutContentH 重算之后——帧首 resetFrameHits 已把它清零，
        // 若在 scissor 前引用只会恒得 0，把偏移永远夹成 0（About 页彻底不能滚）。
        double maxScroll = Math.max(0, aboutContentH - availH + 4);
        if (aboutScroll < 0) aboutScroll = 0;
        if (aboutScroll > maxScroll) aboutScroll = maxScroll;
        g.disableScissor();

        // 溢出提示（画在裁剪区下方的预留带里，永不压正文）
        if (aboutContentH > availH) {
            String hint = aboutScroll < 1 ? "↓" : "↑↓";
            g.drawString(font, hint, x + w - font.width(hint) - 12, ly + cardH - 13, withA(FAINT, a), false);
        }
    }

    /** 画一个小节：标题 + 若干行说明（全部 lang key），返回下一行 y */
    private int aboutSection(GuiGraphics g, int x, int w, int y, String headKey, int a, String... lineKeys) {
        dtr(g, L(headKey), x + 14, y, w - 28, withA(ACC, a), false);
        y += 12;
        for (String key : lineKeys) {
            dtr(g, L(key), x + 20, y, w - 34, withA(DIM, a), false);
            y += 11;
        }
        return y + 5;
    }

    private static String fmtSize(long bytes) {
        return Format.fmtSize(bytes);
    }

    private static String fmtDur(long ms) {
        if (ms < 0) ms = 0;   // 时钟回拨防护（回归自审#10：负值会打出 "-3-05" 乱串）
        long s = ms / 1000;
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0 ? L("sablefixcore.panel.dur_h", h, String.format("%02d", m))
                     : L("sablefixcore.panel.dur_ms", m, String.format("%02d", sec));
    }
}

