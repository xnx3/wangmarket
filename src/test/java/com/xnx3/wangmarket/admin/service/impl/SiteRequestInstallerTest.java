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
		assertTrue(unit.contains("User=wangmarket-seo\n"));
		assertTrue(unit.contains("ExecStart=/mnt/wangmarket/site-request serve\n"));
	}
}
