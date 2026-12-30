package com.xnx3.wangmarket.plugin.ssl.controller;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import javax.servlet.http.HttpSession;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import com.xnx3.j2ee.pluginManage.controller.BasePluginController;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.util.SessionUtil;
import com.xnx3.wangmarket.plugin.ssl.entity.SslCertificate;
import com.xnx3.wangmarket.plugin.ssl.service.SslStore;
import com.xnx3.wangmarket.plugin.ssl.service.SslTask;

/** 总管管理所有域名，站长只读当前会话站点。两种入口均不提供私钥或证书下载。 */
@Controller
@RequestMapping("/plugin/ssl/")
public class SslController extends BasePluginController {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());
    private final SslStore store;
    private final SslTask task;

    public SslController(SslStore store, SslTask task) {
        this.store = store;
        this.task = task;
    }

    @GetMapping("index${url.suffix}")
    public String index(Model model, HttpSession session,
            @RequestParam(value = "siteid", required = false) Integer siteId,
            @RequestParam(value = "domain", defaultValue = "") String domain,
            @RequestParam(value = "status", defaultValue = "") String status,
            @RequestParam(value = "page", defaultValue = "1") int page) {
        boolean admin = haveSuperAdminAuth();
        List<SslCertificate> records;
        if (admin) {
            if (session.getAttribute("sslToken") == null) {
                session.setAttribute("sslToken", UUID.randomUUID().toString());
            }
            page = Math.max(1, page);
            domain = domain.trim().toLowerCase(Locale.ROOT);
            records = store.page(siteId, domain, status, page);
            model.addAttribute("page", page);
            model.addAttribute("more", records.size() > 30);
            model.addAttribute("notice", task.notice());
            model.addAttribute("siteid", siteId);
            model.addAttribute("domain", domain);
            model.addAttribute("status", status);
            if (records.size() > 30) {
                records = records.subList(0, 30);
            }
        } else {
            Site site = haveSiteAuth() ? SessionUtil.getSite() : null;
            if (!task.enabled() || site == null || site.getId() == null || site.getId() <= 0) {
                return error(model, "无权操作");
            }
            records = store.forSite(site.getId());
        }
        model.addAttribute("admin", admin);
        model.addAttribute("enabled", task.enabled());
        List<Map<String, Object>> rows = new ArrayList<>();
        long now = Instant.now().getEpochSecond();
        for (SslCertificate item : records) {
            Map<String, Object> row = new HashMap<>();
            row.put("domain", item.domain);
            row.put("status", item.status);
            row.put("expires", date(item.expiretime));
            row.put("remaining", item.expiretime == 0 ? "" : item.expiretime <= now ? "已过期"
                    : "剩余 " + ((item.expiretime - now + 86399) / 86400) + " 天");
            if (admin) {
                row.put("siteid", item.siteid);
                row.put("type", item.type);
                row.put("applied", date(item.applytime));
                row.put("error", item.errorinfo);
                row.put("retry", date(item.retrytime));
            }
            rows.add(row);
        }
        model.addAttribute("rows", rows);
        return "plugin/ssl/index";
    }

    private static String date(long seconds) {
        return seconds <= 0 ? "—" : DATE.format(Instant.ofEpochSecond(seconds));
    }

    /** 仅把已有任务的检查时间提前，签发和部署仍统一在后台执行。 */
    @PostMapping("recheck${url.suffix}")
    public String recheck(Model model, HttpSession session, @RequestParam("domain") String domain,
            @RequestParam("token") String token) {
        if (!haveSuperAdminAuth() || !task.enabled() || !token.equals(session.getAttribute("sslToken"))) {
            return error(model, "无权操作");
        }
        task.recheck(domain);
        return "redirect:/plugin/ssl/index.do";
    }
}
