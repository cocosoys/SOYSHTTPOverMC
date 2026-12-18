package com.github.cocosoys.mc.soyshttpovermc.command;

import com.github.cocosoys.mc.soyshttpovermc.HttpOverMcPlugin;
import com.github.cocosoys.mc.soyshttpovermc.i18n.I18n;
import com.github.cocosoys.mc.soyshttpovermc.util.StringListUtil;
import com.github.cocosoys.mc.soyshttpovermc.web.WebRegistry;
import org.bukkit.command.CommandSender;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * /soyshttp pages [all] [页码] —— 查看页面清单（分页展示，默认每页 {@link StringListUtil#DEFAULT_PAGE_SIZE} 条）。
 *
 * <ul>
 *   <li>无参数 {@code /soyshttp pages}：仅展示各扩展声明的页面（{@link WebRegistry.DeclaredPage}，
 *       如 SPA 路由等非物理文件的可打开页面），不列物理登记项；末尾仍展示别名路由与首页提示分区。</li>
 *   <li>带 {@code all}（亦可 {@code resources} / {@code *}）：展示<b>全部登记项</b>（页 + 资源 + 跳转），
 *       并在列表后追加“扩展声明页”分区。</li>
 *   <li>带页码：翻页查看默认视图/全部视图的后续项；登记项存在 description 时自动追加 “ —— ”+description，
 *       昵称以 (昵称: ...) 标注。</li>
 * </ul>
 */
public class PagesSubCommand extends SubCommand {

    /**
     * “查看全部”的别名参数（忽略大小写）。
     */
    private static final List<String> ALL_ARGS = Arrays.asList("all", "resources", "*");
    /**
     * 每页行数（页眉/内容/页尾由 static final 统一静态控制，默认见 {@link StringListUtil#DEFAULT_PAGE_SIZE}）。
     */
    private static final int PAGE_SIZE = StringListUtil.DEFAULT_PAGE_SIZE;
    private static final String HEADER_KEY = "command.pages.title-default";
    private static final String HEADER_ALL_KEY = "command.pages.title-all";
    private static final String FOOTER_KEY = "command.pages.footer";

    public PagesSubCommand(HttpOverMcPlugin plugin) {
        super(plugin);
    }

    @Override
    public String name() {
        return "pages";
    }

    @Override
    public String usage() {
        return I18n.t("command.pages.usage",
                "/soyshttp pages [all] [页码] —— 查看扩展声明页（无参仅列声明页；all 含全部登记项+声明页）");
    }

    @Override
    public String detail() {
        return I18n.t("command.pages.detail",
                "/soyshttp pages [all] [页码] —— 查看页面清单（分页展示）。\n"
                        + "  无参数       仅列出各扩展声明的页面（SPA 路由等非物理文件的可打开页面），隐藏 .js/.css/.vue/图片等纯资源。\n"
                        + "  all          列出全部登记项（含资源/脚本），并标注种类 [页]/[资源]/[跳转→目标]，末尾追加“扩展声明页”分区。\n"
                        + "  页码         翻页查看（每页 10 条，如 /soyshttp pages 2）。\n"
                        + "登记项含说明时自动追加 “ —— ”+说明；昵称路由以 (昵称: ...) 标注。\n"
                        + "别名：resources、* 与 all 等价。\n"
                        + "页面列表末尾固定展示 pages.alias 别名分区：[✓]=目标可解析 / [⚠ 目标未登记]。");
    }

    @Override
    public void execute(CommandSender sender, String label, String[] args) {
        WebRegistry reg = plugin.getWebRegistry();
        if (reg == null) {
            msgT(sender, "command.pages.uninit", "网页登记处未初始化");
            return;
        }
        boolean all = false;
        int page = 1;
        for (int i = 1; i < args.length; i++) {
            String a = args[i].toLowerCase();
            if (ALL_ARGS.contains(a)) {
                all = true;
            } else if (isNumeric(a)) {
                try {
                    page = Integer.parseInt(a);
                } catch (NumberFormatException ignored) {
                    // 超长数字：忽略，维持默认页
                }
            }
        }

        if (all) {
            List<String> content = new ArrayList<>();
            for (WebRegistry.Entry e : reg.listEntries()) {
                String owner = e.ownerPlugin == null ? "?" : e.ownerPlugin;
                String line = "  §e" + e.path + " §7(owner=" + owner + ") [" + e.kindLabel() + "]";
                if (e.description != null && !e.description.isEmpty()) {
                    line += " §7—— " + e.description;
                }
                if (e.nicknames != null && !e.nicknames.isEmpty()) {
                    line += " §7(昵称: " + String.join(" / ", e.nicknames) + ")";
                }
                content.add(line);
            }
            if (content.isEmpty()) {
                sender.sendMessage(I18n.t("command.pages.empty-thirdparty", "  §7（无第三方插件登记的网页）"));
            } else {
                printPaged(sender, content, true, page);
            }
            printDeclaredSection(sender, reg);
        } else {
            List<String> content = new ArrayList<>();
            for (WebRegistry.DeclaredPage d : reg.listDeclaredPages()) {
                content.add(formatDeclaredLine(d));
            }
            if (content.isEmpty()) {
                sender.sendMessage(I18n.t("command.pages.empty-declared", "  §7（暂无扩展声明的页面）"));
            } else {
                printPaged(sender, content, false, page);
            }
        }
        printAliases(sender, reg);
        printHome(sender, reg);
    }

    /**
     * 分页输出主列表（页眉/内容/页尾统一由 {@link StringListUtil#page} 生成）。
     */
    private void printPaged(CommandSender sender, List<String> content, boolean all, int page) {
        int size = PAGE_SIZE;
        int totalItems = content.size();
        int totalPages = Math.max(1, (totalItems + size - 1) / size);
        int cur = Math.max(1, Math.min(page, totalPages));

        String header = I18n.t(all ? HEADER_ALL_KEY : HEADER_KEY,
                all ? "§a全部已登记项（含页/资源/跳转）:"
                        : "§a扩展声明页（各扩展自行申报的可打开页面）:");
        String footer = I18n.t(FOOTER_KEY,
                "  §7· 第 {0}/{1} 页 · 共 {2} 条 · /soyshttp pages {3}页码 翻页 ·",
                cur, totalPages, totalItems, all ? "all " : "");
        for (String line : StringListUtil.page(header, content, footer, cur, size).lines) {
            sender.sendMessage(line);
        }
    }

    /**
     * 声明页展示行：路径 / owner / [声明页] / 说明。
     */
    private String formatDeclaredLine(WebRegistry.DeclaredPage d) {
        String owner = d.ownerPlugin == null ? "?" : d.ownerPlugin;
        String line = "  §e" + d.path + " §7(owner=" + owner + ") [" + d.kindLabel() + "]";
        if (d.description != null && !d.description.isEmpty()) {
            line += " §7—— " + d.description;
        }
        return line;
    }

    /**
     * pages all 追加分区：扩展声明页（各扩展自行申报的可打开页面，非物理文件）。
     */
    private void printDeclaredSection(CommandSender sender, WebRegistry reg) {
        List<WebRegistry.DeclaredPage> declared = reg.listDeclaredPages();
        if (declared == null || declared.isEmpty()) return;
        sender.sendMessage(I18n.t("command.pages.declared-section-title", "§a扩展声明页（各扩展自行申报的可打开页面）:"));
        for (WebRegistry.DeclaredPage d : declared) {
            sender.sendMessage(formatDeclaredLine(d));
        }
    }

    /**
     * 别名路由独立分区（默认展示，与页面列表分离）：pages.alias 的键=别名、值=真实路径；
     * 目标可解析标注 [✓]，未命中标注 [⚠ 目标未登记]（真实访问会 404，便于运维当场发现配置错误）。
     */
    private void printAliases(CommandSender sender, WebRegistry reg) {
        List<WebRegistry.AliasEntry> aliases = reg.listAliases();
        if (aliases == null || aliases.isEmpty()) return;
        sender.sendMessage(I18n.t("command.pages.alias-title", "§a别名路由（pages.alias，内部映射）:"));
        for (WebRegistry.AliasEntry a : aliases) {
            String mark = reg.isResolvable(a.real)
                    ? "§7[✓]"
                    : "§7[⚠ " + I18n.t("command.pages.alias-miss", "目标未登记") + "]";
            sender.sendMessage("  §e" + a.alias + " §7→ §f" + a.real + " " + mark);
        }
    }

    /**
     * 首页 "/" 若已在注册表中（核心默认登记 / 第三方）则上方列表已展示；否则补一行静态解析源提示。
     */
    private void printHome(CommandSender sender, WebRegistry reg) {
        for (WebRegistry.Entry e : reg.listEntries()) {
            if ("/".equals(e.path)) return;
        }
        String home = plugin.getDelegate().webConfig("web.home", "");
        String src = (home == null || home.trim().isEmpty()) ? "默认 index.html" : home.trim();
        sender.sendMessage(I18n.t("command.pages.home-hint",
                "  §e/ §7—— 首页（静态解析源:{0}）", src));
    }

    private static boolean isNumeric(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    @Override
    public List<String> tabComplete(CommandSender sender, String[] args) {
        if (args.length == 2) return Arrays.asList("all");
        if (args.length == 3) return Arrays.asList("2", "3", "4", "5");
        return Collections.emptyList();
    }
}