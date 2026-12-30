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
	private final SeoDomainBinding binding = new SeoDomainBinding(null, null);

	@Test
	public void readsOverdrawnAccountsOnceForAllSitesAndSeparatelyOnSinglePublish() {
		Site first = new Site();
		first.setId(7);
		Site second = new Site();
		second.setId(8);
		second.setState(Site.STATE_FREEZE);
		assertFalse(binding.siteRecord(first, "", "", Collections.emptyList()).has("arrears"));
		java.util.List<Integer> calls = new java.util.ArrayList<>();
		binding.arrears = id -> {
			calls.add(id);
			return Collections.singleton(7);
		};
		BaseVO result = binding.syncAll(Arrays.asList(first, second), Collections.emptyMap(), "", (cmd, step, bytes) -> {
			net.sf.json.JSONArray batch = net.sf.json.JSONArray.fromObject(new String(bytes, StandardCharsets.UTF_8));
			assertTrue(batch.getJSONObject(0).getBoolean("arrears"));
			assertFalse(batch.getJSONObject(1).getBoolean("arrears"));
			assertTrue(batch.getJSONObject(1).getBoolean("frozen"));
		});
		assertEquals(BaseVO.SUCCESS, result.getResult());
		assertEquals(Collections.singletonList(null), calls);
		assertTrue(binding.siteRecord(first, "", "", Collections.emptyList()).getBoolean("arrears"));
		assertEquals(Arrays.asList(null, 7), calls);

		binding.arrears = id -> { throw new IllegalStateException("余额查询失败"); };
		try {
			binding.syncAll(Arrays.asList(first, second), Collections.emptyMap(), "",
					(cmd, step, bytes) -> fail("余额查询异常不得发送解除欠费的记录"));
			fail("应向启动流程报告失败");
		} catch (IllegalStateException expected) {
			assertEquals("余额查询失败", expected.getMessage());
		}
	}

	@Test
	public void historicalDuplicatesStayExcludedUntilTheNextSuccessfulFullSync() {
		Site first = new Site();
		first.setId(219);
		first.setBindDomain("same.test");
		Site second = new Site();
		second.setId(220);
		second.setBindDomain(" Same.TEST. ");
		second.setDomain("s220");
		Site third = new Site();
		third.setId(221);
		third.setBindDomain("other.test");
		third.setDomain("s220");
		java.util.List<Site> sites = Arrays.asList(third, second, first);
		java.util.Map<Integer, java.util.List<String>> aliases = Collections.singletonMap(220,
				Arrays.asList("other.test", "same.test"));

		BaseVO result = binding.syncAll(sites, aliases, "assigned.test", (command, step, bytes) -> {
			net.sf.json.JSONArray batch = net.sf.json.JSONArray.fromObject(new String(bytes, StandardCharsets.UTF_8));
			assertEquals(Arrays.asList("same.test", "219.assigned.test"), batch.getJSONObject(0).getJSONArray("domains"));
			assertEquals(Arrays.asList("s220.assigned.test", "other.test"), batch.getJSONObject(1).getJSONArray("domains"));
			assertTrue(batch.getJSONObject(2).getJSONArray("domains").isEmpty());
		});
		assertEquals(BaseVO.SUCCESS, result.getResult());
		assertEquals(" Same.TEST. ", second.getBindDomain());

		// 小编号解绑后，日常冻结和发布仍使用上次全量同步确定的域名。
		first.setBindDomain("");
		second.setState(Site.STATE_FREEZE);
		JSONObject frozen = binding.siteRecord(second, second.getBindDomain(), "assigned.test", aliases.get(220));
		assertTrue(frozen.getBoolean("frozen"));
		assertEquals(Arrays.asList("s220.assigned.test", "other.test"), frozen.getJSONArray("domains"));
		assertEquals(BaseVO.FAILURE, binding.syncAll(sites, aliases, "assigned.test", (command, step, input) -> {
			throw new IOException("导入失败");
		}).getResult());
		assertEquals(frozen, binding.siteRecord(second, second.getBindDomain(), "assigned.test", aliases.get(220)));

		assertEquals(BaseVO.SUCCESS, binding.syncAll(sites, aliases, "assigned.test", (command, step, bytes) -> {
			net.sf.json.JSONArray batch = net.sf.json.JSONArray.fromObject(new String(bytes, StandardCharsets.UTF_8));
			assertEquals(Arrays.asList("219.assigned.test"), batch.getJSONObject(0).getJSONArray("domains"));
			assertEquals("same.test", batch.getJSONObject(1).getJSONArray("domains").getString(0));
		}).getResult());
		assertEquals("same.test", binding.siteRecord(second, second.getBindDomain(), "assigned.test", aliases.get(220))
				.getJSONArray("domains").getString(0));
	}

	@Test
	public void renewalUpdatesTheDeadlineAndKeepsTheManualFreezeUntilUnfreeze() {
		Site site = new Site();
		site.setId(42);
		site.setState(Site.STATE_FREEZE);
		site.setExpiretime(1800000000);
		assertTrue(binding.siteRecord(site, "example.com", null, Collections.emptyList()).getBoolean("frozen"));

		// 续费只延长有效期，公网记录仍应保留管理员设置的冻结状态和附加域名。
		site.setExpiretime(1831622400);
		JSONObject renewed = binding.siteRecord(site, "example.com", null, Collections.singletonList("www.example.com"));
		assertTrue(renewed.getBoolean("frozen"));
		assertEquals(1831622400, renewed.getInt("expires_at"));
		assertEquals(Arrays.asList("example.com", "www.example.com"), renewed.getJSONArray("domains"));

		site.setState(Site.STATE_NORMAL);
		JSONObject unfrozen = binding.siteRecord(site, "example.com", null, Collections.singletonList("www.example.com"));
		assertFalse(unfrozen.getBoolean("frozen"));
		assertEquals(renewed.getInt("expires_at"), unfrozen.getInt("expires_at"));
	}

	@Test
	public void unbindingPreservesAssignedAndAdditionalDomainsUntilTheLastOneIsGone() {
		Site site = new Site();
		site.setId(42);
		site.setDomain("s42");
		JSONObject record = binding.siteRecord(site, "", "one.test,two.test",
				Arrays.asList(" WWW.Example.COM. ", "www.example.com", "s42.one.test"));
		assertEquals(Arrays.asList("s42.one.test", "s42.two.test", "www.example.com"), record.getJSONArray("domains"));
		assertTrue(binding.siteRecord(site, "", "", Collections.emptyList()).getJSONArray("domains").isEmpty());
		assertFalse(record.has("full_site_published"));
	}

	@Test
	public void httpsRequiresAnInstalledAndEnabledPlugin() {
		assertFalse(binding.systemRecord(null, null, false, false).has("https"));
		binding.https = () -> false;
		assertFalse(binding.systemRecord(null, null, false, false).has("https"));
		binding.https = () -> true;
		assertTrue(binding.systemRecord(null, null, false, false).getBoolean("https"));
	}

	@Test
	public void firstStartDoesNotPublishDefaultFileUploadPathAsOrigin() {
		for (String mode : new String[] {null, "", " "}) {
			JSONObject system = binding.systemRecord("http://admin.example/",
					SeoDomainBinding.storageAddress(mode), false, false);
			assertEquals("admin.example", system.getString("admin"));
			assertFalse(system.has("origin"));
		}
	}

	@Test
	public void distinguishesAdminAndLocalAttachmentHostsFromCloudOrigin() {
		assertTrue(binding.systemRecord("http://127.0.0.1:80", "http://127.0.0.1/", true, false).isEmpty());
		JSONObject local = binding.systemRecord("http://Admin.Example:8090/", "//cdn.example/", true, false);
		assertEquals("admin.example", local.getString("admin"));
		assertEquals("cdn.example", local.getString("attachments"));
		assertFalse(binding.systemRecord("admin.example", "https://admin.example/", true, false).has("attachments"));
		String origin = "https://cdn.example:9090/resources/";
		JSONObject cloud = binding.systemRecord("admin.example", origin, false, false);
		assertEquals(origin, cloud.getString("origin"));
		assertFalse(cloud.has("attachments"));

		// 开启副本后附件域名由公网机接收，旧域名不再作为出站地址。
		JSONObject copy = binding.systemRecord("admin.example", "https://CDN.Example/", false, true);
		assertTrue(copy.getBoolean("keep_local_copy"));
		assertEquals("cdn.example", copy.getString("attachments"));
		assertFalse(copy.has("origin"));
		assertFalse(cloud.has("keep_local_copy"));
		assertFalse(binding.systemRecord("admin.example", origin, true, true).has("keep_local_copy"));
	}

	@Test
	public void batchesIncludeSocketEnvelopeAndDefaultPublicationFlag() {
		java.util.List<String> records = new java.util.ArrayList<>();
		for (int id = 1; id <= 1000; id++) {
			Site site = new Site();
			site.setId(id);
			records.add(binding.siteRecord(site, id + ".example", "", Collections.emptyList()).toString());
		}
		for (int limit : new int[] {8 * 1024 * 1024, 1024}) {
			java.util.List<Integer> ids = new java.util.ArrayList<>();
			BaseVO result = SeoDomainBinding.importSites(records, limit, (command, step, bytes) -> {
				assertEquals("/mnt/wangmarket/site-request site import", command);
				net.sf.json.JSONArray batch = net.sf.json.JSONArray.fromObject(new String(bytes, StandardCharsets.UTF_8));
				if (limit > 1024) {
					assertEquals(1000, batch.size());
				}
				for (int i = 0; i < batch.size(); i++) {
					JSONObject record = batch.getJSONObject(i);
					ids.add(record.getInt("id"));
					record.put("full_site_published", false);
					record.put("arrears", false);
				}
				String wire = "{\"operation\":\"import\",\"sites\":" + batch + "}";
				assertTrue(wire.getBytes(StandardCharsets.UTF_8).length <= limit);
			});
			assertEquals(BaseVO.SUCCESS, result.getResult());
			assertEquals(1000, ids.size());
			for (int i = 0; i < ids.size(); i++) {
				assertEquals(i + 1, ids.get(i).intValue());
			}
		}
		assertEquals(BaseVO.FAILURE, SeoDomainBinding.importSites(records, 32, (command, step, input) -> {
			fail("单条过大不能截断发送");
		}).getResult());
		BaseVO failure = SeoDomainBinding.importSites(records, 1024, (command, step, input) -> {
			throw new IOException("域名 <已绑定>");
		});
		assertTrue(failure.getInfo().contains("&lt;已绑定&gt;"));
	}

	@Test
	public void readingLegacySitesPreservesEmptyDatabaseValues() {
		SingleConnectionDataSource database = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
		try {
			JdbcTemplate jdbc = new JdbcTemplate(database);
			jdbc.execute("CREATE TABLE site (id INTEGER, domain TEXT, bind_domain TEXT, state INTEGER, expiretime INTEGER, news_size INTEGER)");
			jdbc.update("INSERT INTO site VALUES (221, '', 'Same.TEST.', ?, NULL, NULL)", Site.STATE_FREEZE);
			// 让意外写入直接导致测试失败，连空字段自动填默认值也不能落库。
			jdbc.execute("PRAGMA query_only = ON");
			SeoDomainBinding reader = new SeoDomainBinding(null, jdbc);
			Site site = reader.readSites().get(0);
			JSONObject data = reader.siteRecord(site, site.getBindDomain(), "assigned.test", Collections.emptyList());
			assertEquals(Arrays.asList("same.test", "221.assigned.test"), data.getJSONArray("domains"));
			assertTrue(data.getBoolean("frozen"));
			assertEquals(0, data.getInt("expires_at"));
			assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT COUNT(*) FROM site WHERE id = 221 "
					+ "AND domain = '' AND bind_domain = 'Same.TEST.' AND expiretime IS NULL AND news_size IS NULL", Integer.class));
		} finally {
			database.destroy();
		}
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
