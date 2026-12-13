package com.xnx3.wangmarket.admin.service.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;

import org.junit.Test;

import com.xnx3.j2ee.vo.BaseVO;

public class SeoDomainBindingTest {
	@Test
	public void configuresTheNormalizedDomainUnderTheSeoWebRoot() {
		BaseVO result = SeoDomainBinding.bind(14, null, " Example.TEST ", (command, step) -> {
			assertTrue(command.contains("server_name example.test;"));
			assertTrue(command.contains("root /mnt/web/example.test/;"));
			assertTrue(command.contains("/mnt/nginx/conf/vhosts/example.test.conf"));
			assertTrue(command.contains("source=/mnt/web/14"));
			assertTrue(command.contains("legacy=/mnt/wangmarket-drafts/14"));
			int check = command.indexOf("/mnt/nginx/sbin/nginx -t");
			int move = command.indexOf("mv -nT -- \"$source\" \"$root\"");
			assertTrue(check >= 0);
			assertTrue(move > check);
			assertTrue(command.indexOf("/mnt/nginx/sbin/nginx -s reload") > move);
			assertTrue(command.contains("mv -nT -- \"$root\" \"$source\""));
		});
		assertEquals(BaseVO.SUCCESS, result.getResult());
	}

	@Test
	public void rejectsEmptyOrInvalidDomainsBeforeConnecting() {
		for (String domain : new String[] {null, "", "../other.test", "example.test;", "14"}) {
			BaseVO result = SeoDomainBinding.bind(14, null, domain, (command, step) -> {
				throw new AssertionError("无效域名不应连接发布机");
			});
			assertEquals(BaseVO.FAILURE, result.getResult());
		}
	}

	@Test
	public void rebindsAnExistingSiteUsingTheOldDomainAsTheSource() {
		BaseVO result = SeoDomainBinding.bind(14, " OLD.TEST ", " NEW.TEST ", (command, step) -> {
			assertTrue(command.contains("source=/mnt/web/old.test"));
			assertTrue(command.contains("root=/mnt/web/new.test"));
			assertTrue(command.contains("oldConfig=/mnt/nginx/conf/vhosts/old.test.conf"));
			assertFalse(command.contains("/mnt/web/14"));
			int retire = command.indexOf("mv -fT -- \"$oldConfig\" \"$backup\"");
			int check = command.indexOf("/mnt/nginx/sbin/nginx -t");
			int move = command.indexOf("mv -nT -- \"$source\" \"$root\"");
			assertTrue(retire >= 0 && retire < check && check < move);
			assertTrue(command.contains("mv -nT -- \"$oldBackup\" \"$oldConfig\""));
		});
		assertEquals(BaseVO.SUCCESS, result.getResult());
	}

	@Test
	public void rejectsUnsafePreviousDomainBeforeConnecting() {
		BaseVO result = SeoDomainBinding.bind(14, "../other.test", "new.test", (command, step) -> {
			throw new AssertionError("原域名无效时不应连接发布机");
		});
		assertEquals(BaseVO.FAILURE, result.getResult());
	}

	@Test
	public void reportsRemoteErrorsSafelyInTheAdminResponse() {
		BaseVO result = SeoDomainBinding.bind(null, null, "example.test", (command, step) -> {
			throw new IOException("nginx: invalid <directive>");
		});
		assertEquals(BaseVO.FAILURE, result.getResult());
		assertTrue(result.getInfo().contains("nginx: invalid &lt;directive&gt;"));
		assertFalse(result.getInfo().contains("<directive>"));
	}
}
