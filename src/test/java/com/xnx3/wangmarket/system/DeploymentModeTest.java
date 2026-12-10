package com.xnx3.wangmarket.system;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DeploymentModeTest {
	@Test
	public void defaultsToCombinedWhenSettingIsMissing() {
		assertFalse(DeploymentMode.parseMode(null));
	}

	@Test
	public void selectsCombinedMode() {
		assertFalse(DeploymentMode.parseMode("combined"));
	}

	@Test
	public void selectsSeparatedMode() {
		assertTrue(DeploymentMode.parseMode("separated"));
	}

	@Test
	public void rejectsUnknownMode() {
		IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
				() -> DeploymentMode.parseMode("seperated"));
		assertTrue(error.getMessage().contains("wangmarket.deployment.mode"));
		assertTrue(error.getMessage().contains("combined"));
		assertTrue(error.getMessage().contains("separated"));
	}

	@Test
	public void rejectsEmptyMode() {
		assertThrows(IllegalArgumentException.class, () -> DeploymentMode.parseMode(""));
	}
}
