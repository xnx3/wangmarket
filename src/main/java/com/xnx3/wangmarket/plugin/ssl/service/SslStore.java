package com.xnx3.wangmarket.plugin.ssl.service;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.JsonNode;
import com.xnx3.j2ee.util.SystemUtil;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding;
import com.xnx3.wangmarket.admin.util.DomainUtil;
import com.xnx3.wangmarket.plugin.ssl.entity.SslCertificate;

/** 后台只保存域名、调度时间和展示信息。全量对账批量读取，单站变化按编号查询。 */
@Repository
public class SslStore {
    private final JdbcTemplate db;
    private final SeoDomainBinding binding;

    @Autowired(required = false)
    SeoDomainBinding.Arrears arrears;

    public SslStore(JdbcTemplate db, SeoDomainBinding binding) {
        this.db = db;
        this.binding = binding;
    }

    private static final RowMapper<SslCertificate> ROW = (row, index) -> {
        SslCertificate item = new SslCertificate();
        item.domain = row.getString("domain");
        item.siteid = row.getInt("siteid");
        item.type = row.getString("type");
        item.status = row.getString("status");
        item.retrytime = row.getLong("retrytime");
        item.applytime = row.getLong("applytime");
        item.expiretime = row.getLong("expiretime");
        item.failcount = row.getInt("failcount");
        item.errorinfo = row.getString("errorinfo");
        return item;
    };

    /** 只取自定义绑定。显式重填自身预览域名也不消耗证书额度。 */
    private Set<String> custom(Site site, List<String> aliases, String assigned) {
        Set<String> names = DomainUtil.domains(site.getBindDomain(), null, null, aliases);
        names.removeAll(DomainUtil.domains(null, site.getDomain(), assigned, Collections.emptyList()));
        binding.removeSkippedDomains(site.getId(), names);
        names.removeIf(name -> !name.contains("."));
        return names;
    }

    /** 管理、附件的实际入口由访问服务报告，未代理的后台及外部云存储不会出现在这里。 */
    Map<String, SslCertificate> bindings(Integer id, JsonNode system, long now) {
        Map<String, SslCertificate> wanted = new HashMap<>();
        if (id == null || id == 0) {
            for (String type : new String[]{"attachments", "admin"}) {
                String name = system.path(type).asText("");
                if (name.contains(".")) {
                    wanted.put(name, target(name, 0, type, true));
                }
            }
            if (id != null) {
                return wanted;
            }
        }
        Map<Integer, List<String>> aliases = id == null ? binding.allAliases()
                : Collections.singletonMap(id, binding.aliases(id));
        Set<Integer> debts = arrears == null ? Collections.emptySet() : arrears.findOverdrawn(id);
        String assigned = SystemUtil.get("AUTO_ASSIGN_DOMAIN");
        for (Site site : binding.readSites(id)) {
            int owner = site.getId();
            Integer expires = site.getExpiretime();
            boolean active = !Site.STATE_FREEZE.equals(site.getState()) && !debts.contains(owner)
                    && (expires == null || expires <= 0 || expires > now);
            for (String name : custom(site, aliases.getOrDefault(owner, Collections.emptyList()), assigned)) {
                wanted.putIfAbsent(name, target(name, owner, "site", active));
            }
        }
        return wanted;
    }

    private static SslCertificate target(String domain, int id, String type, boolean active) {
        SslCertificate item = new SslCertificate();
        item.domain = domain;
        item.siteid = id;
        item.type = type;
        item.status = active ? "待申请" : "暂停";
        item.errorinfo = active ? "" : "网站已冻结、到期或欠费，暂停申请和续期";
        return item;
    }

    List<SslCertificate> records(Integer id) {
        return id == null ? db.query("SELECT * FROM plugin_ssl", ROW)
                : db.query("SELECT * FROM plugin_ssl WHERE siteid=?", ROW, id);
    }

    /** 对已签发的临期域名优先续期。每次只读一批，失败项推迟后可继续处理其余网站。 */
    List<SslCertificate> due(long now) {
        return db.query("SELECT * FROM plugin_ssl WHERE retrytime<=? AND status NOT IN ('暂停','已解绑')"
                + " ORDER BY CASE WHEN expiretime>0 THEN 0 ELSE 1 END, expiretime,"
                + " CASE type WHEN 'attachments' THEN 0 WHEN 'admin' THEN 1 ELSE 2 END, retrytime,domain LIMIT 32",
                ROW, now);
    }

    /** 全量对账已排除库中所有旧记录，首次启用时分批插入，避免每个域名单独查询和提交。 */
    @Transactional
    public void add(Collection<SslCertificate> items, boolean fullScan) {
        if (items.isEmpty()) {
            return;
        }
        List<Object[]> rows = new java.util.ArrayList<>(Math.min(500, items.size()));
        String insert = "INSERT INTO plugin_ssl (domain,siteid,type,status,retrytime,applytime,expiretime,failcount,errorinfo)"
                + " VALUES (?,?,?,?,0,0,0,0,?)";
        for (SslCertificate item : items) {
            // 增量同步时新站可能先于旧站收到换绑事件，已有记录按新归属重新验证。
            if (!fullScan && !db.queryForList("SELECT domain FROM plugin_ssl WHERE domain=?", String.class, item.domain).isEmpty()) {
                save(item);
                continue;
            }
            rows.add(new Object[]{item.domain, item.siteid, item.type, item.status, item.errorinfo});
            if (rows.size() == 500) {
                db.batchUpdate(insert, rows);
                rows.clear();
            }
        }
        if (!rows.isEmpty()) {
            db.batchUpdate(insert, rows);
        }
    }

    void save(SslCertificate item) {
        db.update("UPDATE plugin_ssl SET siteid=?,type=?,status=?,retrytime=?,applytime=?,expiretime=?,"
                + "failcount=?,errorinfo=? WHERE domain=?", item.siteid, item.type, item.status, item.retrytime,
                item.applytime, item.expiretime, item.failcount, item.errorinfo, item.domain);
    }

    void forget(String domain) {
        db.update("DELETE FROM plugin_ssl WHERE domain=?", domain);
    }

    /** 总管理员可以提前复核解析和部署；签发失败的退避和机构的限频始终保留。 */
    public void recheck(String domain) {
        db.update("UPDATE plugin_ssl SET retrytime=0 WHERE domain=? AND status IN ('等待解析','部署失败')", domain);
    }

    /** 站长查看时总是重新取会话所属站点的当前域名，避免解绑后短暂显示原记录。 */
    public List<SslCertificate> forSite(int siteId) {
        List<Site> sites = binding.readSites(siteId);
        if (siteId <= 0 || sites.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> names = custom(sites.get(0), binding.aliases(siteId), SystemUtil.get("AUTO_ASSIGN_DOMAIN"));
        Map<String, SslCertificate> result = new TreeMap<>();
        for (String name : names) {
            result.put(name, target(name, siteId, "site", true));
        }
        for (SslCertificate item : records(siteId)) {
            if (!"已解绑".equals(item.status)) {
                result.replace(item.domain, item);
            }
        }
        return new java.util.ArrayList<>(result.values());
    }

    /** 管理页仅多取一条来判断下一页，免去无条件统计全表行数。 */
    public List<SslCertificate> page(Integer siteId, String domain, String status, int page) {
        String sql = "SELECT * FROM plugin_ssl WHERE 1=1";
        List<Object> args = new java.util.ArrayList<>();
        if (siteId != null) {
            sql += " AND siteid=?";
            args.add(siteId);
        }
        if (!domain.isEmpty()) {
            sql += " AND domain=?";
            args.add(domain);
        }
        if (!status.isEmpty()) {
            sql += " AND status=?";
            args.add(status);
        }
        args.add((page - 1L) * 30);
        return db.query(sql + " ORDER BY expiretime,domain LIMIT 31 OFFSET ?", ROW, args.toArray());
    }
}
