package com.xnx3.wangmarket.admin.service.impl;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

import com.xnx3.wangmarket.system.PublishConfig;
import com.xnx3.wangmarket.system.PublishUtil;

public class SiteRequestInstallerTest {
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
	public void rejectsIncompleteOversizedAndCorruptedDownloads() {
		for (int length : new int[] { 0, 2_564_143, 2_564_144, 2_564_145 }) {
			ByteArrayInputStream input = new ByteArrayInputStream(new byte[length]);
			IOException error = assertThrows(IOException.class, () -> SiteRequestInstaller.verifiedBinary(input));
			assertTrue(error.getMessage().contains(length < 2_564_144 ? "不完整" : "校验失败"));
		}
	}

	@Test
	public void bothBuildsIncludeTheLinuxInstallerAndService() throws IOException {
		String script = new String(SiteRequestInstaller.resource("install.sh"), StandardCharsets.UTF_8);
		String unit = new String(SiteRequestInstaller.resource("site-request.service"), StandardCharsets.UTF_8);
		assertFalse(script.contains("\r"));
		assertFalse(unit.contains("\r"));
		assertTrue(script.contains("x86_64"));
		assertTrue(script.contains("install -d -o root -g root -m 0755 /mnt/wangmarket\n"));
		assertTrue(script.contains("for path in /mnt/web /mnt/wangmarket/data /mnt/wangmarket/logs; do"));
		assertTrue(script.contains("install -d -o \"$account\" -g \"$account\" -m 0750 \"$path\""));
		assertTrue(unit.contains("User=wangmarket-seo\n"));
		assertTrue(unit.contains("ExecStart=/mnt/wangmarket/site-request serve\n"));
	}
}
