package com.xnx3.wangmarket.plugin.ssl.controller;

import static org.junit.Assert.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.util.List;
import java.util.Map;

import org.apache.shiro.mgt.DefaultSecurityManager;
import org.apache.shiro.subject.SimplePrincipalCollection;
import org.apache.shiro.subject.Subject;
import org.apache.shiro.util.ThreadContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.ModelAndView;

import com.xnx3.j2ee.Global;
import com.xnx3.j2ee.bean.ActiveUser;
import com.xnx3.j2ee.entity.User;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding;
import com.xnx3.wangmarket.admin.util.SessionUtil;
import com.xnx3.wangmarket.plugin.ssl.service.SslStore;
import com.xnx3.wangmarket.plugin.ssl.service.SslTask;

/** 验证实际菜单路径、会话归属和总管提交的检查请求。 */
public class SslControllerTest {
    private final DefaultSecurityManager manager = new DefaultSecurityManager();
    private final SingleConnectionDataSource db = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
    private final JdbcTemplate jdbc = new JdbcTemplate(db);
    private final MockHttpSession session = new MockHttpSession();
    private final String index = "/plugin/ssl/index.do";
    private final String action = "/plugin/ssl/recheck.do";
    private String oldAdmin;
    private String oldUser;
    private MockMvc mvc;

    @Before
    public void prepare() {
        oldAdmin = Global.system.put("ROLE_SUPERADMIN_ID", "1");
        oldUser = Global.system.put("ROLE_USER_ID", "3");
        jdbc.execute("CREATE TABLE site(id INTEGER PRIMARY KEY,domain TEXT,bind_domain TEXT,state INTEGER,expiretime INTEGER)");
        jdbc.execute("INSERT INTO site VALUES(42,'first','first.test',1,0),(43,'second','second.test',1,0)");
        jdbc.execute("CREATE TABLE plugin_ssl(domain TEXT PRIMARY KEY,siteid INTEGER,type TEXT,status TEXT,"
                + "applytime INTEGER,expiretime INTEGER,retrytime INTEGER,failcount INTEGER,errorinfo TEXT)");
        for (int i = 1; i <= 31; i++) {
            jdbc.update("INSERT INTO plugin_ssl VALUES(?,43,'site','等待解析',0,0,600,1,'解析错误')", "alias" + i + ".test");
        }
        SslStore store = new SslStore(jdbc, new SeoDomainBinding(null, jdbc));
        mvc = MockMvcBuilders.standaloneSetup(new SslController(store, new SslTask(store, true)))
                .addPlaceholderValue("url.suffix", ".do").build();
    }

    private void login(String role) {
        User user = new User();
        user.setAuthority(role);
        ActiveUser login = new ActiveUser();
        login.setUser(user);
        Site site = new Site();
        site.setId(42);
        login.getPluginMap().put(SessionUtil.PLUGIN_NAME_SITE, site);
        ThreadContext.bind(new Subject.Builder(manager).principals(new SimplePrincipalCollection(login, "test"))
                .authenticated(true).buildSubject());
    }

    @After
    public void close() {
        ThreadContext.unbindSubject();
        manager.destroy();
        db.destroy();
        restore("ROLE_SUPERADMIN_ID", oldAdmin);
        restore("ROLE_USER_ID", oldUser);
    }

    private void restore(String key, String previous) {
        if (previous == null) {
            Global.system.remove(key);
        } else {
            Global.system.put(key, previous);
        }
    }

    @Test
    public void siteReadsOnlySessionDomainsAndCannotRetry() throws Exception {
        login("3");
        ModelAndView view = mvc.perform(get(index).param("siteid", "43")).andReturn().getModelAndView();
        assertEquals("plugin/ssl/index", view.getViewName());
        List<?> rows = (List<?>) view.getModel().get("rows");
        assertEquals(1, rows.size());
        Map<?, ?> row = (Map<?, ?>) rows.get(0);
        assertEquals("first.test", row.get("domain"));
        assertFalse(row.containsKey("error"));
        session.setAttribute("sslToken", "sample");
        retry("sample");
        assertEquals(600, retryTime());
    }

    @Test
    public void adminPaginatesAndCanOnlyRetryWithSessionToken() throws Exception {
        login("1");
        ModelAndView first = mvc.perform(get(index).session(session)).andReturn().getModelAndView();
        assertEquals(true, first.getModel().get("more"));
        assertEquals(30, ((List<?>) first.getModel().get("rows")).size());
        ModelAndView last = mvc.perform(get(index).session(session).param("page", "2")).andReturn().getModelAndView();
        assertEquals(1, ((List<?>) last.getModel().get("rows")).size());
        retry("invalid");
        assertEquals(600, retryTime());
        retry((String) session.getAttribute("sslToken"));
        assertEquals(0, retryTime());
    }

    private void retry(String token) throws Exception {
        mvc.perform(post(action).session(session).param("domain", "alias1.test").param("token", token));
    }

    private int retryTime() {
        return jdbc.queryForObject("SELECT retrytime FROM plugin_ssl WHERE domain='alias1.test'", Integer.class);
    }
}
