package com.xnx3.wangmarket.plugin.ssl.service;

import static org.junit.Assert.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xnx3.j2ee.Global;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding;
import com.xnx3.wangmarket.plugin.ssl.entity.SslCertificate;

/** 使用真实的 SQLite 和站点查询。DNS、签发机构和公网机由测试替身提供。 */
public class SslTaskTest {
    private static final long NOW = 1800000000L;
    private final SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final SslStore store = new SslStore(db, new SeoDomainBinding(null, db));
    private final Set<InetAddress> server = Collections.singleton(InetAddress.getLoopbackAddress());
    private String previous;
    private JsonNode system;
    private int orders;
    private int installs;
    private int removed;
    private boolean failDeploy;
    private boolean resolves = true;
    private Acme.Issued saved;

    private final Website website = new Website() {
        @Override
        JsonNode status() {
            return system;
        }

        @Override
        String send(Map<String, Object> message) throws IOException {
            if ("install".equals(message.get("action"))) {
                if (failDeploy) {
                    throw new IOException("模拟公网机写入失败");
                }
                installs++;
            } else if ("remove".equals(message.get("action"))) {
                removed++;
            }
            return "";
        }
    };

    private final Acme issuer = new Acme(null, website, null) {
        @Override
        Issued existing(String domain) {
            return saved;
        }

        @Override
        Issued issue(SslCertificate item) {
            orders++;
            saved = new Issued();
            saved.issued = NOW;
            saved.expires = NOW + 9000;
            saved.renew = NOW + 6000;
            return saved;
        }

        @Override
        void delete(String domain) {
            saved = null;
        }
    };

    private final SslTask task = new SslTask(store, true, website, issuer) {
        @Override
        Set<InetAddress> addresses(String domain) throws UnknownHostException {
            if (!resolves) {
                throw new UnknownHostException();
            }
            return server;
        }
    };

    @Before
    public void prepare() throws Exception {
        previous = Global.system.put("AUTO_ASSIGN_DOMAIN", "preview.test");
        system = new ObjectMapper().readTree("{\"ready\":true}");
        db.execute("CREATE TABLE site(id INTEGER PRIMARY KEY,domain TEXT,bind_domain TEXT,state INTEGER,expiretime INTEGER)");
        db.execute("INSERT INTO site VALUES(42,'a','WEB.TEST',1,0)");
        db.execute("CREATE TABLE plugin_ssl(domain TEXT PRIMARY KEY,siteid INTEGER,type TEXT,status TEXT,"
                + "applytime INTEGER,expiretime INTEGER,retrytime INTEGER,failcount INTEGER,errorinfo TEXT)");
    }

    @After
    public void close() {
        if (previous == null) {
            Global.system.remove("AUTO_ASSIGN_DOMAIN");
        } else {
            Global.system.put("AUTO_ASSIGN_DOMAIN", previous);
        }
        source.destroy();
    }

    @Test
    public void skipsPreviewAndInactiveSitesAndPrioritizesSharedEntrances() throws Exception {
        db.execute("CREATE TABLE plugin_more_domain(siteid INTEGER,domain TEXT)");
        db.execute("INSERT INTO plugin_more_domain VALUES(42,'alias.test'),(42,'a.preview.test'),(42,'*.test')");
        db.execute("INSERT INTO site VALUES(43,'b','frozen.test',2,0),(44,'c','expired.test',1,1),(45,'d','debt.test',1,0)");
        store.arrears = id -> Collections.singleton(45);
        system = new ObjectMapper().readTree("{\"admin\":\"admin.test\",\"attachments\":\"cdn.test\"}");
        task.reconcile(null, system, NOW);
        List<SslCertificate> due = store.due(NOW);
        assertEquals(4, due.size());
        assertEquals("cdn.test", due.get(0).domain);
        assertEquals("admin.test", due.get(1).domain);
        assertEquals(2, store.forSite(42).size());
        assertEquals(3, store.page(null, "", "暂停", 1).size());
        assertTrue(store.page(42, "debt.test", "", 1).isEmpty());
        db.execute("UPDATE plugin_ssl SET expiretime=1 WHERE domain='web.test'");
        assertEquals("web.test", store.due(NOW).get(0).domain);
        db.execute("UPDATE site SET bind_domain=NULL WHERE id=42");
        assertEquals("alias.test", store.forSite(42).get(0).domain);
        assertEquals(1, store.forSite(42).size());
    }

    @Test
    public void retriesDnsAndDeploymentWithoutPayingForAnotherOrder() throws Exception {
        task.reconcile(null, system, NOW);
        resolves = false;
        task.process(store.due(NOW).get(0), system, server, NOW);
        assertEquals(0, orders);
        assertTrue(store.due(NOW + 599).isEmpty());
        resolves = true;
        failDeploy = true;
        task.process(store.due(NOW + 600).get(0), system, server, NOW + 600);
        assertEquals("部署失败", store.records(42).get(0).status);
        assertEquals(1, orders);
        failDeploy = false;
        store.recheck("web.test");
        task.process(store.due(NOW + 601).get(0), system, server, NOW + 601);
        assertEquals(1, orders);
        assertEquals(1, installs);
        assertTrue(store.due(NOW + 5999).isEmpty());
        task.process(store.due(NOW + 6000).get(0), system, server, NOW + 6000);
        assertEquals(2, orders);
    }

    @Test
    public void detachesImmediatelyAndReusesUntilExpiry() throws Exception {
        task.reconcile(null, system, NOW);
        task.process(store.due(NOW).get(0), system, server, NOW);
        db.execute("UPDATE site SET bind_domain=NULL");
        task.reconcile(42, system, NOW + 10);
        assertEquals(1, removed);
        assertTrue(store.due(NOW + 8000).isEmpty());
        db.execute("UPDATE site SET bind_domain='web.test'");
        task.reconcile(42, system, NOW + 20);
        task.process(store.due(NOW + 20).get(0), system, server, NOW + 20);
        assertEquals(1, orders);
        assertEquals(2, installs);
        db.execute("DELETE FROM site");
        task.reconcile(null, system, NOW + 9001);
        assertNull(saved);
        assertTrue(store.records(42).isEmpty());
    }

    @Test
    public void disablingOrLosingListenerStopsOrdersAndRecoveryResumes() throws Exception {
        new SslTask(store, false, website, issuer).run();
        assertTrue(store.records(null).isEmpty());
        system = new ObjectMapper().readTree("{\"ready\":false}");
        task.run();
        assertTrue(task.notice().contains("443"));
        assertEquals(0, orders);
        system = new ObjectMapper().readTree("{\"ready\":true}");
        task.recheck("web.test");
        task.run();
        assertEquals(1, orders);
        assertEquals(1, installs);
    }

    @Test
    public void batchesFirstScanAndHandlesNewOwnerBeforeOldOwner() throws Exception {
        // 1001 条记录覆盖两个完整批次和一个尾批，重复同步不能重置已签发的任务。
        db.execute("WITH RECURSIVE n(id) AS (SELECT 100 UNION ALL SELECT id+1 FROM n WHERE id<1099) "
                + "INSERT INTO site SELECT id,'s'||id,'domain'||id||'.test',1,0 FROM n");
        task.reconcile(null, system, NOW);
        task.process(store.records(42).get(0), system, server, NOW);
        task.reconcile(null, system, NOW);
        assertEquals(1001, store.records(null).size());
        assertEquals("已部署", store.records(42).get(0).status);
        db.execute("UPDATE site SET bind_domain=NULL WHERE id=42");
        db.execute("INSERT INTO site VALUES(43,'b','web.test',1,0)");
        task.reconcile(43, system, NOW + 1);
        task.reconcile(42, system, NOW + 1);
        assertTrue(store.records(42).isEmpty());
        assertEquals("待申请", store.records(43).get(0).status);
        task.process(store.records(43).get(0), system, server, NOW + 2);
        assertEquals(1, orders);
        assertEquals(2, installs);
    }

    @Test
    public void rechecksAccountBeforeStartingAnOrder() throws Exception {
        task.reconcile(null, system, NOW);
        SslCertificate item = store.due(NOW).get(0);
        store.arrears = id -> Collections.singleton(42);
        task.process(item, system, server, NOW);
        assertEquals(0, orders);
        assertEquals("暂停", store.records(42).get(0).status);
    }
}
