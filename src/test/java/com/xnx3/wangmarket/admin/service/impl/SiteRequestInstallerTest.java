package com.xnx3.wangmarket.admin.service.impl;

import static org.junit.Assert.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

import com.xnx3.wangmarket.system.PublishConfig;
import com.xnx3.wangmarket.system.PublishUtil;

public class SiteRequestInstallerTest {
	@Test
	public void installerUsesThePublishedSiteRequestForVersionEight() {
		// 公共地址也能返回 HTTP 200，单测需检查实际使用的版本目录。
		assertEquals("https://down.zvo.cn/wangmarket/version/v8.0/site-request", SiteRequestInstaller.DOWNLOAD);
	}

	@Test
	public void adminTargetIsOnlyAHostAndPort() throws IOException {
		SiteRequestInstaller.validateAdminTarget("192.168.1.20:8085");
		SiteRequestInstaller.validateAdminTarget("internal.example:80");
		for (String value : new String[] {"host:0", "host:65536", "host:80/path", "http://a:80", "host:80\\n"}) {
			assertThrows(IOException.class, () -> SiteRequestInstaller.validateAdminTarget(value));
		}
	}

	@Test
	public void publicPortIsIndependentOfTheSshPort() throws IOException {
		assertEquals(8090, SiteRequestInstaller.parseWebsitePort(" 8090 "));
		for (String invalid : new String[] {"", "-1", "65536", "0", "host:80"}) {
			assertThrows(IOException.class, () -> SiteRequestInstaller.parseWebsitePort(invalid));
		}
	}

	@Test
	public void invalidServerIsRejectedBeforeSshOrSaving() {
		PublishConfig current = PublishUtil.getConfig();
		for (String host : new String[] { null, "", "example.test", "256.0.0.1", "10.1.1.1:22" }) {
			PublishConfig candidate = new PublishConfig("separated", host, "admin", "sample");
			assertThrows(IOException.class, () -> SiteRequestInstaller.prepare(candidate, false));
		}
		PublishConfig noPassword = new PublishConfig("separated", "192.0.2.1", "admin", "");
		assertThrows(IOException.class, () -> SiteRequestInstaller.prepare(noPassword, true));
		assertSame(current, PublishUtil.getConfig());
	}

	@Test
	public void sshSessionUsesConfiguredPortAndDefaultsTo22ForOlderSettings() throws Exception {
		PublishConfig legacy = new PublishConfig("separated", "192.0.2.1", "user", "example");
		assertEquals(22, SeparatedSitePublisher.newSession(legacy).getPort());
		for (int port : new int[] {1, 2222, 65535}) {
			PublishConfig config = new PublishConfig("separated", "192.0.2.1", Integer.toString(port), "user", "example");
			assertEquals(port, SeparatedSitePublisher.newSession(config).getPort());
		}
		PublishConfig invalid = new PublishConfig("separated", "192.0.2.1", "65536", "user", "example");
		assertThrows(IOException.class, () -> SeparatedSitePublisher.newSession(invalid));
	}

	@Test
	public void bothBuildsIncludeTheLinuxInstallerAndService() throws IOException {
		String script = new String(SiteRequestInstaller.resource("install.sh"), StandardCharsets.UTF_8);
		String unit = new String(SiteRequestInstaller.resource("site-request.service"), StandardCharsets.UTF_8);
		assertFalse(script.contains("\r"));
		assertFalse(unit.contains("\r"));
		assertTrue(script.contains("server.port=80"));
		assertTrue(script.contains("server.admin.domain=$admin"));
		assertTrue(script.contains("start-site-request.sh"));
		assertFalse(script.contains("sport = :80"));
		assertTrue(script.contains("x86_64"));
		assertTrue(script.contains("install -d -o root -g root -m 0755 /mnt/wangmarket\n"));
		assertTrue(script.contains("for path in /mnt/wangmarket/site /mnt/wangmarket/data /mnt/wangmarket/logs /mnt/wangmarket/websiteTemplate; do"));
		assertTrue(script.contains("install -d -o \"$account\" -g \"$account\" -m 0750 \"$path\""));
		assertTrue(unit.contains("User=wangmarket-seo\n"));
		assertTrue(unit.contains("ExecStart=/mnt/wangmarket/site-request serve\n"));
	}
}
