package com.xnx3.wangmarket.plugin.ssl.service;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import javax.annotation.PreDestroy;

import org.shredzone.acme4j.exception.AcmeRateLimitedException;
import org.shredzone.acme4j.exception.AcmeRetryAfterException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import com.fasterxml.jackson.databind.JsonNode;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding.DomainsChanged;
import com.xnx3.wangmarket.admin.util.DomainUtil;
import com.xnx3.wangmarket.plugin.ssl.entity.SslCertificate;

/** 单线程串行处理订单，绑定域名和保存网站的请求线程只登记变化。 */
@Component
public class SslTask {
    private static final Logger LOG = Logger.getLogger(SslTask.class.getName());
    private final boolean enabled;
    private final SslStore store;
    private final Website website;
    private final Acme acme;
    private final Set<Integer> changes = new HashSet<>();
    private ScheduledExecutorService worker;
    private volatile String notice = "正在检查网站访问服务";
    private LocalDate lastScan;
    private boolean refresh = true;
    private long nextCheck;
    private long nextOrder;

    @Autowired
    public SslTask(SslStore store, @Value("${https.enabled:false}") boolean enabled) {
        this(store, enabled, new Website(), null);
    }

    SslTask(SslStore store, boolean enabled, Website website, Acme acme) {
        this.store = store;
        this.enabled = enabled;
        this.website = website;
        this.acme = acme == null ? new Acme(Paths.get("/mnt/wangmarket/ssl-client"), website, Acme.DIRECTORY) : acme;
    }

    public boolean enabled() {
        return enabled;
    }

    public String notice() {
        return notice;
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (enabled && worker == null) {
            worker = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "wangmarket-ssl"));
            worker.scheduleWithFixedDelay(this::run, 0, 10, TimeUnit.SECONDS);
        }
    }

    @PreDestroy
    public synchronized void close() {
        if (worker != null) {
            worker.shutdownNow();
        }
    }

    @TransactionalEventListener(fallbackExecution = true)
    public synchronized void changed(DomainsChanged event) {
        if (enabled) {
            if (event.siteId == null) {
                refresh = true;
            } else if (!refresh) {
                changes.add(event.siteId);
            }
        }
    }

    public synchronized void recheck(String domain) {
        if (enabled) {
            store.recheck(domain);
            nextCheck = 0;
        }
    }

    /** 启动及服务器本地时间每天凌晨三点全量核对，其余只处理有变化的站点和已到期的任务。 */
    void run() {
        long now = Instant.now().getEpochSecond();
        LocalDate day = LocalDateTime.now().minusHours(3).toLocalDate();
        Set<Integer> pending;
        boolean all;
        synchronized (this) {
            if (!enabled || (now < nextCheck && !refresh && changes.isEmpty() && day.equals(lastScan))) {
                return;
            }
            all = refresh || !day.equals(lastScan);
            pending = new HashSet<>(changes);
            changes.clear();
            refresh = false;
            nextCheck = now + 600;
        }
        try {
            JsonNode system = website.status();
            if (!system.path("ready").asBoolean()) {
                notice = "HTTPS 尚未就绪，请检查网站服务器的 443 端口，系统将自动重试";
                retryScan(day);
                return;
            }
            if (all || scanOnRecovery) {
                reconcile(null, system, now);
                lastScan = day;
                scanOnRecovery = false;
            } else {
                for (Integer id : pending) {
                    reconcile(id, system, now);
                }
            }
            notice = "";
            List<SslCertificate> due = store.due(now);
            if (due.isEmpty()) {
                return;
            }
            String base = DomainUtil.getAssignMainDomain().trim();
            if (base.isEmpty()) {
                notice = "请先设置泛解析主域名";
                return;
            }
            Set<InetAddress> servers = addresses("domain." + base);
            for (SslCertificate item : due) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                if (now < nextOrder) {
                    break;
                }
                process(item, system, servers, now);
            }
            synchronized (this) {
                nextCheck = Math.max(now + 10, Math.min(now + 600, nextOrder));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (UnknownHostException e) {
            notice = "无法解析 domain." + DomainUtil.getAssignMainDomain() + "，已暂停申请并等待重试";
        } catch (Exception e) {
            // SSH、数据库和签发材料可能携带敏感内容，仅记录失败阶段和异常类型。
            notice = "证书任务执行失败，将自动重试";
            LOG.warning(notice + "：" + e.getClass().getSimpleName());
            retryScan(day);
        }
    }

    private synchronized void retryScan(LocalDate day) {
        // 未完成的增量在恢复后通过全量对账补齐，故障期间每十分钟探测一次。
        lastScan = day;
        scanOnRecovery = true;
    }

    private boolean scanOnRecovery;

    void reconcile(Integer id, JsonNode system, long now) throws Exception {
        Map<String, SslCertificate> wanted = store.bindings(id, system, now);
        for (SslCertificate old : store.records(id)) {
            SslCertificate current = wanted.remove(old.domain);
            if (current == null) {
                detach(old, now);
            } else if (old.siteid != current.siteid || !old.type.equals(current.type)
                    || "已解绑".equals(old.status) || "暂停".equals(old.status) != "暂停".equals(current.status)) {
                // 恢复使用的域名仍要重新核对 DNS。保留原证书时间，已签发材料可复用。
                current.applytime = old.applytime;
                current.expiretime = old.expiretime;
                store.save(current);
            }
        }
        for (SslCertificate added : wanted.values()) {
            store.save(added);
        }
    }

    private void detach(SslCertificate item, long now) throws Exception {
        if (!"已解绑".equals(item.status)) {
            website.remove(item);
        }
        if (item.expiretime <= now) {
            acme.delete(item.domain);
            store.forget(item.domain);
        } else if (!"已解绑".equals(item.status)) {
            item.status = "已解绑";
            item.errorinfo = "";
            store.save(item);
        }
    }

    Set<InetAddress> addresses(String domain) throws UnknownHostException {
        return new HashSet<>(Arrays.asList(InetAddress.getAllByName(domain)));
    }

    /** 先检查实际解析，再发起订单。解析错误不消耗额度，单个域名失败不影响后续网站。 */
    void process(SslCertificate item, JsonNode system, Set<InetAddress> servers, long now) throws Exception {
        SslCertificate current = store.bindings(item.siteid, system, now).get(item.domain);
        if (current == null || "暂停".equals(current.status)) {
            reconcile(item.siteid, system, now);
            return;
        }
        try {
            if (!servers.containsAll(addresses(item.domain))) {
                throw new UnknownHostException();
            }
        } catch (UnknownHostException e) {
            fail(item, "等待解析", "域名尚未指向网站访问服务器", now + (item.failcount >= 2 ? 86400 : 600));
            return;
        }
        try {
            Acme.Issued cert = acme.existing(item.domain);
            if (cert == null || cert.renew <= now) {
                // 单账号每 3 小时最多 300 笔新订单，留出余量，并尊重机构返回的重试时间。
                nextOrder = now + 40;
                cert = acme.issue(item);
            }
            item.applytime = cert.issued;
            item.expiretime = cert.expires;
            try {
                website.install(item, cert.key, cert.chain, cert.expires);
            } catch (IOException e) {
                fail(item, "部署失败", "证书已保存，请检查网站访问服务和目录权限", now + 600);
                return;
            }
            item.status = "已部署";
            item.retrytime = cert.renew;
            item.failcount = 0;
            item.errorinfo = "";
        } catch (InterruptedException e) {
            throw e;
        } catch (AcmeRateLimitedException e) {
            Instant retry = e.getRetryAfter();
            nextOrder = Math.max(nextOrder, retry == null ? now + 3600 : retry.getEpochSecond());
            fail(item, "申请失败", "签发机构限频，等待允许的重试时间", nextOrder);
            return;
        } catch (AcmeRetryAfterException e) {
            Instant retry = e.getRetryAfter();
            fail(item, "申请失败", "签发机构要求稍后重试", retry == null ? now + 3600 : retry.getEpochSecond());
            return;
        } catch (Exception e) {
            fail(item, "申请失败", "请检查公网 80 端口、DNS 和签发服务连接（" + e.getClass().getSimpleName() + "）",
                    now + (item.failcount >= 2 ? 86400 : 3600));
            return;
        }
        store.save(item);
    }

    private void fail(SslCertificate item, String status, String message, long retry) {
        item.failcount++;
        item.status = status;
        item.errorinfo = message;
        item.retrytime = retry;
        store.save(item);
        LOG.warning(item.domain + " " + status + "：" + message);
    }
}
