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
		BaseVO result = SeoDomainBinding.bind(" Example.TEST ", (command, step) -> {
			assertTrue(command.contains("server_name example.test;"));
			assertTrue(command.contains("root /mnt/web/example.test/;"));
			assertTrue(command.contains("/mnt/nginx/conf/vhosts/example.test.conf"));
			int check = command.indexOf("/mnt/nginx/sbin/nginx -t");
			assertTrue(check >= 0);
			assertTrue(command.indexOf("/mnt/nginx/sbin/nginx -s reload") > check);
		});
		assertEquals(BaseVO.SUCCESS, result.getResult());
	}

	@Test
	public void rejectsEmptyOrInvalidDomainsBeforeConnecting() {
		for (String domain : new String[] {null, "", "../other.test", "example.test;"}) {
			BaseVO result = SeoDomainBinding.bind(domain, (command, step) -> {
				throw new AssertionError("无效域名不应连接发布机");
			});
			assertEquals(BaseVO.FAILURE, result.getResult());
		}
	}

	@Test
	public void reportsRemoteErrorsSafelyInTheAdminResponse() {
		BaseVO result = SeoDomainBinding.bind("example.test", (command, step) -> {
			throw new IOException("nginx: invalid <directive>");
		});
		assertEquals(BaseVO.FAILURE, result.getResult());
		assertTrue(result.getInfo().contains("nginx: invalid &lt;directive&gt;"));
		assertFalse(result.getInfo().contains("<directive>"));
	}
}
