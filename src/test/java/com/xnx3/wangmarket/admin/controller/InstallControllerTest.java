package com.xnx3.wangmarket.admin.controller;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class InstallControllerTest {
	@Test
	public void serverSetupRequiresLocalConnectionAndLocalHostName() {
		assertTrue(InstallController_.localInstall("127.0.0.1", "127.0.0.1"));
		assertTrue(InstallController_.localInstall("127.0.0.1", "localhost"));
		assertTrue(InstallController_.localInstall("0:0:0:0:0:0:0:1", "[::1]"));
		assertFalse(InstallController_.localInstall("192.0.2.1", "localhost"));
		assertFalse(InstallController_.localInstall("127.0.0.1", "example.test"));
	}
}
