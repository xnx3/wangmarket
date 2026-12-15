package com.xnx3.wangmarket.admin.service.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.entity.Site;

import net.sf.json.JSONObject;

public class SeoDomainBindingTest {
	@Test
	public void renewalUpdatesTheDeadlineAndKeepsTheManualFreezeUntilUnfreeze() {
		Site site = new Site();
		site.setId(42);
		site.setState(Site.STATE_FREEZE);
		site.setExpiretime(1800000000);
		assertTrue(SeoDomainBinding.siteRecord(site, "example.com", Collections.emptyList()).getBoolean("frozen"));

		// 续费只延长有效期，公网记录仍应保留管理员设置的冻结状态和附加域名。
		site.setExpiretime(1831622400);
		JSONObject renewed = SeoDomainBinding.siteRecord(site, "example.com", Collections.singletonList("www.example.com"));
		assertTrue(renewed.getBoolean("frozen"));
		assertEquals(1831622400, renewed.getInt("expires_at"));
		assertEquals(Collections.singletonList("www.example.com"), renewed.getJSONArray("aliases"));

		site.setState(Site.STATE_NORMAL);
		JSONObject unfrozen = SeoDomainBinding.siteRecord(site, "example.com", Collections.singletonList("www.example.com"));
		assertFalse(unfrozen.getBoolean("frozen"));
		assertEquals(renewed.getInt("expires_at"), unfrozen.getInt("expires_at"));
	}

	@Test
	public void bindSendsNormalizedAliasesAndStateThroughStdin() {
		Site site = new Site();
		site.setId(42);
		site.setState(Site.STATE_FREEZE);
		site.setExpiretime(1234);
		JSONObject record = SeoDomainBinding.siteRecord(site, "new.example", Arrays.asList(
				" WWW.Example.COM. ", "www.example.com", "new.example"));
		BaseVO result = SeoDomainBinding.bind(record, " OLD.example ", (command, step, bytes) -> {
			assertEquals("/mnt/wangmarket/site-request site bind", command);
			JSONObject payload = JSONObject.fromObject(new String(bytes, StandardCharsets.UTF_8));
			assertEquals("old.example", payload.getString("previous"));
			JSONObject actual = payload.getJSONObject("site");
			assertEquals(42, actual.getInt("id"));
			assertEquals("new.example", actual.getString("domain"));
			assertEquals(Collections.singletonList("www.example.com"), actual.getJSONArray("aliases"));
			assertTrue(actual.getBoolean("frozen"));
			assertEquals(1234, actual.getInt("expires_at"));
		});
		assertEquals(BaseVO.SUCCESS, result.getResult());
	}

	@Test
	public void bindRequiresSiteIdAndReportsRemoteFailure() {
		Site site = new Site();
		JSONObject unregistered = SeoDomainBinding.siteRecord(site, "new.example", Collections.emptyList());
		assertEquals(BaseVO.FAILURE, SeoDomainBinding.bind(unregistered, "", (command, step, input) -> {
			fail("未保存的站点不能调用远端命令");
		}).getResult());

		site.setId(42);
		site.setExpiretime(-1);
		JSONObject record = SeoDomainBinding.siteRecord(site, "new.example", Collections.emptyList());
		assertEquals(0, record.getInt("expires_at"));
		assertFalse(record.getBoolean("frozen"));
		BaseVO result = SeoDomainBinding.bind(record, "", (command, step, input) -> {
			JSONObject payload = JSONObject.fromObject(new String(input, StandardCharsets.UTF_8));
			assertTrue(payload.opt("previous") == null || payload.opt("previous") instanceof net.sf.json.JSONNull);
			throw new IOException("域名 <已绑定>");
		});
		assertEquals(BaseVO.FAILURE, result.getResult());
		assertTrue(result.getInfo().contains("&lt;已绑定&gt;"));
	}

	@Test
	public void unbindRequiresExplicitConfirmationOfTheCurrentPrimaryDomain() {
		for (String confirmed : new String[] {null, "", " ", "previous.example"}) {
			BaseVO result = SeoDomainBinding.unbind(42, "current.example", confirmed, (command, step, input) -> {
				fail("未确认或主域名已变更时不能调用发布机");
			});
			assertEquals(BaseVO.FAILURE, result.getResult());
		}
	}

	@Test
	public void unbindSendsCurrentSiteAndDomainAndReportsRemoteFailure() {
		BaseVO result = SeoDomainBinding.unbind(42, " Current.example ", "current.example", (command, step, input) -> {
			assertEquals("/mnt/wangmarket/site-request site unbind", command);
			JSONObject payload = JSONObject.fromObject(new String(input, StandardCharsets.UTF_8));
			assertEquals(42, payload.getInt("id"));
			assertEquals("current.example", payload.getString("domain"));
		});
		assertEquals(BaseVO.SUCCESS, result.getResult());

		BaseVO failure = SeoDomainBinding.unbind(42, "current.example", "current.example", (command, step, input) -> {
			throw new IOException("站点目录正在发布");
		});
		assertEquals(BaseVO.FAILURE, failure.getResult());
		assertTrue(failure.getInfo().contains("站点目录正在发布"));
	}

	@Test
	public void optionalPluginTableProtectsDomainsAlreadyAssignedToOtherSites() {
		SingleConnectionDataSource database = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
		try {
			JdbcTemplate jdbc = new JdbcTemplate(database);
			SeoDomainBinding binding = new SeoDomainBinding(null, jdbc);
			assertEquals(BaseVO.SUCCESS, binding.validateAdditionalDomain("www.example.com", 42).getResult());
			jdbc.execute("CREATE TABLE plugin_more_domain (siteid INTEGER, domain TEXT)");
			jdbc.update("INSERT INTO plugin_more_domain VALUES (?, ?)", 7, "  WWW.Example.COM.  ");
			assertEquals(BaseVO.FAILURE, binding.validateAdditionalDomain("www.example.com", 42).getResult());
			assertEquals(BaseVO.SUCCESS, binding.validateAdditionalDomain("www.example.com", 7).getResult());
		} finally {
			database.destroy();
		}
	}
}
