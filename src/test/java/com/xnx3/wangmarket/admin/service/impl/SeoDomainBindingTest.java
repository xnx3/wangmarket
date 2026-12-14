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
	public void bindSendsNormalizedAliasesAndStateThroughStdin() {
		Site site = new Site();
		site.setId(42);
		site.setState(Site.STATE_FREEZE);
		site.setExpiretime(1234);
		JSONObject record = SeoDomainBinding.siteRecord(site, "new.example", Arrays.asList(
				" WWW.Example.COM. ", "www.example.com", "new.example"));
		BaseVO result = SeoDomainBinding.bind(record, " OLD.example ", (command, step, bytes) -> {
			assertEquals("/usr/local/bin/wangmarket-seo-public site bind", command);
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
