package com.xnx3.wangmarket.agencyadmin.controller;

import static org.junit.Assert.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.lang.reflect.Proxy;
import java.util.List;

import org.apache.shiro.mgt.DefaultSecurityManager;
import org.apache.shiro.subject.SimplePrincipalCollection;
import org.apache.shiro.subject.Subject;
import org.apache.shiro.util.ThreadContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.ModelAndView;

import com.xnx3.j2ee.bean.ActiveUser;
import com.xnx3.j2ee.entity.User;
import com.xnx3.j2ee.service.SqlService;
import com.xnx3.j2ee.util.Page;
import com.xnx3.j2ee.util.Sql;
import com.xnx3.wangmarket.agencyadmin.entity.Agency;
import com.xnx3.wangmarket.agencyadmin.entity.SiteSizeChange;
import com.xnx3.wangmarket.agencyadmin.util.SessionUtil;

/** 使用真实分页链接和 SQL 检查同一秒的多笔流水能否完整翻页。 */
public class AgencyFundsLogTest {
	private static final String PATH = "/agency/siteSizeLogList.do";
	private final SingleConnectionDataSource database = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
	private final DefaultSecurityManager manager = new DefaultSecurityManager();
	private final AgencyUserController controller = new AgencyUserController();
	private MockMvc mvc;

	@Before
	public void setup() {
		User user = new User();
		user.setId(11);
		user.setUsername("agent");
		Agency agency = new Agency();
		agency.setId(7);
		agency.setUserid(user.getId());
		ActiveUser login = new ActiveUser();
		login.setUser(user);
		login.getPluginMap().put(SessionUtil.PLUGIN_NAME_AGENCY_MY, agency);
		ThreadContext.bind(new Subject.Builder(manager).principals(new SimplePrincipalCollection(login, "test"))
				.authenticated(true).buildSubject());

		JdbcTemplate jdbc = new JdbcTemplate(database);
		jdbc.execute("CREATE TABLE site_size_change(id INTEGER PRIMARY KEY, agency_id INTEGER, userid INTEGER, "
				+ "site_size_change INTEGER, change_before INTEGER, change_after INTEGER, goalid INTEGER, addtime INTEGER)");
		for (int id = 1; id <= 31; id++) {
			jdbc.update("INSERT INTO site_size_change VALUES(?,7,11,1,?,?,8,1700000000)", id, id - 1, id);
		}
		// 其他代理和其他用户的记录都不能进入当前代理的总数或列表。
		jdbc.execute("INSERT INTO site_size_change VALUES(32,8,11,1,0,1,7,1700000001),(33,7,12,1,0,1,7,1700000001)");
		jdbc.execute("PRAGMA query_only = ON");
		SqlService service = (SqlService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{SqlService.class},
				(proxy, method, args) -> {
					if ("count".equals(method.getName())) {
						return jdbc.queryForObject("SELECT count(*) FROM " + args[0] + " " + args[1], Integer.class);
					}
					assertEquals("findBySql", method.getName());
					assertEquals(SiteSizeChange.class, args[1]);
					return jdbc.query(((Sql) args[0]).getSql(), new BeanPropertyRowMapper<>(SiteSizeChange.class));
				});
		ReflectionTestUtils.setField(controller, "sqlService", service);
		mvc = MockMvcBuilders.standaloneSetup(controller).addPlaceholderValue("url.suffix", ".do").build();
	}

	@After
	public void cleanup() {
		ThreadContext.unbindSubject();
		manager.destroy();
		database.destroy();
	}

	@Test
	public void followsNumberLinksAndBackWithoutRepeatingFirstPage() throws Exception {
		Page first = checkPage(PATH, 1, 31, 17);
		String second = first.getNextList().get(0).getHref();
		String third = first.getNextList().get(1).getHref();
		assertEquals(PATH + "?currentPage=2", second);
		assertEquals(PATH + "?currentPage=3", third);
		assertEquals(third, checkPage(second, 2, 16, 2).getNextPage());
		Page last = checkPage(third, 3, 1, 1);
		assertTrue(last.isCurrentLastPage());
		checkPage(last.getUpPage(), 2, 16, 2);
	}

	private Page checkPage(String url, int number, int firstId, int lastId) throws Exception {
		ModelAndView view = mvc.perform(get(url)).andReturn().getModelAndView();
		assertEquals("agency/siteSizeLogList", view.getViewName());
		Page page = (Page) view.getModel().get("page");
		assertEquals(31, page.getAllRecordNumber());
		assertEquals(number, page.getCurrentPageNumber());
		List<?> rows = (List<?>) view.getModel().get("list");
		assertEquals(firstId - lastId + 1, rows.size());
		for (Object row : rows) {
			assertEquals(firstId--, ((SiteSizeChange) row).getId().intValue());
		}
		return page;
	}
}
